package com.limelight.binding.input.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.limelight.binding.input.driver.LogitechUnifyingDriver.LogitechHidppController.RawTouchpadState;
import com.limelight.nvstream.input.MouseButtonPacket;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LogitechUnifyingDriverTest {

    private static final TouchpadGestureProcessor.TouchpadSpec SPEC =
            new TouchpadGestureProcessor.TouchpadSpec(
                    3200, 1800, 2,
                    TouchpadGestureProcessor.ORIGIN_LOWER_LEFT,
                    40, true);

    private static final class RecordingTransport implements LogitechUnifyingDriver.HidppTransport {
        final List<String> calls = new ArrayList<>();
        final List<Boolean> djSuppressFlags = new ArrayList<>();
        final List<byte[]> rawXyReports = new ArrayList<>();
        TouchpadGestureProcessor.TouchpadSpec configuredSpec;
        int configuredSlot = -1;
        boolean running = true;

        @Override
        public int sendHidpp20Long(int devIdx, int featureIdx, int functionId, byte... params) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("HIDPP:%d:%02X:%02X", devIdx, featureIdx & 0xFF, functionId & 0xFF));
            if (params != null && params.length > 0) {
                sb.append(":");
                for (byte p : params) {
                    sb.append(String.format("%02X", p & 0xFF));
                }
            }
            calls.add(sb.toString());
            return 20;
        }

        @Override
        public int sendDjMode(boolean enable) {
            calls.add("DJ:" + (enable ? "ON" : "OFF"));
            return 15;
        }

        @Override
        public void sleepMs(long ms) {
            calls.add("SLEEP:" + ms);
        }

        @Override
        public void onRawTouchpadConfigured(int slot, TouchpadGestureProcessor.TouchpadSpec spec) {
            configuredSlot = slot;
            configuredSpec = spec;
        }

        @Override
        public void onRawXyReport(int slot, byte[] report, int length, long eventTimeMs) {
            rawXyReports.add(Arrays.copyOf(report, length));
        }

        @Override
        public void onDjReport(byte[] report, int length, boolean suppressMotionAndScroll) {
            djSuppressFlags.add(suppressMotionAndScroll);
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    private static final class RecordedListener implements UsbHidKeyboardParser.Listener {
        final List<String> events = new ArrayList<>();
        final List<int[]> highResScrolls = new ArrayList<>();

        @Override
        public void onKey(short wireKey, boolean down, byte modifiers, int hidUsage) {
            events.add(String.format("KEY:%04X:%s:%02X:%02X",
                    wireKey & 0xFFFF, down ? "D" : "U", modifiers & 0xFF, hidUsage & 0xFF));
        }

        @Override
        public void onMouseMove(int dx, int dy) {
            events.add("MOVE:" + dx + "," + dy);
        }

        @Override
        public void onMouseButton(byte button, boolean down) {
            events.add("BTN:" + button + ":" + (down ? "D" : "U"));
        }

        @Override
        public void onMouseScroll(int vTicks, int hTicks) {
            events.add("SCROLL:" + vTicks + "," + hTicks);
        }

        @Override
        public void onHighResScroll(short vUnits, short hUnits) {
            highResScrolls.add(new int[] {vUnits, hUnits});
        }

        @Override
        public void onTvVolumeKey(int consumerUsage) {
            events.add(String.format("VOL:%04X", consumerUsage));
        }
    }

    private static byte[] djMouseMotion(int devIdx, int dx) {
        byte[] pkt = new byte[15];
        pkt[0] = 0x20;
        pkt[1] = (byte) devIdx;
        pkt[2] = 0x02;
        pkt[5] = (byte) dx;
        return pkt;
    }

    private static byte[] djConnectNotif(int devIdx, boolean linkLoss) {
        byte[] pkt = new byte[15];
        pkt[0] = 0x20;
        pkt[1] = (byte) devIdx;
        pkt[2] = 0x42;
        pkt[3] = (byte) (linkLoss ? 0x01 : 0x00);
        return pkt;
    }

    private static byte[] hidppResponse(int devIdx, int featIdx, int funcId, byte... payload) {
        byte[] pkt = new byte[20];
        pkt[0] = 0x11;
        pkt[1] = (byte) devIdx;
        pkt[2] = (byte) featIdx;
        pkt[3] = (byte) ((funcId & 0xF0) | 0x0A);
        if (payload != null) {
            System.arraycopy(payload, 0, pkt, 4, Math.min(payload.length, 16));
        }
        return pkt;
    }

    private static byte[] hidppRawInfo(int devIdx, int featIdx, int xSize, int ySize, int maxContacts, int origin, int resDpi) {
        byte[] pkt = hidppResponse(devIdx, featIdx, 0x00);
        pkt[4] = (byte) (xSize >> 8);
        pkt[5] = (byte) (xSize & 0xFF);
        pkt[6] = (byte) (ySize >> 8);
        pkt[7] = (byte) (ySize & 0xFF);
        pkt[11] = (byte) maxContacts;
        pkt[12] = (byte) origin;
        pkt[17] = (byte) (resDpi >> 8);
        pkt[18] = (byte) (resDpi & 0xFF);
        return pkt;
    }

    private static byte[] hidppRawXyEvent(int devIdx, int featIdx) {
        byte[] pkt = new byte[20];
        pkt[0] = 0x11;
        pkt[1] = (byte) devIdx;
        pkt[2] = (byte) featIdx;
        pkt[3] = 0x00;
        pkt[12] = 0x01;
        pkt[19] = 0x01;
        return pkt;
    }

    private static byte[] hidppError(boolean shortErr1p0, int devIdx, int featIdx, int funcId, int errCode) {
        byte[] pkt = new byte[shortErr1p0 ? 7 : 20];
        pkt[0] = (byte) (shortErr1p0 ? 0x10 : 0x11);
        pkt[1] = (byte) devIdx;
        pkt[2] = (byte) (shortErr1p0 ? 0x8F : 0xFF);
        pkt[3] = (byte) featIdx;
        pkt[4] = (byte) ((funcId & 0xF0) | 0x0A);
        pkt[5] = (byte) errCode;
        return pkt;
    }

    private static void encodeRawXySlot(byte[] report, int offset,
                                        int contactType, int contactStatus,
                                        int x, int yRaw, int fingerId) {
        report[offset] = (byte) (((contactType & 0x03) << 6) | ((x >> 8) & 0x3F));
        report[offset + 1] = (byte) (x & 0xFF);
        report[offset + 2] = (byte) (((contactStatus & 0x03) << 6) | ((yRaw >> 8) & 0x3F));
        report[offset + 3] = (byte) (yRaw & 0xFF);
        report[offset + 6] = (byte) ((report[offset + 6] & 0x0F) | ((fingerId & 0x0F) << 4));
    }

    private static byte[] buildRawXyPacket(boolean endOfFrame, boolean spurious, boolean button,
                                           int fingerCount,
                                           int id1, int type1, int status1, int x1, int y1,
                                           int id2, int type2, int status2, int x2, int y2) {
        byte[] report = new byte[20];
        report[0] = 0x11;
        report[1] = 0x01;
        report[2] = 0x0C;
        report[3] = 0x00;
        if (fingerCount > 0) {
            encodeRawXySlot(report, 6, type1, status1, x1, y1, id1);
            encodeRawXySlot(report, 13, type2, status2, x2, y2, id2);
        }
        int frameFlags = (endOfFrame ? 0x01 : 0x00) | (spurious ? 0x02 : 0x00) | (button ? 0x04 : 0x00);
        report[12] = (byte) frameFlags;
        report[19] = (byte) (fingerCount & 0x0F);
        return report;
    }

    @Test
    public void fullProbeTransitionsToActiveForwardsRawXyAndTearsDownInOrder() {
        RecordingTransport transport = new RecordingTransport();
        LogitechUnifyingDriver.LogitechHidppController controller =
                new LogitechUnifyingDriver.LogitechHidppController(transport);

        controller.handleDjReport(djMouseMotion(1, 5), 15, 100L);
        assertEquals(RawTouchpadState.QUERYING_FEATURE, controller.getSlotState(1));
        assertEquals("HIDPP:1:00:00:6100", transport.calls.get(0));
        assertFalse(transport.djSuppressFlags.get(0));

        controller.handleHidppReport(hidppResponse(1, 0x00, 0x00, (byte) 0x0C), 20, 110L);
        assertEquals(RawTouchpadState.QUERYING_RAW_INFO, controller.getSlotState(1));
        assertEquals("HIDPP:1:0C:00", transport.calls.get(1));

        controller.handleHidppReport(hidppRawInfo(1, 0x0C, 3200, 1800, 2, 0x01, 1020), 20, 120L);
        assertEquals(1, transport.configuredSlot);
        assertNotNull(transport.configuredSpec);
        assertEquals(RawTouchpadState.ENABLING_ENHANCED, controller.getSlotState(1));
        assertEquals("HIDPP:1:0C:20:05", transport.calls.get(2));

        controller.handleHidppReport(hidppResponse(1, 0x0C, 0x20), 20, 130L);
        assertEquals(RawTouchpadState.ACTIVE, controller.getSlotState(1));

        controller.handleHidppReport(hidppRawXyEvent(1, 0x0C), 20, 140L);
        assertEquals(1, transport.rawXyReports.size());

        transport.calls.clear();
        controller.teardownHardware();
        assertEquals(Arrays.asList("HIDPP:1:0C:20:00", "SLEEP:30", "DJ:OFF"), transport.calls);
    }

    @Test
    public void fallsBackToBasicHandlesSleepErrorsReconnectAndDjPauseSuppression() {
        RecordingTransport transport = new RecordingTransport();
        LogitechUnifyingDriver.LogitechHidppController controller =
                new LogitechUnifyingDriver.LogitechHidppController(transport);

        controller.handleDjReport(djMouseMotion(1, 1), 15, 100L);
        controller.handleHidppReport(hidppResponse(1, 0x00, 0x00, (byte) 0x0C), 20, 110L);
        controller.handleHidppReport(hidppRawInfo(1, 0x0C, 3200, 1800, 2, 0x01, 1020), 20, 120L);
        transport.calls.clear();
        controller.handleHidppReport(hidppError(false, 1, 0x0C, 0x20, 0x02), 20, 130L);
        assertEquals(RawTouchpadState.ENABLING_BASIC, controller.getSlotState(1));
        assertEquals("HIDPP:1:0C:20:01", transport.calls.get(0));
        controller.handleHidppReport(hidppResponse(1, 0x0C, 0x20), 20, 140L);
        assertEquals(RawTouchpadState.ACTIVE, controller.getSlotState(1));

        // Slot 2 sleep retry + permanent fatal error
        controller.handleDjReport(djMouseMotion(2, 1), 15, 100L);
        controller.handleHidppReport(hidppError(true, 2, 0x00, 0x00, 0x09), 7, 110L);
        assertEquals(RawTouchpadState.UNPROBED, controller.getSlotState(2));
        controller.handleDjReport(djMouseMotion(2, 1), 15, 200L);
        controller.handleHidppReport(hidppError(true, 2, 0x00, 0x00, 0x03), 7, 210L);
        assertEquals(RawTouchpadState.UNSUPPORTED, controller.getSlotState(2));

        // Reconnect notification re-arms ACTIVE slot 1 with 500 ms debounce
        transport.calls.clear();
        controller.handleDjReport(djConnectNotif(1, false), 15, 700L);
        assertEquals(Arrays.asList("HIDPP:1:0C:20:01"), transport.calls);
        transport.calls.clear();
        controller.handleDjReport(djConnectNotif(1, false), 15, 900L);
        controller.handleDjReport(djConnectNotif(1, true), 15, 1500L);
        assertTrue(transport.calls.isEmpty());

        // DJ pause suppression: 1-2 packets suppressed; 3rd over >= 50 ms triggers fallback & re-arm
        controller.handleHidppReport(hidppRawXyEvent(1, 0x0C), 20, 1500L);
        transport.calls.clear();
        transport.djSuppressFlags.clear();
        controller.handleDjReport(djMouseMotion(1, 5), 15, 3500L);
        controller.handleDjReport(djMouseMotion(1, 5), 15, 3520L);
        assertEquals(Arrays.asList(true, true), transport.djSuppressFlags);
        assertTrue(transport.calls.isEmpty());
        controller.handleDjReport(djMouseMotion(1, 5), 15, 3560L);
        assertEquals(Arrays.asList(true, true, false), transport.djSuppressFlags);
        assertEquals(Arrays.asList("HIDPP:1:0C:20:01"), transport.calls);

        // Stopped transport suppresses new HID++ control transfers
        transport.running = false;
        transport.calls.clear();
        controller.handleDjReport(djMouseMotion(3, 1), 15, 4000L);
        assertEquals(RawTouchpadState.UNPROBED, controller.getSlotState(3));
        assertTrue(transport.calls.isEmpty());
    }

    @Test
    public void decodesDjKeyboardMouseAndConsumerPacketsAcrossSlots() {
        UsbHidKeyboardParser parser = new UsbHidKeyboardParser();
        RecordedListener listener = new RecordedListener();

        // DJ Keyboard (slot 1): Left Win + ISO 102nd key (0x64)
        byte[] djKbd = new byte[15];
        djKbd[0] = 0x20;
        djKbd[1] = 0x01;
        djKbd[2] = 0x01;
        djKbd[3] = 0x08;
        djKbd[4] = 0x64;
        LogitechUnifyingDriver.decodeDjReport(djKbd, djKbd.length, false, parser, listener);
        assertEquals(Arrays.asList("KEY:805B:D:08:E3", "KEY:80E2:D:08:64"), listener.events);

        // DJ Mouse (slot 2): Left Click, dx = -5 (0xFFB), dy = -12 (0xFF4), vWheel = -1, hWheel = +2
        listener.events.clear();
        byte[] djMouse = new byte[15];
        djMouse[0] = 0x20;
        djMouse[1] = 0x02;
        djMouse[2] = 0x02;
        djMouse[3] = 0x01;
        djMouse[5] = (byte) 0xFB;
        djMouse[6] = 0x4F;
        djMouse[7] = (byte) 0xFF;
        djMouse[8] = (byte) -1;
        djMouse[9] = 2;
        LogitechUnifyingDriver.decodeDjReport(djMouse, djMouse.length, false, parser, listener);
        assertEquals(Arrays.asList(
                "BTN:" + MouseButtonPacket.BUTTON_LEFT + ":D",
                "MOVE:-5,-12",
                "SCROLL:-1,2"), listener.events);

        // DJ Consumer (slot 1): Volume Up + Play/Pause
        listener.events.clear();
        byte[] djConsumer = new byte[15];
        djConsumer[0] = 0x20;
        djConsumer[1] = 0x01;
        djConsumer[2] = 0x03;
        djConsumer[3] = (byte) 0xE9;
        djConsumer[5] = (byte) 0xCD;
        LogitechUnifyingDriver.decodeDjReport(djConsumer, djConsumer.length, false, parser, listener);
        assertEquals(Arrays.asList("VOL:00E9", "KEY:80B3:D:08:00"), listener.events);
    }

    @Test
    public void parsesHidppRawInfoAndHandlesMultiPacketAndSpuriousRawXyFrames() {
        assertNull(LogitechUnifyingDriver.parseHidppRawInfo(null, 20));
        assertNull(LogitechUnifyingDriver.parseHidppRawInfo(new byte[18], 18));

        TouchpadGestureProcessor.TouchpadSpec info = LogitechUnifyingDriver.parseHidppRawInfo(
                hidppRawInfo(1, 0x0C, 3200, 1800, 5, TouchpadGestureProcessor.ORIGIN_LOWER_LEFT, 1020), 20);
        assertNotNull(info);
        assertEquals(3200, info.xSize);
        assertEquals(1800, info.ySize);
        assertEquals(5, info.maxContacts);
        assertTrue(info.flipY);
        assertEquals(40, info.resUnitsPerMm);

        TouchpadGestureProcessor.TouchpadSpec upper = LogitechUnifyingDriver.parseHidppRawInfo(
                hidppRawInfo(1, 0x0C, 2000, 1200, 2, TouchpadGestureProcessor.ORIGIN_UPPER_LEFT, 0), 20);
        assertNotNull(upper);
        assertFalse(upper.flipY);
        assertEquals(TouchpadGestureProcessor.DEFAULT_RES_UNITS_PER_MM, upper.resUnitsPerMm);

        TouchpadGestureProcessor proc = new TouchpadGestureProcessor(SPEC);
        RecordedListener listener = new RecordedListener();

        // Start 2-finger gesture then send 2-packet 3-finger frame (endOfFrame=false defers commit -> no scroll)
        LogitechUnifyingDriver.processHidppRawXyReport(
                buildRawXyPacket(true, false, false, 2, 1, 0, 1, 200, 800, 2, 0, 1, 600, 800),
                20, 90L, false, proc, null, listener);
        LogitechUnifyingDriver.processHidppRawXyReport(
                buildRawXyPacket(false, false, false, 3, 1, 0, 1, 200, 700, 2, 0, 1, 600, 700),
                20, 100L, false, proc, null, listener);
        assertTrue(listener.highResScrolls.isEmpty());
        LogitechUnifyingDriver.processHidppRawXyReport(
                buildRawXyPacket(true, false, false, 3, 3, 0, 1, 1000, 700, 0, 0, 0, 0, 0),
                20, 100L, false, proc, null, listener);
        assertTrue(listener.highResScrolls.isEmpty());

        // Spurious flag discards partial packet
        LogitechUnifyingDriver.processHidppRawXyReport(
                buildRawXyPacket(true, false, false, 2, 1, 0, 1, 200, 700, 2, 0, 1, 600, 700),
                20, 110L, false, proc, null, listener);
        listener.highResScrolls.clear();
        LogitechUnifyingDriver.processHidppRawXyReport(
                buildRawXyPacket(false, false, false, 3, 1, 0, 1, 200, 500, 2, 0, 1, 600, 500),
                20, 120L, false, proc, null, listener);
        LogitechUnifyingDriver.processHidppRawXyReport(
                buildRawXyPacket(true, true, false, 3, 3, 0, 1, 1000, 500, 0, 0, 0, 0, 0),
                20, 120L, false, proc, null, listener);
        assertTrue(listener.highResScrolls.isEmpty());
    }
}
