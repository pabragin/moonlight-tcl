package com.limelight.binding.input;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MouseDeltaAccumulatorTest {

    @Test
    public void carriesSubPixelFractionalRemainders() {
        MouseDeltaAccumulator acc = new MouseDeltaAccumulator();
        assertEquals(0, acc.scale(0.4f, 1.0f));
        assertEquals(1, acc.scale(0.4f, 1.0f));
        assertEquals(0, acc.scale(0.4f, 1.0f));
    }

    @Test
    public void appliesSpeedFactorAndNegativeDeltas() {
        MouseDeltaAccumulator acc = new MouseDeltaAccumulator();
        assertEquals(1, acc.scale(1.0f, 0.6f));
        assertEquals(0, acc.scale(1.0f, 0.6f));
        assertEquals(1, acc.scale(1.0f, 0.6f));

        acc.reset();
        assertEquals(-2, acc.scale(-1.5f, 1.5f));
        assertEquals(-2, acc.scale(-1.5f, 1.5f));
    }

    @Test
    public void clampsToShortBoundsAndResetsRemainder() {
        MouseDeltaAccumulator acc = new MouseDeltaAccumulator();
        assertEquals(1, acc.scale(0.6f, 1.0f));
        acc.reset();
        assertEquals(0, acc.scale(0.4f, 1.0f));

        acc.reset();
        assertEquals(Short.MAX_VALUE, acc.scaleToShort(40000f, 1.0f));
        acc.reset();
        assertEquals(Short.MIN_VALUE, acc.scaleToShort(-40000f, 1.0f));
    }

    @Test
    public void ignoresNonFiniteInputsWithoutPoisoningRemainder() {
        MouseDeltaAccumulator acc = new MouseDeltaAccumulator();
        assertEquals(0, acc.scale(0.4f, 1.0f));
        assertEquals(0, acc.scale(Float.NaN, 1.0f));
        assertEquals(0, acc.scale(Float.POSITIVE_INFINITY, 1.0f));
        assertEquals(1, acc.scale(0.4f, 1.0f));
    }
}
