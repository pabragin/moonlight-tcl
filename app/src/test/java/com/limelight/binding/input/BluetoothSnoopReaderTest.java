package com.limelight.binding.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.limelight.nvstream.jni.MoonBridge;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BluetoothSnoopReaderTest {
    /** An ACL packet as captured from an Ultimate 3 on the TV (H4 type first). */
    private static final String ULTIMATE3_PACKET =
            "02322025002100" + "6e00" + "a1" + "0108807f807f0000000000000000" + "64" + "75071b02c21ffeff0000feff" + "c5b3e701" + "00";

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static final class Capture implements BluetoothSnoopReader.Listener {
        int handle = -1, length, down = -1;
        byte[] report;

        @Override
        public void onHidInputReport(int aclHandle, byte[] buffer, int offset, int length) {
            handle = aclHandle;
            this.length = length;
            report = java.util.Arrays.copyOfRange(buffer, offset, offset + length);
        }

        @Override
        public void onLinkDown(int aclHandle) {
            down = aclHandle;
        }
    }

    @Test
    public void hidInputReportIsCutOutOfAnAclPacket() {
        Capture capture = new Capture();
        BluetoothSnoopReader reader = new BluetoothSnoopReader(capture);
        byte[] packet = hex(ULTIMATE3_PACKET);
        reader.dispatch(packet, packet.length);
        assertEquals(0x032, capture.handle);
        assertEquals(32, capture.length);
        assertEquals(0x01, capture.report[0]);

        assertTrue(EightBitDoReport.matches(capture.report, 0, capture.length));
        int status = EightBitDoReport.batteryStatus(capture.report, 0);
        assertEquals(100, EightBitDoReport.batteryPercent(status));
        assertEquals(MoonBridge.LI_BATTERY_STATE_DISCHARGING, EightBitDoReport.batteryState(status));

        // Lying still, face up: gravity along +y, nothing turning
        float[] accel = new float[3];
        EightBitDoReport.accel(capture.report, 0, accel);
        assertEquals(9.73f, accel[1], 0.05f);
        assertEquals(-0.65f, accel[0], 0.05f);
        assertEquals(-2.29f, accel[2], 0.05f);
        float[] gyro = new float[3];
        EightBitDoReport.gyro(capture.report, 0, gyro);
        assertEquals(0f, gyro[0], 0.01f);
        assertEquals(-0.12f, gyro[1], 0.01f);
        assertEquals(0.12f, gyro[2], 0.01f);
    }

    @Test
    public void otherTrafficIsIgnored() {
        Capture capture = new Capture();
        BluetoothSnoopReader reader = new BluetoothSnoopReader(capture);
        // ATT on the fixed LE channel 4
        byte[] att = hex("0240200700030004001b2a00");
        reader.dispatch(att, att.length);
        // a continuation fragment
        byte[] fragment = hex(ULTIMATE3_PACKET);
        fragment[2] = 0x10;
        reader.dispatch(fragment, fragment.length);
        // a HID handshake instead of input data
        byte[] handshake = hex(ULTIMATE3_PACKET);
        handshake[9] = 0x00;
        reader.dispatch(handshake, handshake.length);
        assertEquals(-1, capture.handle);
    }

    @Test
    public void linksAreKnownByAddressFromConnectToDisconnect() {
        Capture capture = new Capture();
        BluetoothSnoopReader reader = new BluetoothSnoopReader(capture);
        assertNull(reader.addressOf(0x032));
        // Connection Complete: status 0, handle 0x0032, address A4:C1:38:A3:88:CA, ACL, no encryption
        byte[] up = hex("04030b00" + "3200" + "ca88a338c1a4" + "0100");
        reader.dispatch(up, up.length);
        assertEquals("A4:C1:38:A3:88:CA", reader.addressOf(0x032));
        // Disconnection Complete: status 0, handle 0x0032, reason 0x13
        byte[] down = hex("04050400" + "3200" + "13");
        reader.dispatch(down, down.length);
        assertNull(reader.addressOf(0x032));
        assertEquals(0x032, capture.down);
    }

    @Test
    public void chargingFlagAndFullLevel() {
        assertEquals(MoonBridge.LI_BATTERY_STATE_CHARGING, EightBitDoReport.batteryState(0x80 | 56));
        assertEquals(56, EightBitDoReport.batteryPercent(0x80 | 56));
        assertEquals(MoonBridge.LI_BATTERY_STATE_FULL, EightBitDoReport.batteryState(0x80 | 100));
        assertEquals(-1, EightBitDoReport.batteryPercent(0x7F));
        assertTrue(EightBitDoReport.isSupportedPad(0x2dc8, 0x202f));
        assertFalse(EightBitDoReport.isSupportedPad(0x2dc8, 0x3012));
        assertFalse(EightBitDoReport.matches(new byte[12], 0, 12));
    }
}
