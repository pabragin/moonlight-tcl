package com.limelight.binding.input.driver;

import android.view.KeyEvent;

import com.limelight.nvstream.input.KeyboardPacket;

/**
 * Stateful parser and diff engine for standard USB HID Boot Keyboard reports.
 */
public final class UsbHidKeyboardParser {
    private static final int KEY_PREFIX = 0x80;

    private static final int[] MODIFIER_VKS = {
            0xA2, // bit 0: Left Ctrl
            0xA0, // bit 1: Left Shift
            0xA4, // bit 2: Left Alt
            0x5B, // bit 3: Left GUI (Win)
            0xA3, // bit 4: Right Ctrl
            0xA1, // bit 5: Right Shift
            0xA5, // bit 6: Right Alt (AltGr)
            0x5C  // bit 7: Right GUI (Win)
    };

    public interface Listener {
        void onKey(short wireKey, boolean down, byte modifiers, int hidUsage);
    }

    private int heldModifiers = 0;
    private final int[] heldKeys = new int[6];

    public static short toWireKey(int windowsVk) {
        return (short) ((KEY_PREFIX << 8) | (windowsVk & 0xFF));
    }

    public static byte hidModifierByteToMoonlight(int modByte) {
        byte mods = 0;
        if ((modByte & ((1 << 0) | (1 << 4))) != 0) {
            mods |= KeyboardPacket.MODIFIER_CTRL;
        }
        if ((modByte & ((1 << 1) | (1 << 5))) != 0) {
            mods |= KeyboardPacket.MODIFIER_SHIFT;
        }
        if ((modByte & ((1 << 2) | (1 << 6))) != 0) {
            mods |= KeyboardPacket.MODIFIER_ALT;
        }
        if ((modByte & ((1 << 3) | (1 << 7))) != 0) {
            mods |= KeyboardPacket.MODIFIER_META;
        }
        return mods;
    }

    public static int hidUsageToWindowsVk(int usage) {
        if (usage >= 0x04 && usage <= 0x1D) {
            return 0x41 + (usage - 0x04); // A..Z
        }
        if (usage >= 0x1E && usage <= 0x26) {
            return 0x31 + (usage - 0x1E); // 1..9
        }
        if (usage == 0x27) {
            return 0x30; // 0
        }
        if (usage >= 0x3A && usage <= 0x45) {
            return 0x70 + (usage - 0x3A); // F1..F12
        }
        if (usage >= 0x59 && usage <= 0x61) {
            return 0x61 + (usage - 0x59); // Numpad 1..9
        }
        if (usage >= 0x68 && usage <= 0x73) {
            return 0x7C + (usage - 0x68); // F13..F24
        }
        if (usage >= 0xE0 && usage <= 0xE7) {
            return MODIFIER_VKS[usage - 0xE0];
        }

        switch (usage) {
            case 0x28: return 0x0D; // Enter
            case 0x29: return 0x1B; // Escape
            case 0x2A: return 0x08; // Backspace
            case 0x2B: return 0x09; // Tab
            case 0x2C: return 0x20; // Space
            case 0x2D: return 0xBD; // Minus / OEM_MINUS
            case 0x2E: return 0xBB; // Equal / OEM_PLUS
            case 0x2F: return 0xDB; // Left Bracket / OEM_4
            case 0x30: return 0xDD; // Right Bracket / OEM_6
            case 0x31: return 0xDC; // Backslash / OEM_5
            case 0x32: return 0xDC; // Non-US # / ~ (ISO)
            case 0x33: return 0xBA; // Semicolon / OEM_1
            case 0x34: return 0xDE; // Apostrophe / OEM_7
            case 0x35: return 0xC0; // Grave / OEM_3
            case 0x36: return 0xBC; // Comma / OEM_COMMA
            case 0x37: return 0xBE; // Period / OEM_PERIOD
            case 0x38: return 0xBF; // Slash / OEM_2
            case 0x39: return 0x14; // Caps Lock
            case 0x46: return 0x2C; // Print Screen
            case 0x47: return 0x91; // Scroll Lock
            case 0x48: return 0x13; // Pause
            case 0x49: return 0x2D; // Insert
            case 0x4A: return 0x24; // Home
            case 0x4B: return 0x21; // Page Up
            case 0x4C: return 0x2E; // Delete
            case 0x4D: return 0x23; // End
            case 0x4E: return 0x22; // Page Down
            case 0x4F: return 0x27; // Right Arrow
            case 0x50: return 0x25; // Left Arrow
            case 0x51: return 0x28; // Down Arrow
            case 0x52: return 0x26; // Up Arrow
            case 0x53: return 0x90; // Num Lock
            case 0x54: return 0x6F; // Keypad /
            case 0x55: return 0x6A; // Keypad *
            case 0x56: return 0x6D; // Keypad -
            case 0x57: return 0x6B; // Keypad +
            case 0x58: return 0x0D; // Keypad Enter
            case 0x62: return 0x60; // Keypad 0
            case 0x63: return 0x6E; // Keypad .
            case 0x64: return 0xE2; // Non-US \ and | (ISO 102nd key)
            case 0x65: return 0x5D; // Application / Menu
            case 0x67: return 0xBB; // Keypad =
            case 0x85: return 0x6C; // Keypad ,
            case 0x87: return 0xC1; // International1 (ABNT2 /? / JIS Ro \_)
            case 0x88: return 0xF2; // International2 (JIS Katakana/Hiragana)
            case 0x89: return 0xDC; // International3 (JIS Yen)
            case 0x8A: return 0x1C; // International4 (JIS Henkan / Convert)
            case 0x8B: return 0x1D; // International5 (JIS Muhenkan / Nonconvert)
            case 0x90: return 0x15; // LANG1 (Hangul / Kana)
            case 0x91: return 0x19; // LANG2 (Hanja)
            default: return 0;
        }
    }

    public static int hidUsageToAndroidKeyCode(int usage) {
        switch (usage) {
            case 0xE0: return KeyEvent.KEYCODE_CTRL_LEFT;
            case 0xE1: return KeyEvent.KEYCODE_SHIFT_LEFT;
            case 0xE2: return KeyEvent.KEYCODE_ALT_LEFT;
            case 0xE3: return KeyEvent.KEYCODE_META_LEFT;
            case 0xE4: return KeyEvent.KEYCODE_CTRL_RIGHT;
            case 0xE5: return KeyEvent.KEYCODE_SHIFT_RIGHT;
            case 0xE6: return KeyEvent.KEYCODE_ALT_RIGHT;
            case 0xE7: return KeyEvent.KEYCODE_META_RIGHT;
            case 0x14: return KeyEvent.KEYCODE_Q;
            case 0x1D: return KeyEvent.KEYCODE_Z;
            case 0x06: return KeyEvent.KEYCODE_C;
            default: return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    public void processBootKeyboardReport(byte[] data, int offset, int length, boolean hasReservedByte, Listener listener) {
        int minLength = hasReservedByte ? 8 : 7;
        if (data == null || listener == null || offset < 0 || offset + minLength > length) {
            return;
        }

        int newMods = data[offset] & 0xFF;
        int keysOffset = offset + (hasReservedByte ? 2 : 1);

        int[] newKeys = new int[6];
        for (int i = 0; i < 6; i++) {
            int usage = data[keysOffset + i] & 0xFF;
            if (usage == 0x01) {
                // ErrorRollOver: preserve current held key state until phantom condition clears.
                return;
            }
            newKeys[i] = usage;
        }

        // 1. Non-modifier keys newly released
        for (int held : heldKeys) {
            if (isValidKeyUsage(held) && !containsUsage(newKeys, held)) {
                int vk = hidUsageToWindowsVk(held);
                if (vk != 0) {
                    listener.onKey(toWireKey(vk), false, hidModifierByteToMoonlight(heldModifiers), held);
                }
            }
        }

        // 2. Newly pressed modifiers
        int newlyPressedMods = newMods & ~heldModifiers;
        for (int bit = 0; bit < 8; bit++) {
            int mask = 1 << bit;
            if ((newlyPressedMods & mask) != 0) {
                heldModifiers |= mask;
                listener.onKey(toWireKey(MODIFIER_VKS[bit]), true, hidModifierByteToMoonlight(heldModifiers), 0xE0 + bit);
            }
        }

        // 3. Non-modifier keys newly pressed
        for (int usage : newKeys) {
            if (isValidKeyUsage(usage) && !containsUsage(heldKeys, usage)) {
                int vk = hidUsageToWindowsVk(usage);
                if (vk != 0) {
                    listener.onKey(toWireKey(vk), true, hidModifierByteToMoonlight(heldModifiers), usage);
                }
            }
        }

        // 4. Newly released modifiers
        int newlyReleasedMods = heldModifiers & ~newMods;
        for (int bit = 0; bit < 8; bit++) {
            int mask = 1 << bit;
            if ((newlyReleasedMods & mask) != 0) {
                heldModifiers &= ~mask;
                listener.onKey(toWireKey(MODIFIER_VKS[bit]), false, hidModifierByteToMoonlight(heldModifiers), 0xE0 + bit);
            }
        }

        for (int i = 0; i < 6; i++) {
            int usage = newKeys[i];
            heldKeys[i] = isValidKeyUsage(usage) ? usage : 0;
        }
    }

    public void releaseAll(Listener listener) {
        if (listener != null) {
            for (int usage : heldKeys) {
                if (isValidKeyUsage(usage)) {
                    int vk = hidUsageToWindowsVk(usage);
                    if (vk != 0) {
                        listener.onKey(toWireKey(vk), false, hidModifierByteToMoonlight(heldModifiers), usage);
                    }
                }
            }

            for (int bit = 0; bit < 8; bit++) {
                int mask = 1 << bit;
                if ((heldModifiers & mask) != 0) {
                    heldModifiers &= ~mask;
                    listener.onKey(toWireKey(MODIFIER_VKS[bit]), false, hidModifierByteToMoonlight(heldModifiers), 0xE0 + bit);
                }
            }
        }

        heldModifiers = 0;
        for (int i = 0; i < heldKeys.length; i++) {
            heldKeys[i] = 0;
        }
    }

    private static boolean isValidKeyUsage(int usage) {
        return usage > 0x03;
    }

    private static boolean containsUsage(int[] usages, int target) {
        for (int u : usages) {
            if (u == target) {
                return true;
            }
        }
        return false;
    }
}
