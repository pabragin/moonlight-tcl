package com.limelight.shell;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.net.LocalServerSocket;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reconnects classic-Bluetooth gamepads that call the TV but never open their HID channels themselves
 * (8BitDo Ultimate 3: it pages the TV, authenticates, then waits; Android only opens HID when it made
 * the connection, so the link is dropped after four idle seconds and the pad blinks for ever).
 *
 * Opening HID from the host side is BluetoothHidHost.connect(), which needs BLUETOOTH_PRIVILEGED. An
 * app cannot hold that; the adb shell user does. So this is not part of the app at run time: it is a
 * plain Java program inside the APK, started as the shell user with app_process:
 *
 *   CLASSPATH=$(pm path com.limelight.tcl | cut -d: -f2) app_process /system/bin \
 *       --nice-name=moonlight_padreconnect com.limelight.shell.PadReconnectDaemon
 *
 * It watches the bonded classic gamepads; when one has a link to the TV but no HID connection, it asks
 * the HID host to connect. It never pages a pad that is switched off, and it leaves alone devices whose
 * HID connection the user has forbidden. It runs until the TV reboots or the app is updated or removed;
 * PadReconnectStarter starts it from the app.
 */
@SuppressLint("MissingPermission")
public final class PadReconnectDaemon {
    private static final String TAG = "PadReconnect";
    /** Abstract socket held for the daemon's lifetime, so that a second copy exits at once */
    private static final String LOCK_NAME = "moonlight-tcl-padreconnect";
    private static final int PROFILE_HID_HOST = 4;
    private static final int CONNECTION_POLICY_ALLOWED = 100;

    private static final long POLL_MS = 250;
    private static final long BONDED_REFRESH_MS = 10_000;
    /** After a connect request: the stack needs a moment, and a pad that refuses is not asked in a loop */
    private static final long RETRY_BACKOFF_MS = 3_000;

    private static volatile BluetoothProfile hidHost;
    /**
     * Held for the life of the process: an unreachable LocalServerSocket is closed by its finalizer, and with it
     * the lock that keeps a second copy out.
     */
    @SuppressWarnings({"FieldCanBeLocal", "unused"})
    private static LocalServerSocket instanceLock;

    private PadReconnectDaemon() {
    }

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable t) {
            log("fatal: " + Log.getStackTraceString(t));
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        try {
            instanceLock = new LocalServerSocket(LOCK_NAME);
        } catch (java.io.IOException e) {
            log("already running");
            return;
        }

        Looper.prepareMainLooper();
        final Context context = systemContext();
        initializeMainlineModules();
        final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            log("no Bluetooth adapter");
            return;
        }
        // The profile proxy is bound through the Bluetooth manager's binder; the context is only carried along
        boolean asked = adapter.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                hidHost = proxy;
                log("HID host bound");
            }

            @Override
            public void onServiceDisconnected(int profile) {
                // Bluetooth went off; the proxy binds again by itself when it comes back
                hidHost = null;
                log("HID host unbound");
            }
        }, PROFILE_HID_HOST);
        if (!asked) {
            log("HID host profile not available");
            return;
        }

        Thread watcher = new Thread(() -> watch(adapter), "watch");
        watcher.setDaemon(true);
        watcher.start();
        log("started, uid " + android.os.Process.myUid());
        Looper.loop();
    }

    @SuppressWarnings("InfiniteLoopStatement")
    private static void watch(BluetoothAdapter adapter) {
        List<BluetoothDevice> pads = new ArrayList<>();
        Map<String, Long> notBefore = new HashMap<>();
        long bondedReadAt = 0;
        while (true) {
            try {
                BluetoothProfile host = hidHost;
                long now = SystemClock.uptimeMillis();
                if (host != null) {
                    if (bondedReadAt == 0 || now - bondedReadAt >= BONDED_REFRESH_MS) {
                        exitIfAppIsGone();
                        pads = classicGamepads(adapter);
                        bondedReadAt = now;
                    }
                    for (BluetoothDevice pad : pads) {
                        Long wait = notBefore.get(pad.getAddress());
                        if (wait != null && now < wait) {
                            continue;
                        }
                        if (!hasLink(pad) || host.getConnectionState(pad) != BluetoothProfile.STATE_DISCONNECTED) {
                            continue;
                        }
                        notBefore.put(pad.getAddress(), now + RETRY_BACKOFF_MS);
                        if (connectionPolicy(host, pad) != CONNECTION_POLICY_ALLOWED) {
                            continue;
                        }
                        boolean accepted = (Boolean) call(host, "connect", new Class<?>[] {BluetoothDevice.class}, pad);
                        log("link without HID from " + pad.getAddress() + ": connect " + (accepted ? "requested" : "refused"));
                    }
                }
                else {
                    bondedReadAt = 0;
                }
            } catch (Throwable t) {
                log("watch: " + t);
                bondedReadAt = 0;
            }
            SystemClock.sleep(POLL_MS);
        }
    }

    /** The APK this runs from was replaced or removed: an update starts its own copy, an uninstall wants none. */
    private static void exitIfAppIsGone() {
        String apk = System.getenv("CLASSPATH");
        if (apk != null && !new java.io.File(apk).exists()) {
            log("the app is gone, exiting");
            System.exit(0);
        }
    }

    /** Bonded input peripherals on classic Bluetooth. LE pads are reconnected by the stack itself. */
    private static List<BluetoothDevice> classicGamepads(BluetoothAdapter adapter) {
        List<BluetoothDevice> result = new ArrayList<>();
        Set<BluetoothDevice> bonded = adapter.isEnabled() ? adapter.getBondedDevices() : null;
        if (bonded == null) {
            return result;
        }
        for (BluetoothDevice device : bonded) {
            if (device.getType() == BluetoothDevice.DEVICE_TYPE_LE) {
                continue;
            }
            BluetoothClass cls = device.getBluetoothClass();
            if (cls != null && cls.getMajorDeviceClass() == BluetoothClass.Device.Major.PERIPHERAL) {
                result.add(device);
            }
        }
        return result;
    }

    /** BluetoothDevice.isConnected(): a baseband link to the device exists, whatever runs over it */
    private static boolean hasLink(BluetoothDevice device) throws Exception {
        return (Boolean) call(device, "isConnected", new Class<?>[0]);
    }

    private static int connectionPolicy(BluetoothProfile host, BluetoothDevice device) throws Exception {
        return (Integer) call(host, "getConnectionPolicy", new Class<?>[] {BluetoothDevice.class}, device);
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = target.getClass().getMethod(name, types);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause instanceof Exception ? (Exception) cause : e;
        }
    }

    /** A context for a process that is not an app; null when the platform does not hand one out. */
    static Context systemContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Constructor<?> constructor = activityThread.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object thread = constructor.newInstance();
            Field current = activityThread.getDeclaredField("sCurrentActivityThread");
            current.setAccessible(true);
            current.set(null, thread);
            Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
            getSystemContext.setAccessible(true);
            return (Context) getSystemContext.invoke(thread);
        } catch (Throwable t) {
            log("no system context: " + t);
            return null;
        }
    }

    /**
     * An app's main thread registers the mainline modules' service managers at start; without that the
     * Bluetooth framework cannot find its manager service and there is no adapter.
     */
    private static void initializeMainlineModules() {
        try {
            Class.forName("android.app.ActivityThread").getMethod("initializeMainlineModules").invoke(null);
        } catch (Throwable t) {
            log("mainline modules not initialized: " + t);
        }
    }

    private static void log(String message) {
        Log.i(TAG, message);
        System.out.println(message);
    }
}
