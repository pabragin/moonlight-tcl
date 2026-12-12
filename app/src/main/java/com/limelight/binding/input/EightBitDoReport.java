package com.limelight.binding.input;

import com.limelight.nvstream.jni.MoonBridge;

/**
 * The input report of 8BitDo pads in their own Bluetooth mode, as SDL reads it (SDL_hidapi_8bitdo.c)
 * and as captured from an Ultimate 3 (2dc8:202f): report ID 0x01, 32 bytes with the ID, about 200 a
 * second. Byte 14 is the charge (bit 7 charging, bits 6-0 percent), bytes 15-26 six little-endian
 * shorts: accelerometer x, y, z, gyroscope x, y, z.
 */
public final class EightBitDoReport {
    public static final int VENDOR_ID = 0x2dc8;
    private static final int REPORT_ID = 0x01;
    private static final int BATTERY_OFFSET = 14;
    private static final int SENSORS_OFFSET = 15;
    private static final int MIN_LENGTH = SENSORS_OFFSET + 12;

    /** Gyroscope full scale: +-2000 degrees a second over a signed short (SDL) */
    private static final float GYRO_DPS_PER_UNIT = 2000f / 32767f;
    /**
     * Accelerometer: the Ultimate 3 at rest reads about 8360 units (measured), so 8192 to the g. SDL's
     * figure of 4096 would make gravity 2 g on this pad.
     */
    private static final float ACCEL_MPS2_PER_UNIT = 9.80665f / 8192f;

    static final int STUCK_BATTERY_STATUS = 100;
    private static final String PREF_BATTERY_MOVED = "pad_raw_battery_moved";

    private EightBitDoReport() {
    }

    /** Pads whose Bluetooth report has this layout with the sensors always on. */
    public static boolean isSupportedPad(int vendorId, int productId) {
        return vendorId == VENDOR_ID && productId == 0x202f; // Ultimate 3
    }

    public static boolean matches(byte[] buffer, int offset, int length) {
        return length >= MIN_LENGTH && (buffer[offset] & 0xFF) == REPORT_ID;
    }

    /** The raw charge byte; changes only when the level or the cable does. */
    public static int batteryStatus(byte[] buffer, int offset) {
        return buffer[offset + BATTERY_OFFSET] & 0xFF;
    }

    /** 0..100, or -1 when the byte is not a level. */
    public static int batteryPercent(int status) {
        int level = status & 0x7F;
        return level <= 100 ? level : -1;
    }

    /**
     * Whether the charge byte can be shown. The Ultimate 3 sends "100 %, not charging" over Bluetooth whatever
     * its real charge is (seen unchanged over days of play; its 2.4G dongle reported a low level at the same
     * moment). That one value is held back until the pad has sent any other, which is remembered for good.
     */
    public static boolean batteryTrusted(android.content.SharedPreferences prefs, int status) {
        if (status != STUCK_BATTERY_STATUS) {
            if (!prefs.getBoolean(PREF_BATTERY_MOVED, false)) {
                prefs.edit().putBoolean(PREF_BATTERY_MOVED, true).apply();
            }
            return true;
        }
        return prefs.getBoolean(PREF_BATTERY_MOVED, false);
    }

    public static byte batteryState(int status) {
        if ((status & 0x80) == 0) {
            return MoonBridge.LI_BATTERY_STATE_DISCHARGING;
        }
        return (status & 0x7F) >= 100 ? MoonBridge.LI_BATTERY_STATE_FULL : MoonBridge.LI_BATTERY_STATE_CHARGING;
    }

    /**
     * Accelerometer in m/s2 in the axes the stream protocol uses for gamepads (SDL's: x to the right,
     * y up out of the face of the pad, z towards the player), after SDL's rotation for this hardware.
     */
    public static void accel(byte[] buffer, int offset, float[] out) {
        int x = sensor(buffer, offset, 0), y = sensor(buffer, offset, 1), z = sensor(buffer, offset, 2);
        out[0] = -y * ACCEL_MPS2_PER_UNIT;
        out[1] = z * ACCEL_MPS2_PER_UNIT;
        out[2] = -x * ACCEL_MPS2_PER_UNIT;
    }

    /** Gyroscope in degrees a second, same axes: pitch, yaw, roll. */
    public static void gyro(byte[] buffer, int offset, float[] out) {
        int x = sensor(buffer, offset, 3), y = sensor(buffer, offset, 4), z = sensor(buffer, offset, 5);
        out[0] = -y * GYRO_DPS_PER_UNIT;
        out[1] = z * GYRO_DPS_PER_UNIT;
        out[2] = -x * GYRO_DPS_PER_UNIT;
    }

    private static int sensor(byte[] buffer, int offset, int index) {
        int at = offset + SENSORS_OFFSET + index * 2;
        return (short) ((buffer[at] & 0xFF) | (buffer[at + 1] << 8));
    }
}
