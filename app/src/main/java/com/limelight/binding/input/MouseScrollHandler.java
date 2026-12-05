package com.limelight.binding.input;

import android.view.MotionEvent;

/**
 * Handles mouse and touchpad scroll events: sums batched historical samples
 * and preserves fractional sub-unit precision across events.
 */
public class MouseScrollHandler {
    public interface Sink {
        void sendVertical(short delta);
        void sendHorizontal(short delta);
    }

    public static final float WHEEL_DELTA = 120.0f;
    static final long REMAINDER_RESET_MS = 250L;
    private static final int AXIS_V = 0;
    private static final int AXIS_H = 1;

    private final Sink sink;

    private final float[] pending = new float[2];
    private long lastEventTimeMs = 0L;

    public MouseScrollHandler(Sink sink) {
        this.sink = sink;
    }

    public void onScrollEvent(MotionEvent event) {
        if (event == null) {
            return;
        }
        float vAxis = 0f;
        float hAxis = 0f;
        int historySize = event.getHistorySize();
        for (int i = 0; i < historySize; i++) {
            vAxis += event.getHistoricalAxisValue(MotionEvent.AXIS_VSCROLL, i);
            hAxis += event.getHistoricalAxisValue(MotionEvent.AXIS_HSCROLL, i);
        }
        vAxis += event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        hAxis += event.getAxisValue(MotionEvent.AXIS_HSCROLL);
        onScrollAxes(vAxis, hAxis, event.getEventTime());
    }

    public void onScrollAxes(float vAxis, float hAxis, long eventTimeMs) {
        if (lastEventTimeMs != 0L && eventTimeMs - lastEventTimeMs > REMAINDER_RESET_MS) {
            pending[AXIS_V] = 0f;
            pending[AXIS_H] = 0f;
        }
        lastEventTimeMs = eventTimeMs;

        short wholeV = accumulateAxis(AXIS_V, vAxis);
        short wholeH = accumulateAxis(AXIS_H, hAxis);

        if (wholeV != 0) {
            sink.sendVertical(wholeV);
        }
        if (wholeH != 0) {
            sink.sendHorizontal(wholeH);
        }
    }

    private short accumulateAxis(int axis, float axisDelta) {
        if (!Float.isFinite(axisDelta) || axisDelta == 0f) {
            return 0;
        }
        float deltaUnits = axisDelta * WHEEL_DELTA;
        if ((pending[axis] < 0f && deltaUnits > 0f) || (pending[axis] > 0f && deltaUnits < 0f)) {
            pending[axis] = 0f;
        }
        pending[axis] += deltaUnits;
        int whole = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, (int) pending[axis]));
        pending[axis] -= whole;
        return (short) whole;
    }

    public void reset() {
        pending[AXIS_V] = 0f;
        pending[AXIS_H] = 0f;
        lastEventTimeMs = 0L;
    }
}
