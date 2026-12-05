package com.limelight.binding.input.driver;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.os.Handler;

import com.limelight.LimeLog;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Vendor-neutral driver for standard USB HID Boot Keyboards (subclass 1, protocol 1).
 */
final class UsbBootKeyboardDriver implements UsbInputDriver {
    private static final int HID_CLASS_REQ_OUT = 0x21;
    private static final int HID_REQ_SET_PROTOCOL = 0x0B;
    private static final int CONTROL_TIMEOUT_MS = 500;
    private static final int TEARDOWN_TIMEOUT_MS = 200;
    private static final int LOGITECH_VID = 0x046D;
    private static final int LOGITECH_PID_UNIFYING_1 = 0xC52B;
    private static final int LOGITECH_PID_UNIFYING_2 = 0xC532;

    private static boolean isLogitechUnifyingReceiver(UsbDevice device) {
        if (device.getVendorId() != LOGITECH_VID) {
            return false;
        }
        int pid = device.getProductId();
        return pid == LOGITECH_PID_UNIFYING_1 || pid == LOGITECH_PID_UNIFYING_2;
    }

    static final UsbInputDriver.Factory FACTORY = new UsbInputDriver.Factory() {
        @Override
        public boolean canClaim(UsbDevice device) {
            return !isLogitechUnifyingReceiver(device) && UsbKeyboardManager.findHidInterface(
                    device, UsbConstants.USB_INTERFACE_SUBCLASS_BOOT, 1, 8) != null;
        }

        @Override
        public UsbInputDriver open(UsbDevice device,
                                   UsbDeviceConnection connection,
                                   Handler mainHandler,
                                   UsbHidKeyboardParser.Listener listener) {
            if (isLogitechUnifyingReceiver(device)) {
                return null;
            }
            UsbKeyboardManager.InterfaceMatch match = UsbKeyboardManager.findHidInterface(
                    device, UsbConstants.USB_INTERFACE_SUBCLASS_BOOT, 1, 8);
            if (match == null) {
                return null;
            }
            if (!connection.claimInterface(match.iface, true)) {
                LimeLog.warning("Failed to claim USB keyboard interface on " + device.getDeviceName());
                return null;
            }

            int protoRes = connection.controlTransfer(
                    HID_CLASS_REQ_OUT, HID_REQ_SET_PROTOCOL, 0x0000,
                    match.iface.getId(), null, 0, CONTROL_TIMEOUT_MS);
            boolean bootSet = (protoRes >= 0);

            LimeLog.info("Claimed USB HID Boot Keyboard: " + device.getDeviceName() +
                    " (bootProtocol=" + bootSet + ")");
            return new UsbBootKeyboardDriver(
                    connection, match.iface, match.inEp, bootSet, mainHandler, listener);
        }
    };

    private final UsbDeviceConnection connection;
    private final UsbInterface kbdIface;
    private final List<UsbInterface> claimedInterfaces;
    private final UsbEndpoint inEndpoint;
    private final boolean bootProtocolSet;
    private final Handler mainHandler;
    private final UsbHidKeyboardParser.Listener listener;
    private final UsbHidKeyboardParser parser = new UsbHidKeyboardParser();
    private volatile boolean stopped = false;

    private UsbBootKeyboardDriver(UsbDeviceConnection connection,
                                  UsbInterface kbdIface,
                                  UsbEndpoint inEndpoint,
                                  boolean bootProtocolSet,
                                  Handler mainHandler,
                                  UsbHidKeyboardParser.Listener listener) {
        this.connection = connection;
        this.kbdIface = kbdIface;
        this.claimedInterfaces = Collections.singletonList(kbdIface);
        this.inEndpoint = inEndpoint;
        this.bootProtocolSet = bootProtocolSet;
        this.mainHandler = mainHandler;
        this.listener = listener;
    }

    @Override
    public String getReaderThreadName() {
        return "UsbBootKbdReader";
    }

    @Override
    public UsbEndpoint getInEndpoint() {
        return inEndpoint;
    }

    @Override
    public List<UsbInterface> getClaimedInterfaces() {
        return claimedInterfaces;
    }

    @Override
    public void onPacket(byte[] data, int length, long nowMs, boolean running) {
        int offset = resolveBootKeyboardReportOffset(data, length);
        if (offset < 0) {
            return;
        }
        final byte[] copy = Arrays.copyOf(data, length);
        mainHandler.post(() -> {
            if (!stopped) {
                parser.processBootKeyboardReport(copy, offset, copy.length, true, listener);
            }
        });
    }

    @Override
    public void teardownHardware() {
        if (bootProtocolSet) {
            connection.controlTransfer(
                    HID_CLASS_REQ_OUT, HID_REQ_SET_PROTOCOL, 0x0001,
                    kbdIface.getId(), null, 0, TEARDOWN_TIMEOUT_MS);
        }
    }

    @Override
    public void releaseHeldState() {
        parser.releaseAll(listener);
    }

    @Override
    public void markStopped() {
        stopped = true;
    }

    static int resolveBootKeyboardReportOffset(byte[] data, int length) {
        if (data == null || length < 8) {
            return -1;
        }
        if (length == 8) {
            return 0;
        }
        if (length >= 9 && data[0] == 0x01) {
            return 1;
        }
        return -1;
    }
}
