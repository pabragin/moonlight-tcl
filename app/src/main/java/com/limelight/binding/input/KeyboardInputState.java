package com.limelight.binding.input;

import android.view.KeyEvent;

import com.limelight.nvstream.input.KeyboardPacket;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tracks left/right modifier bits independently and records pressed keys so all held
 * keys can be cleanly released on focus loss, ungrab, or menu transitions.
 * Thread-confined to the Android UI thread.
 */
public final class KeyboardInputState {
    /** Unassigned Windows VK used to cancel lone-modifier tap side effects (Alt menu / Ctrl+Shift layout switch). */
    public static final short NEUTRAL_VK = (short) (0x8000 | 0xE8);

    public interface KeySender {
        void send(short key, byte direction, byte modifiers, byte flags);
    }

    private int modifierFlags;
    private final Map<Short, Byte> pressedKeys = new LinkedHashMap<>();

    public static int getModifierMask(int androidKeyCode) {
        switch (androidKeyCode) {
            case KeyEvent.KEYCODE_CTRL_LEFT:
                return KeyboardPacket.MODIFIER_CTRL;
            case KeyEvent.KEYCODE_CTRL_RIGHT:
                return KeyboardPacket.MODIFIER_CTRL << 8;
            case KeyEvent.KEYCODE_SHIFT_LEFT:
                return KeyboardPacket.MODIFIER_SHIFT;
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                return KeyboardPacket.MODIFIER_SHIFT << 8;
            case KeyEvent.KEYCODE_ALT_LEFT:
                return KeyboardPacket.MODIFIER_ALT;
            case KeyEvent.KEYCODE_ALT_RIGHT:
                return KeyboardPacket.MODIFIER_ALT << 8;
            case KeyEvent.KEYCODE_META_LEFT:
                return KeyboardPacket.MODIFIER_META;
            case KeyEvent.KEYCODE_META_RIGHT:
                return KeyboardPacket.MODIFIER_META << 8;
            default:
                return 0;
        }
    }

    public int updateModifier(int androidKeyCode, boolean down) {
        int mask = getModifierMask(androidKeyCode);
        if (down) {
            modifierFlags |= mask;
        } else {
            modifierFlags &= ~mask;
        }
        return mask;
    }

    public byte getCombinedModifiers() {
        return (byte) ((modifierFlags | (modifierFlags >> 8)) & 0xFF);
    }

    public boolean hasAnyModifier() {
        return modifierFlags != 0;
    }

    public boolean isKeyPressed(short key) {
        return pressedKeys.containsKey(key);
    }

    public void recordKeyDown(short key, byte flags) {
        pressedKeys.put(key, flags);
    }

    public void recordKeyUp(short key) {
        pressedKeys.remove(key);
    }

    public void releaseAll(KeySender sender) {
        if (sender != null) {
            for (Map.Entry<Short, Byte> entry : pressedKeys.entrySet()) {
                sender.send(entry.getKey(), KeyboardPacket.KEY_UP, (byte) 0, entry.getValue());
            }
        }
        pressedKeys.clear();
        modifierFlags = 0;
    }

    public void breakLoneModifierTap(KeySender sender) {
        if (sender == null) {
            return;
        }
        byte modifiers = getCombinedModifiers();
        sender.send(NEUTRAL_VK, KeyboardPacket.KEY_DOWN, modifiers, (byte) 0);
        sender.send(NEUTRAL_VK, KeyboardPacket.KEY_UP, modifiers, (byte) 0);
    }
}
