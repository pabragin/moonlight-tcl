package com.limelight.binding.input;

import static org.junit.Assert.assertEquals;

import android.view.InputDevice;
import android.view.MotionEvent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MouseScrollHandlerTest {

    private static final class RecordingSink implements MouseScrollHandler.Sink {
        final List<Short> vertical = new ArrayList<>();
        final List<Short> horizontal = new ArrayList<>();

        @Override
        public void sendVertical(short delta) {
            vertical.add(delta);
        }

        @Override
        public void sendHorizontal(short delta) {
            horizontal.add(delta);
        }
    }

    @Test
    public void onScrollEvent_sumsHistoricalBatchedSamples() {
        RecordingSink sink = new RecordingSink();
        MouseScrollHandler handler = new MouseScrollHandler(sink);

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, -0.25f);
        coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, 0.125f);

        MotionEvent event = MotionEvent.obtain(
                100L, 100L, MotionEvent.ACTION_SCROLL, 1, props, coords,
                0, 0, 1f, 1f, 5, 0, InputDevice.SOURCE_MOUSE, 0);

        MotionEvent.PointerCoords[] currentCoords = new MotionEvent.PointerCoords[1];
        currentCoords[0] = new MotionEvent.PointerCoords();
        currentCoords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, -0.75f);
        currentCoords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, 0.375f);
        event.addBatch(108L, currentCoords, 0);

        try {
            handler.onScrollEvent(event);
        } finally {
            event.recycle();
        }

        assertEquals(1, sink.vertical.size());
        assertEquals((short) -120, sink.vertical.get(0).shortValue());
        assertEquals(1, sink.horizontal.size());
        assertEquals((short) 60, sink.horizontal.get(0).shortValue());
    }

    @Test
    public void fractionalRemainderAccumulatesAndResetsOnReversalOrIdle() {
        RecordingSink sink = new RecordingSink();
        MouseScrollHandler handler = new MouseScrollHandler(sink);

        // 0.005 * 120 = 0.6 per event -> first truncates to 0, second reaches 1.2 -> emits 1
        handler.onScrollAxes(0.005f, 0f, 100L);
        assertEquals(0, sink.vertical.size());
        handler.onScrollAxes(0.005f, 0f, 110L);
        assertEquals(1, sink.vertical.size());
        assertEquals((short) 1, sink.vertical.get(0).shortValue());

        // Remaining +0.2 should be cleared on direction reversal
        handler.onScrollAxes(-0.005f, 0f, 120L);
        assertEquals(1, sink.vertical.size());
        handler.onScrollAxes(-0.005f, 0f, 130L);
        assertEquals(2, sink.vertical.size());
        assertEquals((short) -1, sink.vertical.get(1).shortValue());

        // Remaining -0.2 should be cleared after idle gap > 250ms
        handler.onScrollAxes(0.005f, 0f, 500L);
        assertEquals(2, sink.vertical.size());
    }

    @Test
    public void reset_clearsPendingRemainders() {
        RecordingSink sink = new RecordingSink();
        MouseScrollHandler handler = new MouseScrollHandler(sink);

        // 0.005 * 120 = 0.6 stays pending; reset discards it
        handler.onScrollAxes(0.005f, 0.005f, 100L);
        assertEquals(0, sink.vertical.size());
        assertEquals(0, sink.horizontal.size());

        handler.reset();

        // Another 0.005 still leaves only 0.6 (below 1.0), proving remainder was cleared
        handler.onScrollAxes(0.005f, 0.005f, 110L);
        assertEquals(0, sink.vertical.size());
        assertEquals(0, sink.horizontal.size());
    }

    @Test
    public void ignoresNonFiniteAxesWithoutPoisoningRemainder() {
        RecordingSink sink = new RecordingSink();
        MouseScrollHandler handler = new MouseScrollHandler(sink);

        handler.onScrollAxes(0.005f, 0.005f, 100L);
        handler.onScrollAxes(Float.NaN, Float.NEGATIVE_INFINITY, 110L);
        assertEquals(0, sink.vertical.size());
        assertEquals(0, sink.horizontal.size());

        handler.onScrollAxes(0.005f, 0.005f, 120L);
        assertEquals(1, sink.vertical.size());
        assertEquals(1, sink.horizontal.size());
    }
}
