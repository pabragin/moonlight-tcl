package com.limelight.binding.input.driver;

import com.limelight.nvstream.input.MouseButtonPacket;

import java.util.Arrays;

/**
 * Vendor-neutral multi-touch touchpad gesture processor that converts normalized raw
 * finger contacts into relative cursor movement, smooth two-finger high-resolution
 * scrolling, tap clicks, and tap-and-drag gestures.
 */
public final class TouchpadGestureProcessor {
    public static final int DEFAULT_RES_UNITS_PER_MM = 39;
    public static final int ORIGIN_LOWER_LEFT = 0x01;
    public static final int ORIGIN_UPPER_LEFT = 0x03;

    private static final int MAX_FINGER_ID = 15;
    private static final float MAX_FRAME_JUMP_MM = 30.0f;
    private static final float POINTER_BASE_COUNTS_PER_MM = 6.5f;
    private static final float POINTER_MAX_COUNTS_PER_MM = 16.0f;
    private static final float POINTER_ACCEL_LOW_MM_S = 40.0f;
    private static final float POINTER_ACCEL_HIGH_MM_S = 280.0f;
    private static final float ONE_FINGER_UNLOCK_MM = 0.5f;
    private static final long ONE_FINGER_UNLOCK_MS = 180L;
    private static final long POST_SCROLL_COOLDOWN_MS = 80L;
    private static final float POST_SCROLL_BREAKOUT_MM = 2.5f;
    private static final float SCROLL_BASE_UNITS_PER_MM = 36.0f;
    private static final float SCROLL_MAX_UNITS_PER_MM = 96.0f;
    private static final float SCROLL_ACCEL_LOW_MM_S = 20.0f;
    private static final float SCROLL_ACCEL_HIGH_MM_S = 140.0f;
    private static final float SCROLL_UNLOCK_MM = 0.25f;
    private static final float SCROLL_AXIS_LOCK_MM = 2.5f;
    private static final float SCROLL_AXIS_RATIO = 1.5f;
    private static final long TAP_MAX_DURATION_MS = 220L;
    private static final float TAP_MAX_DISP_MM = 2.0f;
    private static final long TAP_DRAG_WINDOW_MS = 220L;
    private static final float TAP_DRAG_MAX_DIST_MM = 12.0f;

    public static final class TouchpadSpec {
        public final int xSize;
        public final int ySize;
        public final int maxContacts;
        public final int origin;
        public final int resUnitsPerMm;
        public final boolean flipY;

        public TouchpadSpec(int xSize, int ySize, int maxContacts, int origin, int resUnitsPerMm, boolean flipY) {
            this.xSize = xSize;
            this.ySize = ySize;
            this.maxContacts = maxContacts;
            this.origin = origin;
            this.resUnitsPerMm = Math.max(1, resUnitsPerMm);
            this.flipY = flipY;
        }
    }

    private enum ScrollAxisLock {
        NONE,
        VERTICAL,
        HORIZONTAL,
        FREE
    }

    private int ySize;
    private int resUnitsPerMm;
    private boolean flipY;

    private final boolean[] pendingPresent = new boolean[MAX_FINGER_ID + 1];
    private final int[] pendingX = new int[MAX_FINGER_ID + 1];
    private final int[] pendingY = new int[MAX_FINGER_ID + 1];

    private final boolean[] activePresent = new boolean[MAX_FINGER_ID + 1];
    private final int[] activeX = new int[MAX_FINGER_ID + 1];
    private final int[] activeY = new int[MAX_FINGER_ID + 1];
    private int activeCount = 0;

    private long gestureStartMs = 0L;
    private long lastFrameTimeMs = 0L;
    private long lastMultiFingerMs = 0L;
    private int gestureMaxFingers = 0;
    private float gestureOriginX = 0f;
    private float gestureOriginY = 0f;
    private float gestureMaxDispMm = 0f;
    private boolean gestureMoved = false;
    private boolean gestureHadButton = false;
    private float oneFingerAnchorX = 0f;
    private float oneFingerAnchorY = 0f;
    private long oneFingerStartMs = 0L;
    private boolean oneFingerMotionUnlocked = false;
    private long lastSingleTapMs = 0L;
    private float lastSingleTapX = 0f;
    private float lastSingleTapY = 0f;
    private boolean tapDragging = false;
    private int tapDragSlot = 1;
    private boolean scrollUnlocked = false;
    private ScrollAxisLock scrollAxisLock = ScrollAxisLock.NONE;
    private float scrollTotalDxMm = 0f;
    private float scrollTotalDyMm = 0f;
    private float postScrollAccumMm = 0f;

    private float pendingMoveX = 0f;
    private float pendingMoveY = 0f;
    private float pendingScrollV = 0f;
    private float pendingScrollH = 0f;

    public TouchpadGestureProcessor(TouchpadSpec spec) {
        configure(spec);
    }

    public void configure(TouchpadSpec spec) {
        if (spec == null) {
            this.ySize = 0;
            this.resUnitsPerMm = DEFAULT_RES_UNITS_PER_MM;
            this.flipY = false;
        } else {
            this.ySize = spec.ySize;
            this.resUnitsPerMm = Math.max(1, spec.resUnitsPerMm);
            this.flipY = spec.flipY;
        }
        reset();
    }

    public void reset() {
        clearPending();
        Arrays.fill(pendingX, 0);
        Arrays.fill(pendingY, 0);
        Arrays.fill(activePresent, false);
        Arrays.fill(activeX, 0);
        Arrays.fill(activeY, 0);
        activeCount = 0;
        gestureStartMs = 0L;
        lastFrameTimeMs = 0L;
        lastMultiFingerMs = 0L;
        lastSingleTapMs = 0L;
        lastSingleTapX = 0f;
        lastSingleTapY = 0f;
        tapDragging = false;
        tapDragSlot = 1;
        resetPerGestureState();
    }

    private void resetPerGestureState() {
        gestureMaxFingers = 0;
        gestureOriginX = 0f;
        gestureOriginY = 0f;
        gestureMaxDispMm = 0f;
        gestureMoved = false;
        gestureHadButton = false;
        oneFingerAnchorX = 0f;
        oneFingerAnchorY = 0f;
        oneFingerStartMs = 0L;
        oneFingerMotionUnlocked = false;
        scrollUnlocked = false;
        scrollAxisLock = ScrollAxisLock.NONE;
        scrollTotalDxMm = 0f;
        scrollTotalDyMm = 0f;
        postScrollAccumMm = 0f;
        resetRemainders();
    }

    private void resetRemainders() {
        pendingMoveX = 0f;
        pendingMoveY = 0f;
        pendingScrollV = 0f;
        pendingScrollH = 0f;
    }

    public void addContact(int fingerId, int x, int yRaw) {
        if (fingerId > 0 && fingerId <= MAX_FINGER_ID) {
            int y = flipY ? Math.max(0, ySize - yRaw) : yRaw;
            pendingPresent[fingerId] = true;
            pendingX[fingerId] = x;
            pendingY[fingerId] = y;
        }
    }

    public void discardPending() {
        clearPending();
    }

    public void commitFrame(int slot,
                            long eventTimeMs,
                            boolean padButton,
                            boolean physicalButtonsHeld,
                            UsbHidKeyboardParser parser,
                            UsbHidKeyboardParser.Listener listener) {
        if (listener == null) {
            clearPending();
            return;
        }
        boolean preButtonsHeld = physicalButtonsHeld || (parser != null && parser.hasHeldMouseButtons());
        if (parser != null) {
            parser.updateTouchpadButton(slot, padButton, listener);
        }
        boolean postButtonsHeld = physicalButtonsHeld || (parser != null && parser.hasHeldMouseButtons());
        boolean buttonsHeld = preButtonsHeld || postButtonsHeld;
        processCommittedFrame(slot, eventTimeMs, buttonsHeld, parser, listener);
        clearPending();
    }

    private static void setTapDragButton(int slot,
                                         boolean down,
                                         UsbHidKeyboardParser parser,
                                         UsbHidKeyboardParser.Listener listener) {
        if (parser != null) {
            parser.updateTapDragButton(slot, down, listener);
        } else if (listener != null) {
            listener.onMouseButton(MouseButtonPacket.BUTTON_LEFT, down);
        }
    }

    private void clearPending() {
        Arrays.fill(pendingPresent, false);
    }

    private void copyPendingToActive() {
        System.arraycopy(pendingPresent, 0, activePresent, 0, activePresent.length);
        System.arraycopy(pendingX, 0, activeX, 0, activeX.length);
        System.arraycopy(pendingY, 0, activeY, 0, activeY.length);
    }

    private int countPending() {
        int count = 0;
        for (int i = 1; i <= MAX_FINGER_ID; i++) {
            if (pendingPresent[i]) {
                count++;
            }
        }
        return count;
    }

    private void processCommittedFrame(int slot,
                                       long eventTimeMs,
                                       boolean buttonsHeld,
                                       UsbHidKeyboardParser parser,
                                       UsbHidKeyboardParser.Listener listener) {
        int newCount = countPending();
        int prevCount = activeCount;

        if (prevCount == 0 && newCount == 0) {
            return;
        }

        // Touchdown (0 -> >0)
        if (prevCount == 0) {
            resetPerGestureState();
            gestureHadButton = buttonsHeld;
            gestureStartMs = eventTimeMs;
            gestureMaxFingers = newCount;
            float sumX = 0f;
            float sumY = 0f;
            for (int i = 1; i <= MAX_FINGER_ID; i++) {
                if (pendingPresent[i]) {
                    sumX += pendingX[i];
                    sumY += pendingY[i];
                }
            }
            gestureOriginX = sumX / newCount;
            gestureOriginY = sumY / newCount;
            oneFingerAnchorX = gestureOriginX;
            oneFingerAnchorY = gestureOriginY;
            oneFingerStartMs = eventTimeMs;
            if (newCount == 1 && !buttonsHeld && lastSingleTapMs > 0L &&
                    (eventTimeMs - lastSingleTapMs) <= TAP_DRAG_WINDOW_MS) {
                float distFromTapMm = (float) Math.hypot(
                        gestureOriginX - lastSingleTapX,
                        gestureOriginY - lastSingleTapY) / resUnitsPerMm;
                if (distFromTapMm <= TAP_DRAG_MAX_DIST_MM) {
                    tapDragging = true;
                    tapDragSlot = slot;
                    gestureHadButton = true;
                    setTapDragButton(slot, true, parser, listener);
                }
            }
            if (!tapDragging && newCount >= 2) {
                lastSingleTapMs = 0L;
            }
            if (newCount >= 2) {
                lastMultiFingerMs = eventTimeMs;
            }
            copyPendingToActive();
            activeCount = newCount;
            lastFrameTimeMs = eventTimeMs;
            return;
        }

        if (buttonsHeld) {
            gestureHadButton = true;
        }

        // All fingers lifted (>0 -> 0)
        if (newCount == 0) {
            if (tapDragging) {
                tapDragging = false;
                setTapDragButton(tapDragSlot, false, parser, listener);
                if (!gestureMoved &&
                        (eventTimeMs - gestureStartMs) <= TAP_MAX_DURATION_MS &&
                        gestureMaxDispMm <= TAP_MAX_DISP_MM) {
                    lastSingleTapMs = eventTimeMs;
                    lastSingleTapX = gestureOriginX;
                    lastSingleTapY = gestureOriginY;
                } else {
                    lastSingleTapMs = 0L;
                }
            } else if (!gestureHadButton && !buttonsHeld && !gestureMoved &&
                    (eventTimeMs - gestureStartMs) <= TAP_MAX_DURATION_MS &&
                    gestureMaxDispMm <= TAP_MAX_DISP_MM) {
                if (gestureMaxFingers == 1) {
                    listener.onMouseButton(MouseButtonPacket.BUTTON_LEFT, true);
                    listener.onMouseButton(MouseButtonPacket.BUTTON_LEFT, false);
                    lastSingleTapMs = eventTimeMs;
                    lastSingleTapX = gestureOriginX;
                    lastSingleTapY = gestureOriginY;
                } else if (gestureMaxFingers == 2) {
                    listener.onMouseButton(MouseButtonPacket.BUTTON_RIGHT, true);
                    listener.onMouseButton(MouseButtonPacket.BUTTON_RIGHT, false);
                    lastSingleTapMs = 0L;
                }
            } else {
                lastSingleTapMs = 0L;
            }
            Arrays.fill(activePresent, false);
            activeCount = 0;
            lastFrameTimeMs = eventTimeMs;
            resetPerGestureState();
            return;
        }

        // Finger count transition (>0 -> different >0)
        if (newCount != prevCount) {
            if (tapDragging && newCount >= 2) {
                tapDragging = false;
                setTapDragButton(tapDragSlot, false, parser, listener);
                lastSingleTapMs = 0L;
            }
            gestureMaxFingers = Math.max(gestureMaxFingers, newCount);
            if (prevCount >= 2 || newCount >= 2) {
                lastMultiFingerMs = eventTimeMs;
            }
            resetRemainders();
            scrollAxisLock = ScrollAxisLock.NONE;
            scrollTotalDxMm = 0f;
            scrollTotalDyMm = 0f;
            scrollUnlocked = false;
            postScrollAccumMm = 0f;
            if (newCount == 1) {
                oneFingerMotionUnlocked = false;
                oneFingerStartMs = eventTimeMs;
                for (int i = 1; i <= MAX_FINGER_ID; i++) {
                    if (pendingPresent[i]) {
                        oneFingerAnchorX = pendingX[i];
                        oneFingerAnchorY = pendingY[i];
                        break;
                    }
                }
            }
            copyPendingToActive();
            activeCount = newCount;
            lastFrameTimeMs = eventTimeMs;
            return;
        }

        // Continuing 1 -> 1 finger: smooth relative cursor movement
        if (newCount == 1) {
            int singleId = -1;
            for (int i = 1; i <= MAX_FINGER_ID; i++) {
                if (activePresent[i] && pendingPresent[i]) {
                    singleId = i;
                    break;
                }
            }
            if (singleId > 0) {
                handleSingleFingerMove(singleId, eventTimeMs, listener);
            } else {
                resetRemainders();
            }
            copyPendingToActive();
            activeCount = newCount;
            lastFrameTimeMs = eventTimeMs;
            return;
        }

        // Continuing 2 -> 2 fingers: high-resolution vertical & horizontal scrolling
        if (newCount == 2) {
            lastMultiFingerMs = eventTimeMs;
            int matchedCount = 0;
            float sumDx = 0f;
            float sumDy = 0f;
            for (int i = 1; i <= MAX_FINGER_ID; i++) {
                if (activePresent[i] && pendingPresent[i]) {
                    sumDx += (pendingX[i] - activeX[i]);
                    sumDy += (pendingY[i] - activeY[i]);
                    matchedCount++;
                }
            }
            if (matchedCount == 2) {
                float avgDxMm = (sumDx * 0.5f) / resUnitsPerMm;
                float avgDyMm = (sumDy * 0.5f) / resUnitsPerMm;
                handleTwoFingerScroll(avgDxMm, avgDyMm, eventTimeMs, listener);
            } else {
                resetRemainders();
            }
            copyPendingToActive();
            activeCount = newCount;
            lastFrameTimeMs = eventTimeMs;
            return;
        }

        // 3+ fingers continuing: update anchors only
        lastMultiFingerMs = eventTimeMs;
        copyPendingToActive();
        activeCount = newCount;
        lastFrameTimeMs = eventTimeMs;
    }

    private void handleSingleFingerMove(int fingerId, long eventTimeMs, UsbHidKeyboardParser.Listener listener) {
        float dxMm = (pendingX[fingerId] - activeX[fingerId]) / (float) resUnitsPerMm;
        float dyMm = (pendingY[fingerId] - activeY[fingerId]) / (float) resUnitsPerMm;
        float distMm = (float) Math.hypot(dxMm, dyMm);
        if (distMm > MAX_FRAME_JUMP_MM) {
            return;
        }

        float dispFromOriginMm = (float) Math.hypot(
                pendingX[fingerId] - gestureOriginX,
                pendingY[fingerId] - gestureOriginY) / resUnitsPerMm;
        if (dispFromOriginMm > gestureMaxDispMm) {
            gestureMaxDispMm = dispFromOriginMm;
        }

        if (gestureMaxFingers >= 2 && (eventTimeMs - lastMultiFingerMs) < POST_SCROLL_COOLDOWN_MS) {
            postScrollAccumMm += distMm;
            if (postScrollAccumMm < POST_SCROLL_BREAKOUT_MM) {
                return;
            }
        }

        float dispFromSingleAnchorMm = (float) Math.hypot(
                pendingX[fingerId] - oneFingerAnchorX,
                pendingY[fingerId] - oneFingerAnchorY) / resUnitsPerMm;
        if (!oneFingerMotionUnlocked &&
                (dispFromSingleAnchorMm >= ONE_FINGER_UNLOCK_MM ||
                        (eventTimeMs - oneFingerStartMs) >= ONE_FINGER_UNLOCK_MS)) {
            oneFingerMotionUnlocked = true;
            gestureMoved = true;
        }

        if (!oneFingerMotionUnlocked || (dxMm == 0f && dyMm == 0f)) {
            return;
        }

        float gain = computeAccelGain(distMm, eventTimeMs,
                POINTER_ACCEL_LOW_MM_S, POINTER_ACCEL_HIGH_MM_S,
                POINTER_BASE_COUNTS_PER_MM, POINTER_MAX_COUNTS_PER_MM);

        pendingMoveX += dxMm * gain;
        pendingMoveY += dyMm * gain;

        int mx = Math.round(pendingMoveX);
        int my = Math.round(pendingMoveY);
        pendingMoveX -= mx;
        pendingMoveY -= my;

        if (mx != 0 || my != 0) {
            listener.onMouseMove(mx, my);
        }
    }

    private void handleTwoFingerScroll(float avgDxMm,
                                       float avgDyMm,
                                       long eventTimeMs,
                                       UsbHidKeyboardParser.Listener listener) {
        float distMm = (float) Math.hypot(avgDxMm, avgDyMm);
        if (distMm > MAX_FRAME_JUMP_MM) {
            return;
        }

        scrollTotalDxMm += Math.abs(avgDxMm);
        scrollTotalDyMm += Math.abs(avgDyMm);
        float totalScrollMm = scrollTotalDxMm + scrollTotalDyMm;
        if (totalScrollMm > gestureMaxDispMm) {
            gestureMaxDispMm = totalScrollMm;
        }

        if (!scrollUnlocked && totalScrollMm >= SCROLL_UNLOCK_MM) {
            scrollUnlocked = true;
        }
        if (!scrollUnlocked) {
            return;
        }

        if (scrollAxisLock == ScrollAxisLock.NONE && totalScrollMm >= SCROLL_AXIS_LOCK_MM) {
            if (scrollTotalDyMm >= scrollTotalDxMm * SCROLL_AXIS_RATIO) {
                scrollAxisLock = ScrollAxisLock.VERTICAL;
            } else if (scrollTotalDxMm >= scrollTotalDyMm * SCROLL_AXIS_RATIO) {
                scrollAxisLock = ScrollAxisLock.HORIZONTAL;
            } else {
                scrollAxisLock = ScrollAxisLock.FREE;
            }
        }

        float effDxMm;
        float effDyMm;
        switch (scrollAxisLock) {
            case VERTICAL:
                effDxMm = 0f;
                effDyMm = avgDyMm;
                break;
            case HORIZONTAL:
                effDxMm = avgDxMm;
                effDyMm = 0f;
                break;
            case FREE:
                effDxMm = avgDxMm;
                effDyMm = avgDyMm;
                break;
            case NONE:
            default:
                if (Math.abs(avgDyMm) >= Math.abs(avgDxMm) * 1.2f) {
                    effDxMm = 0f;
                    effDyMm = avgDyMm;
                } else if (Math.abs(avgDxMm) >= Math.abs(avgDyMm) * 1.2f) {
                    effDxMm = avgDxMm;
                    effDyMm = 0f;
                } else {
                    effDxMm = avgDxMm;
                    effDyMm = avgDyMm;
                }
                break;
        }

        float unitsPerMm = computeAccelGain(distMm, eventTimeMs,
                SCROLL_ACCEL_LOW_MM_S, SCROLL_ACCEL_HIGH_MM_S,
                SCROLL_BASE_UNITS_PER_MM, SCROLL_MAX_UNITS_PER_MM);

        // Standard Windows wheel orientation: fingers down (dy > 0) -> negative delta (scroll down).
        float deltaV = -effDyMm * unitsPerMm;
        float deltaH = effDxMm * unitsPerMm;

        if ((pendingScrollV < 0f && deltaV > 0f) || (pendingScrollV > 0f && deltaV < 0f)) {
            pendingScrollV = 0f;
        }
        if ((pendingScrollH < 0f && deltaH > 0f) || (pendingScrollH > 0f && deltaH < 0f)) {
            pendingScrollH = 0f;
        }

        pendingScrollV += deltaV;
        int vOut = (int) pendingScrollV;
        pendingScrollV -= vOut;

        pendingScrollH += deltaH;
        int hOut = (int) pendingScrollH;
        pendingScrollH -= hOut;

        if (vOut != 0 || hOut != 0) {
            gestureMoved = true;
            listener.onHighResScroll(clampShort(vOut), clampShort(hOut));
        }
    }

    private float computeAccelGain(float distMm,
                                   long eventTimeMs,
                                   float lowSpeedMmS,
                                   float highSpeedMmS,
                                   float baseGain,
                                   float maxGain) {
        float dtSec = clamp((eventTimeMs - lastFrameTimeMs) / 1000.0f, 0.004f, 0.050f);
        float speedMmPerSec = distMm / dtSec;
        float t = clamp((speedMmPerSec - lowSpeedMmS) / (highSpeedMmS - lowSpeedMmS), 0f, 1f);
        return baseGain + t * (maxGain - baseGain);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static short clampShort(int value) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
    }
}
