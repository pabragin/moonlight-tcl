package com.limelight.binding.input.driver;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.os.Handler;

import java.util.List;

/**
 * Pluggable transport/protocol handler for a claimed USB HID keyboard/mouse device.
 */
interface UsbInputDriver {
    interface Factory {
        boolean canClaim(UsbDevice device);
        UsbInputDriver open(UsbDevice device,
                            UsbDeviceConnection connection,
                            Handler mainHandler,
                            UsbHidKeyboardParser.Listener listener);
    }

    String getReaderThreadName();
    UsbEndpoint getInEndpoint();
    List<UsbInterface> getClaimedInterfaces();
    void onPacket(byte[] data, int length, long nowMs, boolean running);
    void teardownHardware();
    void releaseHeldState();
    void markStopped();
}
