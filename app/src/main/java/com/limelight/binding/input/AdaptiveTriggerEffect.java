package com.limelight.binding.input;

/**
 * A DualSense adaptive trigger effect as the host forwards it (one mode byte and ten parameter bytes
 * per trigger), reduced to what a plain vibration motor in a trigger can show.
 *
 * A DualSense pushes back against the finger; a motor can only buzz. So: the vibration effects play as
 * vibration over the part of the trigger's travel they cover, and the resistance effects become one
 * short tick at the point where the real trigger would give way.
 *
 * Parameter layouts as in the widely used "DualSense trigger effect" notes (the trigger's travel is cut
 * into ten zones; strengths are 3-bit values, one per zone or one for the whole effect).
 */
public final class AdaptiveTriggerEffect {
    public static final int NONE = 0;
    /** Buzz while the trigger is between start and end */
    public static final int VIBRATION = 1;
    /** One tick when the trigger passes tickAt on its way in */
    public static final int RESISTANCE = 2;

    public static final AdaptiveTriggerEffect OFF = new AdaptiveTriggerEffect(NONE, 0, 0, 0, 0);

    /** How long a resistance tick lasts */
    public static final int TICK_MS = 70;

    private static final int ZONES = 10;

    public final int kind;
    /** Trigger travel, 0..255 */
    public final int start, end, tickAt;
    /** Motor level, 0..65535 */
    public final int strength;

    private AdaptiveTriggerEffect(int kind, int start, int end, int tickAt, int strength) {
        this.kind = kind;
        this.start = start;
        this.end = end;
        this.tickAt = tickAt;
        this.strength = strength;
    }

    public static AdaptiveTriggerEffect parse(int mode, byte[] p) {
        if (p == null || p.length < ZONES) {
            return OFF;
        }
        switch (mode & 0xFF) {
            case 0x21: // feedback: resistance from a zone on, a strength per zone
            case 0x26: { // vibration: the same layout, amplitudes instead of forces
                int zones = zones(p);
                if (zones == 0) {
                    return OFF;
                }
                long strengths = (p[2] & 0xFFL) | ((p[3] & 0xFFL) << 8) | ((p[4] & 0xFFL) << 16) | ((p[5] & 0xFFL) << 24);
                int strongest = 0;
                for (int zone = 0; zone < ZONES; zone++) {
                    if ((zones & (1 << zone)) != 0) {
                        strongest = Math.max(strongest, (int) ((strengths >> (3 * zone)) & 7) + 1);
                    }
                }
                int from = position(Integer.numberOfTrailingZeros(zones));
                return (mode & 0xFF) == 0x26
                        ? new AdaptiveTriggerEffect(VIBRATION, from, 255, 0, level(strongest))
                        : new AdaptiveTriggerEffect(RESISTANCE, from, 255, from, level(strongest));
            }
            case 0x25: { // weapon: resistance between two zones, then the trigger gives way
                int zones = zones(p);
                if (zones == 0) {
                    return OFF;
                }
                return new AdaptiveTriggerEffect(RESISTANCE, position(Integer.numberOfTrailingZeros(zones)), 255,
                        position(highestZone(zones)), level((p[2] & 7) + 1));
            }
            case 0x22: { // bow: as weapon, with a snap back
                int zones = zones(p);
                if (zones == 0) {
                    return OFF;
                }
                int strongest = Math.max(p[2] & 7, (p[2] >> 3) & 7) + 1;
                return new AdaptiveTriggerEffect(RESISTANCE, position(Integer.numberOfTrailingZeros(zones)), 255,
                        position(highestZone(zones)), level(strongest));
            }
            case 0x23: { // galloping: a rhythm between two zones, no amplitude of its own
                int zones = zones(p);
                if (zones == 0) {
                    return OFF;
                }
                return new AdaptiveTriggerEffect(VIBRATION, position(Integer.numberOfTrailingZeros(zones)),
                        position(highestZone(zones) + 1), 0, level(5));
            }
            case 0x27: { // machine: two alternating amplitudes between two zones
                int zones = zones(p);
                int strongest = Math.max(p[2] & 7, (p[2] >> 3) & 7);
                if (zones == 0 || strongest == 0) {
                    return OFF;
                }
                return new AdaptiveTriggerEffect(VIBRATION, position(Integer.numberOfTrailingZeros(zones)),
                        position(highestZone(zones) + 1), 0, level(strongest + 1));
            }
            case 0x01: { // simple feedback: position and force, 0..255 each
                int force = p[1] & 0xFF;
                return force == 0 ? OFF : new AdaptiveTriggerEffect(RESISTANCE, p[0] & 0xFF, 255, p[0] & 0xFF, force * 257);
            }
            case 0x02: { // simple weapon: start, end, force
                int force = p[2] & 0xFF;
                return force == 0 ? OFF : new AdaptiveTriggerEffect(RESISTANCE, p[0] & 0xFF, 255, p[1] & 0xFF, force * 257);
            }
            case 0x06: { // simple vibration: frequency, amplitude, position
                int amplitude = p[1] & 0xFF;
                return amplitude == 0 ? OFF : new AdaptiveTriggerEffect(VIBRATION, p[2] & 0xFF, 255, 0, amplitude * 257);
            }
            default: // 0x00 and 0x05 switch the effect off; anything unknown stays silent
                return OFF;
        }
    }

    /** The level for a vibration effect with the trigger at this point of its travel (0..255). */
    public int vibrationAt(int triggerPosition) {
        return kind == VIBRATION && triggerPosition >= start && triggerPosition <= end ? strength : 0;
    }

    /** A resistance effect ticks when the trigger has just moved in past the point where it gives way. */
    public boolean ticksBetween(int previousPosition, int triggerPosition) {
        return kind == RESISTANCE && previousPosition < tickAt && triggerPosition >= tickAt;
    }

    private static int zones(byte[] p) {
        return ((p[0] & 0xFF) | ((p[1] & 0xFF) << 8)) & ((1 << ZONES) - 1);
    }

    private static int highestZone(int zones) {
        return 31 - Integer.numberOfLeadingZeros(zones);
    }

    /** Where a zone begins on the trigger's travel; a little in, so that a resting trigger is outside zone 0 */
    private static int position(int zone) {
        return Math.max(8, Math.min(255, zone * 255 / ZONES));
    }

    /** A strength of 1..8 as a motor level */
    private static int level(int strength) {
        return Math.min(8, strength) * 65535 / 8;
    }
}
