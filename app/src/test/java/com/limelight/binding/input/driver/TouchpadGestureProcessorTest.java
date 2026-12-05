package com.limelight.binding.input.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.limelight.nvstream.input.MouseButtonPacket;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class TouchpadGestureProcessorTest {

    private static final TouchpadGestureProcessor.TouchpadSpec LOWER_LEFT_SPEC =
            new TouchpadGestureProcessor.TouchpadSpec(
                    3200, 1800, 2,
                    TouchpadGestureProcessor.ORIGIN_LOWER_LEFT,
                    40, true);

    private static final class RecordingListener implements UsbHidKeyboardParser.Listener {
        final List<int[]> moves = new ArrayList<>();
        final List<int[]> highResScrolls = new ArrayList<>();
        final List<String> buttons = new ArrayList<>();

        @Override
        public void onKey(short wireKey, boolean down, byte modifiers, int hidUsage) {
        }

        @Override
        public void onMouseMove(int dx, int dy) {
            moves.add(new int[] {dx, dy});
        }

        @Override
        public void onMouseButton(byte button, boolean down) {
            buttons.add(button + ":" + (down ? "D" : "U"));
        }

        @Override
        public void onMouseScroll(int vTicks, int hTicks) {
        }

        @Override
        public void onHighResScroll(short vUnits, short hUnits) {
            highResScrolls.add(new int[] {vUnits, hUnits});
        }

        @Override
        public void onTvVolumeKey(int consumerUsage) {
        }

        void clear() {
            moves.clear();
            highResScrolls.clear();
            buttons.clear();
        }

        int totalMoveX() {
            int sum = 0;
            for (int[] m : moves) {
                sum += m[0];
            }
            return sum;
        }

        int totalMoveY() {
            int sum = 0;
            for (int[] m : moves) {
                sum += m[1];
            }
            return sum;
        }

        int totalScrollV() {
            int sum = 0;
            for (int[] s : highResScrolls) {
                sum += s[0];
            }
            return sum;
        }

        int totalScrollH() {
            int sum = 0;
            for (int[] s : highResScrolls) {
                sum += s[1];
            }
            return sum;
        }
    }

    private static void sendOne(TouchpadGestureProcessor proc,
                                int id,
                                int x,
                                int yRaw,
                                long timeMs,
                                boolean padBtn,
                                boolean physicalHeld,
                                UsbHidKeyboardParser parser,
                                UsbHidKeyboardParser.Listener listener) {
        proc.addContact(id, x, yRaw);
        proc.commitFrame(1, timeMs, padBtn, physicalHeld, parser, listener);
    }

    private static void sendTwo(TouchpadGestureProcessor proc,
                                int id1, int x1, int y1,
                                int id2, int x2, int y2,
                                long timeMs,
                                boolean physicalHeld,
                                UsbHidKeyboardParser parser,
                                UsbHidKeyboardParser.Listener listener) {
        proc.addContact(id1, x1, y1);
        proc.addContact(id2, x2, y2);
        proc.commitFrame(1, timeMs, false, physicalHeld, parser, listener);
    }

    private static void sendLift(TouchpadGestureProcessor proc,
                                 long timeMs,
                                 boolean padBtn,
                                 boolean physicalHeld,
                                 UsbHidKeyboardParser parser,
                                 UsbHidKeyboardParser.Listener listener) {
        proc.commitFrame(1, timeMs, padBtn, physicalHeld, parser, listener);
    }

    @Test
    public void singleFingerFiltersMicroJitterFlipsYClampsOvershootAndEmitsSmoothMotion() {
        TouchpadGestureProcessor proc = new TouchpadGestureProcessor(LOWER_LEFT_SPEC);
        RecordingListener listener = new RecordingListener();

        sendOne(proc, 1, 500, 1000, 100L, false, false, null, listener);
        // Micro-jitter (< 0.5 mm = < 20 units at 40 units/mm) stays quiet
        sendOne(proc, 1, 510, 995, 108L, false, false, null, listener);
        assertTrue(listener.moves.isEmpty());

        // Move right +60 units and DOWN (lower-left origin: yRaw decreases 1000 -> 920)
        sendOne(proc, 1, 560, 920, 116L, false, false, null, listener);
        assertEquals(1, listener.moves.size());
        assertTrue(listener.totalMoveX() > 0);
        assertTrue(listener.totalMoveY() > 0);

        sendLift(proc, 150L, false, false, null, listener);
        assertTrue("Moved gesture must not emit tap click on lift", listener.buttons.isEmpty());

        // Overshoot yRaw > ySize clamps to flipped Y=0 cleanly
        listener.clear();
        sendOne(proc, 2, 500, 1760, 500L, false, false, null, listener); // y = 40
        sendOne(proc, 2, 500, 1900, 520L, false, false, null, listener); // clamped y = 0 -> dy = -40
        assertTrue("Expected negative dy when yRaw clamps at ySize", listener.totalMoveY() < 0);
    }

    @Test
    public void singleFingerTapRulesAndClickpadAntiDoubleClick() {
        TouchpadGestureProcessor proc = new TouchpadGestureProcessor(LOWER_LEFT_SPEC);
        UsbHidKeyboardParser parser = new UsbHidKeyboardParser();
        RecordingListener listener = new RecordingListener();

        // 1. Quick tap (< 220 ms) -> Left Click Down + Up
        sendOne(proc, 1, 400, 800, 100L, false, false, parser, listener);
        sendOne(proc, 1, 405, 803, 140L, false, false, parser, listener);
        sendLift(proc, 180L, false, false, parser, listener);
        assertEquals(2, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":D", listener.buttons.get(0));
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":U", listener.buttons.get(1));

        // 2. Slow press (> 220 ms) -> no tap
        listener.clear();
        sendOne(proc, 2, 400, 800, 600L, false, false, parser, listener);
        sendLift(proc, 860L, false, false, parser, listener);
        assertTrue(listener.buttons.isEmpty());

        // 3. Clickpad button press while resting finger on pad emits single mechanical click (no double-click on lift)
        listener.clear();
        sendOne(proc, 3, 400, 800, 1200L, true, false, parser, listener);
        sendLift(proc, 1260L, false, false, parser, listener);
        assertEquals(2, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":D", listener.buttons.get(0));
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":U", listener.buttons.get(1));

        // 4. Button released 20 ms before finger lift also suppresses synthetic tap
        listener.clear();
        sendOne(proc, 4, 400, 800, 1600L, true, false, parser, listener);
        sendOne(proc, 4, 400, 800, 1630L, false, false, parser, listener);
        sendLift(proc, 1650L, false, false, parser, listener);
        assertEquals(2, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":D", listener.buttons.get(0));
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":U", listener.buttons.get(1));

        // 5. External physical button held suppresses tap
        listener.clear();
        sendOne(proc, 5, 400, 800, 2000L, false, true, null, listener);
        sendLift(proc, 2050L, false, true, null, listener);
        assertTrue(listener.buttons.isEmpty());
    }

    @Test
    public void twoFingerScrollTapAndAxisLockBehaveCorrectly() {
        TouchpadGestureProcessor proc = new TouchpadGestureProcessor(LOWER_LEFT_SPEC);
        RecordingListener listener = new RecordingListener();

        // Sub-millimeter 2-finger downward drag emits tiny negative deltas
        sendTwo(proc, 1, 400, 1000, 2, 800, 1000, 100L, false, null, listener);
        sendTwo(proc, 1, 400, 995, 2, 800, 995, 108L, false, null, listener);
        sendTwo(proc, 1, 400, 990, 2, 800, 990, 116L, false, null, listener);
        sendTwo(proc, 1, 400, 985, 2, 800, 985, 124L, false, null, listener);
        sendTwo(proc, 1, 400, 980, 2, 800, 980, 132L, false, null, listener);

        assertTrue(listener.highResScrolls.size() >= 2);
        for (int[] s : listener.highResScrolls) {
            assertTrue("Expected negative vUnits and sub-notch delta, got " + s[0],
                    s[0] < 0 && Math.abs(s[0]) < 20);
            assertEquals(0, s[1]);
        }
        assertTrue(listener.totalScrollV() < 0);

        // Upward drag emits positive delta and suppresses 2-finger tap
        listener.clear();
        sendTwo(proc, 1, 400, 990, 2, 800, 990, 152L, false, null, listener);
        sendTwo(proc, 1, 400, 1000, 2, 800, 1000, 172L, false, null, listener);
        assertTrue(listener.totalScrollV() > 0);
        sendLift(proc, 190L, false, false, null, listener);
        assertTrue(listener.buttons.isEmpty());

        // Axis lock suppresses slight horizontal drift
        listener.clear();
        sendTwo(proc, 3, 400, 1200, 4, 800, 1200, 400L, false, null, listener);
        sendTwo(proc, 3, 410, 1080, 4, 810, 1080, 416L, false, null, listener);
        listener.clear();
        sendTwo(proc, 3, 440, 1000, 4, 840, 1000, 432L, false, null, listener);
        assertTrue(listener.totalScrollV() < 0);
        assertEquals(0, listener.totalScrollH());
        sendLift(proc, 450L, false, false, null, listener);

        // Quick 2-finger tap -> Right Click
        listener.clear();
        sendTwo(proc, 5, 400, 800, 6, 800, 800, 700L, false, null, listener);
        sendLift(proc, 760L, false, false, null, listener);
        assertEquals(2, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_RIGHT + ":D", listener.buttons.get(0));
        assertEquals(MouseButtonPacket.BUTTON_RIGHT + ":U", listener.buttons.get(1));

        // Fast swipe accelerates more than equal-distance slow drag
        listener.clear();
        sendTwo(proc, 7, 400, 1200, 8, 800, 1200, 1000L, false, null, listener);
        sendTwo(proc, 7, 400, 1120, 8, 800, 1120, 1012L, false, null, listener);
        int fastTotal = listener.totalScrollV();
        sendLift(proc, 1050L, false, false, null, listener);

        listener.clear();
        sendTwo(proc, 9, 400, 1200, 10, 800, 1200, 1300L, false, null, listener);
        sendTwo(proc, 9, 400, 1180, 10, 800, 1180, 1340L, false, null, listener);
        sendTwo(proc, 9, 400, 1160, 10, 800, 1160, 1380L, false, null, listener);
        sendTwo(proc, 9, 400, 1140, 10, 800, 1140, 1420L, false, null, listener);
        sendTwo(proc, 9, 400, 1120, 10, 800, 1120, 1460L, false, null, listener);
        int slowTotal = listener.totalScrollV();
        assertTrue(Math.abs(fastTotal) > Math.abs(slowTotal));
    }

    @Test
    public void postScrollTransitionsPreventJumpsAndDiscardPendingWorks() {
        TouchpadGestureProcessor proc = new TouchpadGestureProcessor(LOWER_LEFT_SPEC);
        RecordingListener listener = new RecordingListener();

        sendTwo(proc, 1, 500, 1000, 2, 900, 1000, 100L, false, null, listener);
        sendTwo(proc, 1, 500, 940, 2, 900, 940, 120L, false, null, listener);
        // 2 -> 1 transition re-anchors deadzone
        sendOne(proc, 1, 500, 940, 130L, false, false, null, listener);
        listener.clear();

        // Within 80 ms cooldown -> suppressed
        sendOne(proc, 1, 530, 940, 150L, false, false, null, listener);
        assertTrue(listener.moves.isEmpty());

        // Past 80 ms cooldown with small jitter (< 0.5 mm) -> still suppressed by re-anchored deadzone
        sendOne(proc, 1, 510, 940, 220L, false, false, null, listener);
        assertTrue("Expected re-anchored 0.5mm deadzone after 2->1 transition", listener.moves.isEmpty());

        // Deliberate move > 0.5 mm resumes motion
        sendOne(proc, 1, 560, 940, 236L, false, false, null, listener);
        assertTrue(listener.totalMoveX() > 0);

        // discardPending discards staged contact cleanly
        listener.clear();
        proc.addContact(3, 100, 100);
        proc.discardPending();
        sendLift(proc, 260L, false, false, null, listener);
        assertTrue(listener.buttons.isEmpty());
    }

    @Test
    public void tapAndDragHoldsLeftButtonSupportsTripleClickAndDeduplicatesWithParser() {
        TouchpadGestureProcessor proc = new TouchpadGestureProcessor(LOWER_LEFT_SPEC);
        UsbHidKeyboardParser parser = new UsbHidKeyboardParser();
        RecordingListener listener = new RecordingListener();

        // 1. Tap 1 + touchdown 2 within 220 ms + drag -> LEFT held while moving -> LEFT:U on lift
        sendOne(proc, 1, 500, 900, 100L, false, false, parser, listener);
        sendLift(proc, 150L, false, false, parser, listener);
        sendOne(proc, 2, 520, 900, 260L, false, false, parser, listener);
        assertEquals(3, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":D", listener.buttons.get(0));
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":U", listener.buttons.get(1));
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":D", listener.buttons.get(2));

        sendOne(proc, 2, 620, 900, 280L, false, false, parser, listener);
        assertTrue(listener.totalMoveX() > 0);
        sendLift(proc, 400L, false, false, parser, listener);
        assertEquals(4, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":U", listener.buttons.get(3));

        // 2. Quick triple-click emits exact 3 pairs
        listener.clear();
        sendOne(proc, 4, 500, 900, 1000L, false, false, parser, listener);
        sendLift(proc, 1040L, false, false, parser, listener);
        sendOne(proc, 5, 505, 900, 1140L, false, false, parser, listener);
        sendLift(proc, 1180L, false, false, parser, listener);
        sendOne(proc, 6, 510, 900, 1280L, false, false, parser, listener);
        sendLift(proc, 1320L, false, false, parser, listener);
        assertEquals(6, listener.buttons.size());

        // 3. Adding 2nd finger cancels tap-and-drag cleanly while overlapping physical Left Click keeps button held
        listener.clear();
        sendOne(proc, 7, 500, 900, 2000L, false, false, parser, listener);
        sendLift(proc, 2040L, false, false, parser, listener);
        sendOne(proc, 8, 500, 900, 2120L, false, false, parser, listener); // tap-drag D
        parser.processMouseReport(1, 0x01, 0, 0, 0, 0, true, listener); // overlaps tap-drag D
        sendTwo(proc, 8, 500, 900, 9, 800, 900, 2150L, true, parser, listener); // releases tap-drag, physical still held
        assertEquals(3, listener.buttons.size());
        parser.releaseAll(listener);
        assertEquals(4, listener.buttons.size());
        assertEquals(MouseButtonPacket.BUTTON_LEFT + ":U", listener.buttons.get(3));
    }
}
