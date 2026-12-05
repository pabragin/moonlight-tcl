package com.limelight.binding.input;

/**
 * Scales relative mouse motion deltas while carrying sub-pixel fractional remainders
 * across events so slow cursor movement is not lost to integer truncation.
 */
public final class MouseDeltaAccumulator {
    private float remainder;

    public int scale(float delta, float factor) {
        if (!Float.isFinite(delta) || !Float.isFinite(factor)) {
            return 0;
        }
        float scaled = delta * factor + remainder;
        if (!Float.isFinite(scaled)) {
            remainder = 0f;
            return 0;
        }
        int whole = Math.round(scaled);
        remainder = scaled - whole;
        return whole;
    }

    public short scaleToShort(float delta, float factor) {
        int whole = scale(delta, factor);
        if (whole > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        if (whole < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        return (short) whole;
    }

    public void reset() {
        remainder = 0f;
    }
}
