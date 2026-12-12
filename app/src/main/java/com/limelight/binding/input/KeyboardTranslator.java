package com.limelight.binding.input;

import android.hardware.input.InputManager;
import android.os.Build;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.KeyEvent;

import com.limelight.LimeLog;
import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.utils.KeyMapper;

import java.util.Arrays;

/**
 * Class to translate a Android key code into the codes GFE is expecting
 * @author Diego Waxemberg
 * @author Cameron Gutman
 */
public class KeyboardTranslator implements InputManager.InputDeviceListener {
    
    /**
     * GFE's prefix for every key code
     */
    private static final short KEY_PREFIX = (short) 0x80;
    
    public static final int VK_0 = 48;
    public static final int VK_9 = 57;
    public static final int VK_A = 65;
    public static final int VK_Z = 90;
    public static final int VK_NUMPAD0 = 96;
    public static final int VK_BACK_SLASH = 92;
    public static final int VK_CAPS_LOCK = 20;
    public static final int VK_CLEAR = 12;
    public static final int VK_COMMA = 44;
    public static final int VK_BACK_SPACE = 8;
    public static final int VK_EQUALS = 61;
    public static final int VK_ESCAPE = 27;
    public static final int VK_F1 = 112;
    public static final int VK_F12 = 123;
    public static final int VK_F13 = 124;

    public static final int VK_END = 35;
    public static final int VK_HOME = 36;
    public static final int VK_NUM_LOCK = 144;
    public static final int VK_PAGE_UP = 33;
    public static final int VK_PAGE_DOWN = 34;
    public static final int VK_PLUS = 521;
    public static final int VK_CLOSE_BRACKET = 93;
    public static final int VK_SCROLL_LOCK = 145;
    public static final int VK_SEMICOLON = 59;
    public static final int VK_SLASH = 47;
    public static final int VK_SPACE = 32;
    public static final int VK_SNAPSHOT = 0x2C; // Windows VK for PrintScreen (upstream PR #1618)
    public static final int VK_TAB = 9;
    public static final int VK_LEFT = 37;
    public static final int VK_RIGHT = 39;
    public static final int VK_UP = 38;
    public static final int VK_DOWN = 40;
    public static final int VK_BACK_QUOTE = 192;
    public static final int VK_QUOTE = 222;
    public static final int VK_PAUSE = 19;

    public static final int VK_B = 66;

    public static final int VK_C = 67;
    public static final int VK_D = 68;
    public static final int VK_G = 71;
    public static final int VK_V = 86;
    public static final int VK_Q = 81;

    public static final int VK_S = 83;

    public static final int VK_U = 85;

    public static final int VK_X = 88;
    public static final int VK_R = 82;

    public static final int VK_I = 73;

    public static final int VK_F11 = 122;
    public static final int VK_LWIN = 91;
    public static final int VK_LSHIFT = 160;
    public static final int VK_LCONTROL = 162;

    //Left ALT key
    public static final int VK_LMENU = 164;
    //ENTER key
    public static final int VK_RETURN = 13;

    public static final int VK_F4 = 115;

    public static byte getModifier(short key) {
        switch (key) {
            case VK_LSHIFT:
                return KeyboardPacket.MODIFIER_SHIFT;
            case VK_LCONTROL:
                return KeyboardPacket.MODIFIER_CTRL;
            case VK_LWIN:
                return KeyboardPacket.MODIFIER_META;
            case VK_LMENU:
                return KeyboardPacket.MODIFIER_ALT;
            default:
                return 0;
        }
    }

    private final PreferenceConfiguration prefConfig;
    private final InputDeviceLookup deviceLookup;

    interface InputDeviceLookup {
        int[] getDeviceIds();
        InputDevice getDevice(int deviceId);
    }

    private static final InputDeviceLookup SYSTEM_DEVICE_LOOKUP = new InputDeviceLookup() {
        @Override
        public int[] getDeviceIds() {
            return InputDevice.getDeviceIds();
        }

        @Override
        public InputDevice getDevice(int deviceId) {
            return InputDevice.getDevice(deviceId);
        }
    };

    private static class KeyboardMapping {
        private final InputDevice device;
        private final int[] deviceKeyCodeToQwertyKeyCode;

        public KeyboardMapping(InputDevice device) {
            int maxKeyCode = KeyEvent.getMaxKeyCode();

            this.device = device;
            this.deviceKeyCodeToQwertyKeyCode = new int[maxKeyCode + 1];

            // Any unmatched keycodes are treated as unknown
            Arrays.fill(deviceKeyCodeToQwertyKeyCode, KeyEvent.KEYCODE_UNKNOWN);

            for (int i = 0; i <= maxKeyCode; i++) {
                int deviceKeyCode = device.getKeyCodeForKeyLocation(i);
                // Some keyboards report codes above getMaxKeyCode() for extra keys: leave those unmapped
                if (deviceKeyCode > KeyEvent.KEYCODE_UNKNOWN && deviceKeyCode <= maxKeyCode) {
                    deviceKeyCodeToQwertyKeyCode[deviceKeyCode] = i;
                }
            }
        }

        public int getDeviceKeyCodeForQwertyKeyCode(int qwertyKeyCode) {
            return device.getKeyCodeForKeyLocation(qwertyKeyCode);
        }

        public int getQwertyKeyCodeForDeviceKeyCode(int deviceKeyCode) {
            if (deviceKeyCode < 0 || deviceKeyCode >= deviceKeyCodeToQwertyKeyCode.length) {
                return KeyEvent.KEYCODE_UNKNOWN;
            }

            return deviceKeyCodeToQwertyKeyCode[deviceKeyCode];
        }
    }

    private final SparseArray<KeyboardMapping> keyboardMappings = new SparseArray<>();

    public KeyboardTranslator(PreferenceConfiguration prefConfig) {
        this(prefConfig, SYSTEM_DEVICE_LOOKUP);
    }

    KeyboardTranslator(PreferenceConfiguration prefConfig, InputDeviceLookup deviceLookup) {
        this.prefConfig = prefConfig;
        this.deviceLookup = deviceLookup;
        for (int deviceId : deviceLookup.getDeviceIds()) {
            InputDevice device = deviceLookup.getDevice(deviceId);
            if (device != null && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                keyboardMappings.set(deviceId, new KeyboardMapping(device));
            }
        }
    }

    private boolean isNonAlphabeticDevice(int deviceId) {
        if (deviceId < 0) {
            return false;
        }
        InputDevice device = deviceLookup.getDevice(deviceId);
        return device != null && device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    public boolean hasNormalizedMapping(int keycode, int deviceId) {
        if (!prefConfig.forceQwerty) {
            return false;
        }
        if (deviceId >= 0) {
            KeyboardMapping mapping = keyboardMappings.get(deviceId);
            if (mapping != null) {
                // Try to map this device-specific keycode onto a QWERTY layout.
                // GFE assumes incoming keycodes are from a QWERTY keyboard.
                int qwertyKeyCode = mapping.getQwertyKeyCodeForDeviceKeyCode(keycode);
                if (qwertyKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    return true;
                }
            }
        }

        return false;
    }

    public boolean hasNormalizedMapping(int keycode, int scancode, int deviceId) {
        boolean nonAlphabetic = isNonAlphabeticDevice(deviceId);
        if (keycode == KeyEvent.KEYCODE_BACK && nonAlphabetic) {
            return false;
        }
        if (prefConfig.forceQwerty) {
            return (!nonAlphabetic && scancode > 0 && KeyMapper.getWindowsKeyCode(scancode) >= 0) ||
                    hasNormalizedMapping(keycode, deviceId);
        }

        return keycode == KeyEvent.KEYCODE_UNKNOWN &&
                scancode > 0 &&
                KeyMapper.getWindowsKeyCode(scancode) >= 0;
    }

    /**
     * Translates the given keycode and returns the GFE keycode
     * @param keycode the code to be translated
     * @param deviceId InputDevice.getId() or -1 if unknown
     * @return a GFE keycode for the given keycode
     */
    public short translate(int keycode, int scancode, int deviceId) {
        int translated;
        boolean nonAlphabetic = isNonAlphabeticDevice(deviceId);
        boolean preserveRemoteBack = (keycode == KeyEvent.KEYCODE_BACK) && nonAlphabetic;

        // When forcing QWERTY for a physical keyboard, prefer its Linux evdev scancode so
        // non-US layouts (e.g. QWERTZ/AZERTY, ISO 102nd key, AltGr, and Esc) map directly
        // to the matching physical US key position regardless of Android's keymap.
        // Remotes, IR receivers and other non-alphabetic devices keep Android's own key codes.
        if (prefConfig.forceQwerty && scancode > 0 && !nonAlphabetic) {
            int scancodeTranslated = KeyMapper.getWindowsKeyCode(scancode);
            if (scancodeTranslated >= 0) {
                return (short) ((KEY_PREFIX << 8) | scancodeTranslated);
            }
        }

        // Physical Escape should never fall through as Android Back even when forceQwerty is off
        if (!preserveRemoteBack && keycode == KeyEvent.KEYCODE_BACK && scancode == KeyMapper.KEY_ESC) {
            keycode = KeyEvent.KEYCODE_ESCAPE;
        }

        // If a device ID was provided, look up the keyboard mapping
        // Force qwerty will break user's keyboard layout settings
        if (prefConfig.forceQwerty && deviceId >= 0) {
            KeyboardMapping mapping = keyboardMappings.get(deviceId);
            if (mapping != null) {
                // Try to map this device-specific keycode onto a QWERTY layout.
                // GFE assumes incoming keycodes are from a QWERTY keyboard.
                int qwertyKeyCode = mapping.getQwertyKeyCodeForDeviceKeyCode(keycode);
                if (qwertyKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    keycode = qwertyKeyCode;
                }
            }
        }
        
        // This is a poor man's mapping between Android key codes
        // and Windows VK_* codes. For all defined VK_ codes, see:
        // https://msdn.microsoft.com/en-us/library/windows/desktop/dd375731(v=vs.85).aspx
        if (keycode >= KeyEvent.KEYCODE_0 &&
            keycode <= KeyEvent.KEYCODE_9) {
            translated = (keycode - KeyEvent.KEYCODE_0) + VK_0;
        }
        else if (keycode >= KeyEvent.KEYCODE_A &&
                 keycode <= KeyEvent.KEYCODE_Z) {
            translated = (keycode - KeyEvent.KEYCODE_A) + VK_A;
        }
        else if (keycode >= KeyEvent.KEYCODE_NUMPAD_0 &&
                 keycode <= KeyEvent.KEYCODE_NUMPAD_9) {
            translated = (keycode - KeyEvent.KEYCODE_NUMPAD_0) + VK_NUMPAD0;
        }
        else if (keycode >= KeyEvent.KEYCODE_F1 &&
                 keycode <= KeyEvent.KEYCODE_F12) {
            translated = (keycode - KeyEvent.KEYCODE_F1) + VK_F1;
        }
        else if (keycode >= KeyEvent.KEYCODE_F13 &&
                 keycode <= KeyEvent.KEYCODE_F24) {
            translated = (keycode - KeyEvent.KEYCODE_F13) + VK_F13;
        }
        else {
            switch (keycode) {
            case KeyEvent.KEYCODE_ALT_LEFT:
                translated = 0xA4;
                break;

            case KeyEvent.KEYCODE_ALT_RIGHT:
                translated = 0xA5;
                break;
                
            case KeyEvent.KEYCODE_BACKSLASH:
                translated = 0xdc;
                break;
                
            case KeyEvent.KEYCODE_CAPS_LOCK:
                translated = VK_CAPS_LOCK;
                break;
                
            case KeyEvent.KEYCODE_CLEAR:
                translated = VK_CLEAR;
                break;
                
            case KeyEvent.KEYCODE_COMMA:
                translated = 0xbc;
                break;
                
            case KeyEvent.KEYCODE_CTRL_LEFT:
                translated = 0xA2;
                break;

            case KeyEvent.KEYCODE_CTRL_RIGHT:
                translated = 0xA3;
                break;
                
            case KeyEvent.KEYCODE_DEL:
                translated = VK_BACK_SPACE;
                break;
                
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                translated = 0x0d;
                break;

            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_EQUALS:
            case KeyEvent.KEYCODE_NUMPAD_EQUALS:
                translated = 0xbb;
                break;
                
            case KeyEvent.KEYCODE_ESCAPE:
                translated = VK_ESCAPE;
                break;
                
            case KeyEvent.KEYCODE_FORWARD_DEL:
                translated = 0x2e;
                break;
                
            case KeyEvent.KEYCODE_INSERT:
                translated = 0x2d;
                break;
                
            case KeyEvent.KEYCODE_LEFT_BRACKET:
                translated = 0xdb;
                break;

            case KeyEvent.KEYCODE_META_LEFT:
                translated = 0x5b;
                break;

            case KeyEvent.KEYCODE_META_RIGHT:
                translated = 0x5c;
                break;

            case KeyEvent.KEYCODE_MENU:
                translated = 0x5d;
                break;

            case KeyEvent.KEYCODE_MINUS:
                translated = 0xbd;
                break;
                
            case KeyEvent.KEYCODE_MOVE_END:
                translated = VK_END;
                break;
                
            case KeyEvent.KEYCODE_MOVE_HOME:
                translated = VK_HOME;
                break;
                
            case KeyEvent.KEYCODE_NUM_LOCK:
                translated = VK_NUM_LOCK;
                break;
                
            case KeyEvent.KEYCODE_PAGE_DOWN:
                translated = VK_PAGE_DOWN;
                break;
                
            case KeyEvent.KEYCODE_PAGE_UP:
                translated = VK_PAGE_UP;
                break;
                
            case KeyEvent.KEYCODE_PERIOD:
                translated = 0xbe;
                break;
                
            case KeyEvent.KEYCODE_RIGHT_BRACKET:
                translated = 0xdd;
                break;
                
            case KeyEvent.KEYCODE_SCROLL_LOCK:
                translated = VK_SCROLL_LOCK;
                break;
                
            case KeyEvent.KEYCODE_SEMICOLON:
                translated = 0xba;
                break;
                
            case KeyEvent.KEYCODE_SHIFT_LEFT:
                translated = 0xA0;
                break;

            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                translated = 0xA1;
                break;
                
            case KeyEvent.KEYCODE_SLASH:
                translated = 0xbf;
                break;
                
            case KeyEvent.KEYCODE_SPACE:
                translated = VK_SPACE;
                break;
                
            case KeyEvent.KEYCODE_SYSRQ:
                // Android defines this as SysRq/PrntScrn
                translated = VK_SNAPSHOT;
                break;
                
            case KeyEvent.KEYCODE_TAB:
                translated = VK_TAB;
                break;
                
            case KeyEvent.KEYCODE_DPAD_LEFT:
                translated = VK_LEFT;
                break;
                
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                translated = VK_RIGHT;
                break;
                
            case KeyEvent.KEYCODE_DPAD_UP:
                translated = VK_UP;
                break;
                
            case KeyEvent.KEYCODE_DPAD_DOWN:
                translated = VK_DOWN;
                break;
                
            case KeyEvent.KEYCODE_GRAVE:
                translated = VK_BACK_QUOTE;
                break;
                
            case KeyEvent.KEYCODE_APOSTROPHE:
                translated = 0xde;
                break;
                
            case KeyEvent.KEYCODE_BREAK:
                translated = VK_PAUSE;
                break;

            case KeyEvent.KEYCODE_NUMPAD_DIVIDE:
                translated = 0x6F;
                break;

            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY:
                translated = 0x6A;
                break;

            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                translated = 0x6D;
                break;

            case KeyEvent.KEYCODE_NUMPAD_ADD:
                translated = 0x6B;
                break;

            case KeyEvent.KEYCODE_NUMPAD_DOT:
                translated = 0x6E;
                break;

            case KeyEvent.KEYCODE_NUMPAD_COMMA:
                translated = 0x6C;
                break;

            case KeyEvent.KEYCODE_PRINT:
                translated = 0x2A;
                break;

            case KeyEvent.KEYCODE_SCREENSHOT:
                translated = 0x2C;
                break;

            case KeyEvent.KEYCODE_MEDIA_NEXT:
                translated = 0xB0;
                break;

            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                translated = 0xB1;
                break;

            case KeyEvent.KEYCODE_MEDIA_STOP:
                translated = 0xB2;
                break;

            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                translated = 0xB3;
                break;

            case KeyEvent.KEYCODE_KANA:
                translated = 0x15;
                break;

            case KeyEvent.KEYCODE_HENKAN:
                translated = 0x1C;
                break;

            case KeyEvent.KEYCODE_MUHENKAN:
                translated = 0x1D;
                break;

            case KeyEvent.KEYCODE_EISU:
                translated = 0xF0;
                break;

            case KeyEvent.KEYCODE_KATAKANA_HIRAGANA:
                translated = 0xF2;
                break;

            case KeyEvent.KEYCODE_ZENKAKU_HANKAKU:
                translated = 0xF3;
                break;

            case KeyEvent.KEYCODE_RO:
                translated = 0xC1;
                break;

            case KeyEvent.KEYCODE_YEN:
                translated = 0xDC;
                break;

            default:
                translated = 0;
            }
        }

        if (translated == 0) {
            if (preserveRemoteBack) {
                return 0;
            }

            // Do not translate with scan code if we have a normalized mapping
            if (prefConfig.forceQwerty && hasNormalizedMapping(keycode, deviceId)) {
                return 0;
            }

            // Fall back to scancode translation
            translated = KeyMapper.getWindowsKeyCode(scancode);
            if (translated < 0) {
                return 0;
            }
        }

        return (short) ((KEY_PREFIX << 8) | translated);
    }

    @Override
    public void onInputDeviceAdded(int index) {
        InputDevice device = deviceLookup.getDevice(index);
        if (device != null && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
            keyboardMappings.put(index, new KeyboardMapping(device));
        }
    }

    @Override
    public void onInputDeviceRemoved(int index) {
        keyboardMappings.remove(index);
    }

    @Override
    public void onInputDeviceChanged(int index) {
        keyboardMappings.remove(index);

        InputDevice device = deviceLookup.getDevice(index);
        if (device != null && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
            keyboardMappings.set(index, new KeyboardMapping(device));
        }
    }
}
