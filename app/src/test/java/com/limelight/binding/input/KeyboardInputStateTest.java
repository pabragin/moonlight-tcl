package com.limelight.binding.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import com.limelight.nvstream.input.KeyboardPacket;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class KeyboardInputStateTest {

    private static final class SentEvent {
        final short key;
        final byte direction;
        final byte modifiers;
        final byte flags;

        SentEvent(short key, byte direction, byte modifiers, byte flags) {
            this.key = key;
            this.direction = direction;
            this.modifiers = modifiers;
            this.flags = flags;
        }
    }

    @Test
    public void tracksLeftAndRightModifiersIndependently() {
        KeyboardInputState state = new KeyboardInputState();

        state.updateModifier(KeyEvent.KEYCODE_SHIFT_LEFT, true);
        state.updateModifier(KeyEvent.KEYCODE_SHIFT_RIGHT, true);
        assertEquals(KeyboardPacket.MODIFIER_SHIFT, state.getCombinedModifiers());
        assertTrue(state.hasAnyModifier());

        // Releasing Left Shift keeps Shift active because Right Shift is still held.
        state.updateModifier(KeyEvent.KEYCODE_SHIFT_LEFT, false);
        assertEquals(KeyboardPacket.MODIFIER_SHIFT, state.getCombinedModifiers());
        assertTrue(state.hasAnyModifier());

        state.updateModifier(KeyEvent.KEYCODE_SHIFT_RIGHT, false);
        assertEquals(0, state.getCombinedModifiers());
        assertFalse(state.hasAnyModifier());
    }

    @Test
    public void releaseAllSendsKeyUpForRemainingPressedKeysAndClearsModifiers() {
        KeyboardInputState state = new KeyboardInputState();
        List<SentEvent> sent = new ArrayList<>();

        state.updateModifier(KeyEvent.KEYCODE_CTRL_LEFT, true);
        state.recordKeyDown((short) 0x8041, (byte) 0);
        state.recordKeyDown((short) 0x8042, (byte) 1);
        assertTrue(state.isKeyPressed((short) 0x8041));
        assertTrue(state.isKeyPressed((short) 0x8042));
        state.recordKeyUp((short) 0x8041);
        assertFalse(state.isKeyPressed((short) 0x8041));

        state.releaseAll((key, direction, modifiers, flags) ->
                sent.add(new SentEvent(key, direction, modifiers, flags)));

        assertEquals(1, sent.size());
        assertEquals((short) 0x8042, sent.get(0).key);
        assertEquals(KeyboardPacket.KEY_UP, sent.get(0).direction);
        assertEquals(0, sent.get(0).modifiers);
        assertEquals(1, sent.get(0).flags);
        assertFalse(state.isKeyPressed((short) 0x8042));
        assertFalse(state.hasAnyModifier());
        assertEquals(0, state.getCombinedModifiers());
    }

    @Test
    public void breakLoneModifierTapEmitsNeutralKeyDownAndUpWithModifiers() {
        KeyboardInputState state = new KeyboardInputState();
        List<SentEvent> sent = new ArrayList<>();

        state.updateModifier(KeyEvent.KEYCODE_CTRL_LEFT, true);
        state.updateModifier(KeyEvent.KEYCODE_ALT_RIGHT, true);
        state.updateModifier(KeyEvent.KEYCODE_SHIFT_LEFT, true);

        state.breakLoneModifierTap((key, direction, modifiers, flags) ->
                sent.add(new SentEvent(key, direction, modifiers, flags)));

        byte expectedModifiers = (byte) (KeyboardPacket.MODIFIER_CTRL |
                KeyboardPacket.MODIFIER_ALT |
                KeyboardPacket.MODIFIER_SHIFT);
        assertEquals(2, sent.size());
        assertEquals(KeyboardInputState.NEUTRAL_VK, sent.get(0).key);
        assertEquals(KeyboardPacket.KEY_DOWN, sent.get(0).direction);
        assertEquals(expectedModifiers, sent.get(0).modifiers);
        assertEquals(KeyboardInputState.NEUTRAL_VK, sent.get(1).key);
        assertEquals(KeyboardPacket.KEY_UP, sent.get(1).direction);
        assertEquals(expectedModifiers, sent.get(1).modifiers);
    }
}
