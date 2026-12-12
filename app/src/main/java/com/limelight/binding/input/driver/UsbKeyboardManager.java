package com.limelight.binding.input.driver;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.nvstream.jni.MoonBridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Claims supported USB HID keyboard/mouse drivers directly over Android's USB Host API
 * while streaming so system-reserved keys (Win, Alt+Tab, Ctrl+Alt+Del) and physical
 * scancodes bypass Android's TV input interceptor.
 */
public final class UsbKeyboardManager {
    private static final String ACTION_USB_KEYBOARD_PERMISSION =
            "com.limelight.USB_KEYBOARD_PERMISSION";

    private static final int TRANSFER_TIMEOUT_MS = 200;

    private static final List<UsbInputDriver.Factory> DRIVER_FACTORIES = Arrays.asList(
            LogitechUnifyingDriver.FACTORY,
            UsbBootKeyboardDriver.FACTORY
    );

    private final Context context;
    private final UsbManager usbManager;
    private final UsbHidKeyboardParser.Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Map<Integer, DeviceSession> sessions = new HashMap<>();
    private final Map<Integer, Thread> teardownThreads = new HashMap<>();
    private final Map<Integer, UsbDevice> pendingReclaimDevices = new HashMap<>();
    private final Set<Integer> pendingPermissionDeviceIds = new HashSet<>();
    private boolean started = false;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (!started || intent == null || intent.getAction() == null) {
                return;
            }
            String action = intent.getAction();
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (device == null) {
                return;
            }

            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                tryClaimDevice(device);
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                int deviceId = device.getDeviceId();
                pendingPermissionDeviceIds.remove(deviceId);
                pendingReclaimDevices.remove(deviceId);
                DeviceSession session = sessions.remove(deviceId);
                if (session != null) {
                    recordTeardownThread(session);
                    session.stop();
                }
            } else if (ACTION_USB_KEYBOARD_PERMISSION.equals(action)) {
                pendingPermissionDeviceIds.remove(device.getDeviceId());
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    tryClaimDevice(device);
                } else {
                    LimeLog.info("USB keyboard permission denied for " + device.getDeviceName());
                }
            }
        }
    };

    public UsbKeyboardManager(Context context, UsbHidKeyboardParser.Listener listener) {
        this.context = context.getApplicationContext();
        this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
        this.listener = listener;
    }

    /**
     * A process that dies while it holds a USB keyboard or gamepad (crash, force stop, an update
     * installed over a stream) never re-attaches the system driver, which leaves the device dead
     * outside the app until it is replugged. Called at app start, before any stream claims a device:
     * interfaces that still have their driver answer EBUSY and stay untouched.
     */
    public static void restoreKernelDrivers(Context context) {
        try {
            UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (usbManager == null) {
                return;
            }
            for (UsbDevice device : usbManager.getDeviceList().values()) {
                // Gamepad drivers claim every interface (Xbox GIP and 360 ones are vendor class), keyboard drivers only HID
                boolean gamepad = isKnownGamepad(device);
                if ((!gamepad && findMatchingFactory(device) == null) || !usbManager.hasPermission(device)) {
                    continue;
                }
                UsbDeviceConnection connection = usbManager.openDevice(device);
                if (connection == null) {
                    continue;
                }
                try {
                    int fd = connection.getFileDescriptor();
                    Set<Integer> done = new HashSet<>();
                    for (int i = 0; fd >= 0 && i < device.getInterfaceCount(); i++) {
                        UsbInterface iface = device.getInterface(i);
                        // Alternate settings repeat an interface number
                        if (!done.add(iface.getId())) {
                            continue;
                        }
                        if ((gamepad || iface.getInterfaceClass() == UsbConstants.USB_CLASS_HID) &&
                                MoonBridge.reattachUsbKernelDriver(fd, iface.getId()) > 0) {
                            LimeLog.info("Returned USB interface " + iface.getId() + " of " +
                                    device.getDeviceName() + " to the system driver");
                        }
                    }
                } finally {
                    connection.close();
                }
            }
        } catch (RuntimeException | UnsatisfiedLinkError e) {
            LimeLog.warning("Unable to restore USB system drivers: " + e.getMessage());
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    public void start() {
        if (started || usbManager == null) {
            return;
        }
        started = true;

        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(ACTION_USB_KEYBOARD_PERMISSION);
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);

        for (UsbDevice device : usbManager.getDeviceList().values()) {
            tryClaimDevice(device);
        }
    }

    public void releaseHeldState() {
        for (DeviceSession session : sessions.values()) {
            session.releaseHeldState();
        }
    }

    public void stop() {
        if (!started) {
            return;
        }
        started = false;

        try {
            context.unregisterReceiver(receiver);
        } catch (IllegalArgumentException ignored) {
        }

        pendingPermissionDeviceIds.clear();
        pendingReclaimDevices.clear();
        List<DeviceSession> active = new ArrayList<>(sessions.values());
        sessions.clear();
        for (DeviceSession session : active) {
            recordTeardownThread(session);
            session.stop();
        }
    }

    private void recordTeardownThread(DeviceSession session) {
        Thread reader = session.getReaderThread();
        if (reader != null && reader.isAlive()) {
            teardownThreads.put(session.deviceId, reader);
        }
    }

    private void onSessionReaderFinished(DeviceSession session, boolean unexpectedExit) {
        Thread tracked = teardownThreads.get(session.deviceId);
        if (tracked == session.getReaderThread()) {
            teardownThreads.remove(session.deviceId);
        }
        if (unexpectedExit && sessions.get(session.deviceId) == session) {
            sessions.remove(session.deviceId);
            session.stop();
        }
        if (started) {
            UsbDevice pending = pendingReclaimDevices.remove(session.deviceId);
            if (pending != null) {
                tryClaimDevice(pending);
            }
        }
    }

    private void tryClaimDevice(UsbDevice device) {
        if (!started || device == null || usbManager == null) {
            return;
        }
        int deviceId = device.getDeviceId();
        if (sessions.containsKey(deviceId) || isKnownGamepad(device)) {
            return;
        }
        Thread prevTeardown = teardownThreads.get(deviceId);
        if (prevTeardown != null && prevTeardown.isAlive()) {
            // Wait for the previous reader thread to finish closing and re-attaching kernel drivers.
            pendingReclaimDevices.put(deviceId, device);
            return;
        }

        UsbInputDriver.Factory factory = findMatchingFactory(device);
        if (factory == null) {
            return;
        }

        if (!usbManager.hasPermission(device)) {
            if (!pendingPermissionDeviceIds.add(deviceId)) {
                return;
            }
            try {
                Intent permIntent = new Intent(ACTION_USB_KEYBOARD_PERMISSION);
                permIntent.setPackage(context.getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(
                        context, deviceId, permIntent, PendingIntent.FLAG_MUTABLE);
                usbManager.requestPermission(device, pi);
            } catch (SecurityException e) {
                pendingPermissionDeviceIds.remove(deviceId);
                LimeLog.warning("Unable to request USB keyboard permission: " + e.getMessage());
                Toast.makeText(context, R.string.error_usb_prohibited, Toast.LENGTH_LONG).show();
            }
            return;
        }

        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            LimeLog.warning("Unable to open USB keyboard device: " + device.getDeviceName());
            return;
        }

        UsbInputDriver driver = factory.open(device, connection, mainHandler, listener);
        if (driver == null) {
            connection.close();
            return;
        }

        DeviceSession session = new DeviceSession(
                deviceId, connection, driver, mainHandler, this::onSessionReaderFinished);
        session.start();
        sessions.put(deviceId, session);
    }

    private static UsbInputDriver.Factory findMatchingFactory(UsbDevice device) {
        for (UsbInputDriver.Factory factory : DRIVER_FACTORIES) {
            if (factory.canClaim(device)) {
                return factory;
            }
        }
        return null;
    }

    private static boolean isKnownGamepad(UsbDevice device) {
        return XboxOneController.canClaimDevice(device) ||
                Xbox360Controller.canClaimDevice(device) ||
                Xbox360WirelessDongle.canClaimDevice(device) ||
                ProConController.canClaimDevice(device);
    }

    static void releaseAndReattachAll(UsbDeviceConnection connection, List<UsbInterface> ifaces) {
        int fd = connection.getFileDescriptor();
        for (UsbInterface iface : ifaces) {
            try {
                connection.releaseInterface(iface);
            } catch (Exception ignored) {
            }
            if (fd >= 0) {
                try {
                    int reattach = MoonBridge.reattachUsbKernelDriver(fd, iface.getId());
                    if (reattach < 0) {
                        LimeLog.warning("reattachUsbKernelDriver returned " + reattach +
                                " for interface " + iface.getId());
                    }
                } catch (UnsatisfiedLinkError ignored) {
                }
            }
        }
    }

    static final class InterfaceMatch {
        final UsbInterface iface;
        final UsbEndpoint inEp;

        InterfaceMatch(UsbInterface iface, UsbEndpoint inEp) {
            this.iface = iface;
            this.inEp = inEp;
        }
    }

    static InterfaceMatch findHidInterface(UsbDevice device, int subclass, int protocol, int minPacketSize) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface iface = device.getInterface(i);
            if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_HID &&
                    iface.getInterfaceSubclass() == subclass &&
                    iface.getInterfaceProtocol() == protocol) {
                for (int j = 0; j < iface.getEndpointCount(); j++) {
                    UsbEndpoint ep = iface.getEndpoint(j);
                    if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_INT &&
                            ep.getDirection() == UsbConstants.USB_DIR_IN &&
                            ep.getMaxPacketSize() >= minPacketSize) {
                        return new InterfaceMatch(iface, ep);
                    }
                }
            }
        }
        return null;
    }

    private interface SessionCompletionCallback {
        void onFinished(DeviceSession session, boolean unexpectedExit);
    }

    private static final class DeviceSession {
        private final int deviceId;
        private final UsbDeviceConnection connection;
        private final UsbInputDriver driver;
        private final Handler mainHandler;
        private final SessionCompletionCallback completionCallback;

        private volatile boolean running = true;
        private volatile boolean stopped = false;
        private Thread readerThread;

        private DeviceSession(int deviceId,
                              UsbDeviceConnection connection,
                              UsbInputDriver driver,
                              Handler mainHandler,
                              SessionCompletionCallback completionCallback) {
            this.deviceId = deviceId;
            this.connection = connection;
            this.driver = driver;
            this.mainHandler = mainHandler;
            this.completionCallback = completionCallback;
        }

        void start() {
            readerThread = new Thread(this::readLoop, driver.getReaderThreadName());
            readerThread.setDaemon(false);
            readerThread.start();
        }

        Thread getReaderThread() {
            return readerThread;
        }

        private void readLoop() {
            UsbEndpoint inEndpoint = driver.getInEndpoint();
            // One packet per read. A longer request on an endpoint whose reports fill a whole packet
            // (8 bytes on a boot keyboard) waits for more packets and loses them all at the timeout.
            byte[] buffer = new byte[inEndpoint.getMaxPacketSize()];
            int fastErrors = 0;

            try {
                while (running) {
                    long beforeMs = SystemClock.uptimeMillis();
                    int len = connection.bulkTransfer(inEndpoint, buffer, buffer.length, TRANSFER_TIMEOUT_MS);
                    if (!running) {
                        break;
                    }
                    if (len < 0) {
                        long elapsedMs = SystemClock.uptimeMillis() - beforeMs;
                        if (elapsedMs < 10L) {
                            fastErrors++;
                            if (fastErrors >= 5) {
                                break;
                            }
                            SystemClock.sleep(10L);
                        } else {
                            fastErrors = 0;
                        }
                        continue;
                    }

                    fastErrors = 0;
                    driver.onPacket(buffer, len, SystemClock.uptimeMillis(), running);
                }
            } finally {
                final boolean unexpectedExit = running;
                try {
                    driver.teardownHardware();
                } finally {
                    releaseAndReattachAll(connection, driver.getClaimedInterfaces());
                    connection.close();
                    if (completionCallback != null) {
                        mainHandler.post(() -> completionCallback.onFinished(this, unexpectedExit));
                    }
                }
            }
        }

        void releaseHeldState() {
            driver.releaseHeldState();
        }

        void stop() {
            if (stopped) {
                return;
            }
            stopped = true;
            running = false;
            driver.markStopped();
            driver.releaseHeldState();
        }
    }
}
