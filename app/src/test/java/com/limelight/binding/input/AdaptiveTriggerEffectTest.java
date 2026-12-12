package com.limelight.binding.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AdaptiveTriggerEffectTest {
    /** Zones from `position` on, each with strength-1 in its three bits: how feedback and vibration are packed. */
    private static byte[] zoned(int position, int strength, int extra8) {
        int zones = 0;
        long strengths = 0;
        for (int zone = position; zone < 10; zone++) {
            zones |= 1 << zone;
            strengths |= (long) ((strength - 1) & 7) << (3 * zone);
        }
        byte[] p = new byte[10];
        p[0] = (byte) zones;
        p[1] = (byte) (zones >> 8);
        p[2] = (byte) strengths;
        p[3] = (byte) (strengths >> 8);
        p[4] = (byte) (strengths >> 16);
        p[5] = (byte) (strengths >> 24);
        p[8] = (byte) extra8;
        return p;
    }

    @Test
    public void vibrationPlaysFromItsZoneOn() {
        AdaptiveTriggerEffect e = AdaptiveTriggerEffect.parse(0x26, zoned(4, 8, 40));
        assertEquals(AdaptiveTriggerEffect.VIBRATION, e.kind);
        assertEquals(102, e.start);
        assertEquals(65535, e.strength);
        assertEquals(0, e.vibrationAt(50));
        assertEquals(65535, e.vibrationAt(102));
        assertEquals(65535, e.vibrationAt(255));
        assertFalse(e.ticksBetween(0, 255));

        assertEquals(65535 / 2, AdaptiveTriggerEffect.parse(0x26, zoned(0, 4, 40)).strength);
    }

    @Test
    public void feedbackTicksWhereTheResistanceBegins() {
        AdaptiveTriggerEffect e = AdaptiveTriggerEffect.parse(0x21, zoned(3, 6, 0));
        assertEquals(AdaptiveTriggerEffect.RESISTANCE, e.kind);
        assertEquals(76, e.tickAt);
        assertEquals(6 * 65535 / 8, e.strength);
        assertTrue(e.ticksBetween(60, 80));
        assertFalse(e.ticksBetween(80, 90));
        assertFalse(e.ticksBetween(90, 60));
        assertEquals(0, e.vibrationAt(200));
    }

    @Test
    public void weaponTicksWhereTheTriggerGivesWay() {
        byte[] p = new byte[10];
        int zones = (1 << 2) | (1 << 5);
        p[0] = (byte) zones;
        p[2] = 7; // strength 8
        AdaptiveTriggerEffect e = AdaptiveTriggerEffect.parse(0x25, p);
        assertEquals(AdaptiveTriggerEffect.RESISTANCE, e.kind);
        assertEquals(51, e.start);
        assertEquals(127, e.tickAt);
        assertEquals(65535, e.strength);
    }

    @Test
    public void machineBuzzesBetweenItsZones() {
        byte[] p = new byte[10];
        p[0] = (byte) ((1 << 1) | (1 << 8));
        p[1] = (byte) (((1 << 1) | (1 << 8)) >> 8);
        p[2] = (byte) (3 | (5 << 3));
        AdaptiveTriggerEffect e = AdaptiveTriggerEffect.parse(0x27, p);
        assertEquals(AdaptiveTriggerEffect.VIBRATION, e.kind);
        assertEquals(6 * 65535 / 8, e.strength);
        assertEquals(0, e.vibrationAt(10));
        assertEquals(e.strength, e.vibrationAt(100));
        assertEquals(0, e.vibrationAt(250));
    }

    @Test
    public void simpleModesTakePlainBytes() {
        AdaptiveTriggerEffect vibration = AdaptiveTriggerEffect.parse(0x06, new byte[] {30, (byte) 255, 20, 0, 0, 0, 0, 0, 0, 0});
        assertEquals(65535, vibration.vibrationAt(20));
        assertEquals(0, vibration.vibrationAt(19));
        AdaptiveTriggerEffect weapon = AdaptiveTriggerEffect.parse(0x02, new byte[] {40, (byte) 160, (byte) 128, 0, 0, 0, 0, 0, 0, 0});
        assertEquals(160, weapon.tickAt);
        assertEquals(128 * 257, weapon.strength);
    }

    @Test
    public void offAndUnknownModesAreSilent() {
        assertSame(AdaptiveTriggerEffect.OFF, AdaptiveTriggerEffect.parse(0x05, new byte[10]));
        assertSame(AdaptiveTriggerEffect.OFF, AdaptiveTriggerEffect.parse(0x00, new byte[10]));
        assertSame(AdaptiveTriggerEffect.OFF, AdaptiveTriggerEffect.parse(0x26, new byte[10]));
        assertSame(AdaptiveTriggerEffect.OFF, AdaptiveTriggerEffect.parse(0x99, zoned(0, 8, 0)));
        assertSame(AdaptiveTriggerEffect.OFF, AdaptiveTriggerEffect.parse(0x26, new byte[4]));
    }
}
