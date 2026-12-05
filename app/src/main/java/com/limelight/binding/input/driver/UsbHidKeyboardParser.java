package com.limelight.binding.input.driver;

import android.view.KeyEvent;

import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.nvstream.input.MouseButtonPacket;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Stateful parser and diff engine for standard USB HID Boot Keyboard, Mouse, and Consumer
 * Control reports across one or more logical device slots.
 */
public final class UsbHidKeyboardParser {
    private static final int KEY_PREFIX = 0x80;
    public static final int MAX_SLOT = 6;
    private static final int SLOT_BOOT = 0;

    public static final int CONSUMER_SCAN_NEXT = 0x00B5;
    public static final int CONSUMER_SCAN_PREV = 0x00B6;
    public static final int CONSUMER_STOP = 0x00B7;
    public static final int CONSUMER_PLAY_PAUSE = 0x00CD;
    public static final int CONSUMER_MUTE = 0x00E2;
    public static final int CONSUMER_VOLUME_UP = 0x00E9;
    public static final int CONSUMER_VOLUME_DOWN = 0x00EA;
    public static final int CONSUMER_MEDIA_SELECT = 0x0183;
    public static final int CONSUMER_MAIL = 0x018A;
    public static final int CONSUMER_CALCULATOR = 0x0192;
    public static final int CONSUMER_BROWSER_SEARCH = 0x0221;
    public static final int CONSUMER_BROWSER_HOME = 0x0223;
    public static final int CONSUMER_BROWSER_BACK = 0x0224;
    public static final int CONSUMER_BROWSER_FORWARD = 0x0225;
    public static final int CONSUMER_BROWSER_REFRESH = 0x0227;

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

    private static final byte[] MOUSE_BUTTON_MAP = {
            MouseButtonPacket.BUTTON_LEFT,
            MouseButtonPacket.BUTTON_RIGHT,
            MouseButtonPacket.BUTTON_MIDDLE,
            MouseButtonPacket.BUTTON_X1,
            MouseButtonPacket.BUTTON_X2
    };

    public interface Listener {
        void onKey(short wireKey, boolean down, byte modifiers, int hidUsage);
        void onMouseMove(int dx, int dy);
        void onMouseButton(byte button, boolean down);
        void onMouseScroll(int vTicks, int hTicks);
        void onHighResScroll(short vUnits, short hUnits);
        void onTvVolumeKey(int consumerUsage);
    }

    private static final class SlotState {
        int modifiers = 0;
        final int[] keyUsages = new int[6];
        final int[] consumerUsages = new int[2];
        int mouseButtons = 0;
        boolean touchpadButton = false;
        boolean tapDragButton = false;

        void clear() {
            modifiers = 0;
            for (int i = 0; i < keyUsages.length; i++) {
                keyUsages[i] = 0;
            }
            consumerUsages[0] = 0;
            consumerUsages[1] = 0;
            mouseButtons = 0;
            touchpadButton = false;
            tapDragButton = false;
        }
    }

    private final SlotState[] slots = new SlotState[MAX_SLOT + 1];
    private int emittedModifiers = 0;
    private int emittedMouseButtons = 0;

    public UsbHidKeyboardParser() {
        for (int i = 0; i < slots.length; i++) {
            slots[i] = new SlotState();
        }
    }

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
        processKeyboardReportForSlot(SLOT_BOOT, data, offset, length, hasReservedByte, listener);
    }

    public void processKeyboardReportForSlot(int slot,
                                             byte[] data,
                                             int offset,
                                             int length,
                                             boolean hasReservedByte,
                                             Listener listener) {
        int minLength = hasReservedByte ? 8 : 7;
        if (slot < 0 || slot > MAX_SLOT || data == null || listener == null ||
                offset < 0 || offset + minLength > length) {
            return;
        }

        SlotState slotState = slots[slot];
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

        // 1. Non-modifier keys newly released in this slot (and not held by another slot)
        for (int held : slotState.keyUsages) {
            if (isValidKeyUsage(held) && !containsUsage(newKeys, held) && !isKeyHeldInOtherSlot(slot, held)) {
                int vk = hidUsageToWindowsVk(held);
                if (vk != 0) {
                    listener.onKey(toWireKey(vk), false, hidModifierByteToMoonlight(emittedModifiers), held);
                }
            }
        }

        // 2. Newly pressed modifiers (OR'd across all active slots)
        int newAggMods = computeAggregateModifiers(slot, newMods);
        int newlyPressedMods = newAggMods & ~emittedModifiers;
        for (int bit = 0; bit < 8; bit++) {
            int mask = 1 << bit;
            if ((newlyPressedMods & mask) != 0) {
                emittedModifiers |= mask;
                listener.onKey(toWireKey(MODIFIER_VKS[bit]), true, hidModifierByteToMoonlight(emittedModifiers), 0xE0 + bit);
            }
        }

        // 3. Non-modifier keys newly pressed (ignoring keys already held by another slot)
        for (int usage : newKeys) {
            if (isValidKeyUsage(usage) && !containsUsage(slotState.keyUsages, usage) && !isKeyHeldInOtherSlot(slot, usage)) {
                int vk = hidUsageToWindowsVk(usage);
                if (vk != 0) {
                    listener.onKey(toWireKey(vk), true, hidModifierByteToMoonlight(emittedModifiers), usage);
                }
            }
        }

        // 4. Newly released modifiers (only when released by all slots)
        int newlyReleasedMods = emittedModifiers & ~newAggMods;
        for (int bit = 0; bit < 8; bit++) {
            int mask = 1 << bit;
            if ((newlyReleasedMods & mask) != 0) {
                emittedModifiers &= ~mask;
                listener.onKey(toWireKey(MODIFIER_VKS[bit]), false, hidModifierByteToMoonlight(emittedModifiers), 0xE0 + bit);
            }
        }

        slotState.modifiers = newMods;
        for (int i = 0; i < 6; i++) {
            int usage = newKeys[i];
            slotState.keyUsages[i] = isValidKeyUsage(usage) ? usage : 0;
        }
    }

    public void updateTouchpadButton(int slot, boolean down, Listener listener) {
        if (slot < 0 || slot > MAX_SLOT) {
            return;
        }
        slots[slot].touchpadButton = down;
        if (listener != null) {
            syncMouseButtons(listener);
        }
    }

    public void updateTapDragButton(int slot, boolean down, Listener listener) {
        if (slot < 0 || slot > MAX_SLOT) {
            return;
        }
        slots[slot].tapDragButton = down;
        if (listener != null) {
            syncMouseButtons(listener);
        }
    }

    public boolean hasHeldMouseButtons() {
        return emittedMouseButtons != 0;
    }

    private void syncMouseButtons(Listener listener) {
        int effective = 0;
        for (SlotState s : slots) {
            effective |= s.mouseButtons | (s.touchpadButton ? 1 : 0) | (s.tapDragButton ? 1 : 0);
        }
        int changed = effective ^ emittedMouseButtons;
        for (int bit = 0; bit < MOUSE_BUTTON_MAP.length; bit++) {
            int mask = 1 << bit;
            if ((changed & mask) != 0) {
                listener.onMouseButton(MOUSE_BUTTON_MAP[bit], (effective & mask) != 0);
            }
        }
        emittedMouseButtons = effective;
    }

    public void processMouseReport(int slot,
                                   int buttonsMask,
                                   int dx,
                                   int dy,
                                   int vWheel,
                                   int hWheel,
                                   boolean suppressMotionAndScroll,
                                   Listener listener) {
        if (slot < 0 || slot > MAX_SLOT || listener == null) {
            return;
        }
        slots[slot].mouseButtons = buttonsMask & 0x1F;
        syncMouseButtons(listener);

        if (suppressMotionAndScroll) {
            return;
        }

        if (dx != 0 || dy != 0) {
            listener.onMouseMove(dx, dy);
        }

        if (vWheel != 0 || hWheel != 0) {
            listener.onMouseScroll(vWheel, hWheel);
        }
    }

    public void processConsumerReport(int slot, int usage0, int usage1, Listener listener) {
        if (slot < 0 || slot > MAX_SLOT || listener == null) {
            return;
        }
        SlotState slotState = slots[slot];
        int[] newUsages = {usage0, usage1};

        for (int held : slotState.consumerUsages) {
            if (held != 0 && !containsUsage(newUsages, held) && !isConsumerHeldInOtherSlot(slot, held)) {
                int mediaVk = consumerUsageToWindowsVk(held);
                if (mediaVk != 0) {
                    listener.onKey(toWireKey(mediaVk), false, hidModifierByteToMoonlight(emittedModifiers), 0);
                }
            }
        }

        for (int usage : newUsages) {
            if (usage != 0 && !containsUsage(slotState.consumerUsages, usage)) {
                if (isTvVolumeConsumerUsage(usage)) {
                    listener.onTvVolumeKey(usage);
                } else if (!isConsumerHeldInOtherSlot(slot, usage)) {
                    int mediaVk = consumerUsageToWindowsVk(usage);
                    if (mediaVk != 0) {
                        listener.onKey(toWireKey(mediaVk), true, hidModifierByteToMoonlight(emittedModifiers), 0);
                    }
                }
            }
        }

        slotState.consumerUsages[0] = newUsages[0];
        slotState.consumerUsages[1] = newUsages[1];
    }

    public void releaseAll(Listener listener) {
        if (listener != null) {
            Set<Integer> uniqueKeys = new LinkedHashSet<>();
            Set<Integer> uniqueConsumers = new LinkedHashSet<>();
            for (SlotState s : slots) {
                for (int usage : s.keyUsages) {
                    if (isValidKeyUsage(usage)) {
                        uniqueKeys.add(usage);
                    }
                }
                for (int usage : s.consumerUsages) {
                    if (usage != 0) {
                        uniqueConsumers.add(usage);
                    }
                }
            }

            for (int usage : uniqueKeys) {
                int vk = hidUsageToWindowsVk(usage);
                if (vk != 0) {
                    listener.onKey(toWireKey(vk), false, hidModifierByteToMoonlight(emittedModifiers), usage);
                }
            }

            for (int usage : uniqueConsumers) {
                int mediaVk = consumerUsageToWindowsVk(usage);
                if (mediaVk != 0) {
                    listener.onKey(toWireKey(mediaVk), false, hidModifierByteToMoonlight(emittedModifiers), 0);
                }
            }

            for (int bit = 0; bit < 8; bit++) {
                int mask = 1 << bit;
                if ((emittedModifiers & mask) != 0) {
                    emittedModifiers &= ~mask;
                    listener.onKey(toWireKey(MODIFIER_VKS[bit]), false, hidModifierByteToMoonlight(emittedModifiers), 0xE0 + bit);
                }
            }

            for (int bit = 0; bit < MOUSE_BUTTON_MAP.length; bit++) {
                int mask = 1 << bit;
                if ((emittedMouseButtons & mask) != 0) {
                    listener.onMouseButton(MOUSE_BUTTON_MAP[bit], false);
                }
            }
        }

        emittedModifiers = 0;
        emittedMouseButtons = 0;
        for (SlotState s : slots) {
            s.clear();
        }
    }

    private int computeAggregateModifiers(int targetSlot, int newSlotMods) {
        int agg = newSlotMods;
        for (int i = 0; i < slots.length; i++) {
            if (i != targetSlot) {
                agg |= slots[i].modifiers;
            }
        }
        return agg;
    }

    private boolean isKeyHeldInOtherSlot(int targetSlot, int usage) {
        for (int i = 0; i < slots.length; i++) {
            if (i != targetSlot && containsUsage(slots[i].keyUsages, usage)) {
                return true;
            }
        }
        return false;
    }

    private boolean isConsumerHeldInOtherSlot(int targetSlot, int usage) {
        for (int i = 0; i < slots.length; i++) {
            if (i != targetSlot && containsUsage(slots[i].consumerUsages, usage)) {
                return true;
            }
        }
        return false;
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

    private static boolean isTvVolumeConsumerUsage(int usage) {
        return usage == CONSUMER_VOLUME_UP || usage == CONSUMER_VOLUME_DOWN || usage == CONSUMER_MUTE;
    }

    private static int consumerUsageToWindowsVk(int usage) {
        switch (usage) {
            case CONSUMER_BROWSER_BACK: return 0xA6;
            case CONSUMER_BROWSER_FORWARD: return 0xA7;
            case CONSUMER_BROWSER_REFRESH: return 0xA8;
            case CONSUMER_BROWSER_SEARCH: return 0xAA;
            case CONSUMER_BROWSER_HOME: return 0xAC;
            case CONSUMER_SCAN_NEXT: return 0xB0;
            case CONSUMER_SCAN_PREV: return 0xB1;
            case CONSUMER_STOP: return 0xB2;
            case CONSUMER_PLAY_PAUSE: return 0xB3;
            case CONSUMER_MAIL: return 0xB4;
            case CONSUMER_MEDIA_SELECT: return 0xB5;
            case CONSUMER_CALCULATOR: return 0xB7;
            default: return 0;
        }
    }
}
