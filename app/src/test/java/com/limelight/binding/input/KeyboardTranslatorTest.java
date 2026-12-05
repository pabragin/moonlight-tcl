package com.limelight.binding.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.view.InputDevice;
import android.view.KeyEvent;

import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.utils.KeyMapper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class KeyboardTranslatorTest {

    private static short vk(int windowsVk) {
        return (short) ((0x80 << 8) | windowsVk);
    }

    @Test
    public void forceQwerty_mapsGermanQwertzAndSpecialKeysByScancode() {
        PreferenceConfiguration config = new PreferenceConfiguration();
        config.forceQwerty = true;
        KeyboardTranslator translator = new KeyboardTranslator(config);

        assertEquals(vk(KeyMapper.VK_Y), translator.translate(KeyEvent.KEYCODE_Z, KeyMapper.KEY_Y, 5));
        assertEquals(vk(KeyMapper.VK_Z), translator.translate(KeyEvent.KEYCODE_Y, KeyMapper.KEY_Z, 5));
        assertEquals(vk(KeyMapper.VK_OEM_102), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_102ND, 5));
        assertEquals(vk(KeyMapper.VK_OEM_6), translator.translate(KeyEvent.KEYCODE_PLUS, KeyMapper.KEY_RIGHTBRACE, 5));
        assertEquals(vk(KeyMapper.VK_RMENU), translator.translate(KeyEvent.KEYCODE_ALT_RIGHT, KeyMapper.KEY_RIGHTALT, 5));
        assertEquals(vk(KeyMapper.VK_LWIN), translator.translate(KeyEvent.KEYCODE_META_LEFT, KeyMapper.KEY_LEFTMETA, 5));
        assertEquals(vk(KeyMapper.VK_RWIN), translator.translate(KeyEvent.KEYCODE_META_RIGHT, KeyMapper.KEY_RIGHTMETA, 5));
        assertEquals(vk(KeyMapper.VK_ESCAPE), translator.translate(KeyEvent.KEYCODE_BACK, KeyMapper.KEY_ESC, 5));
        assertEquals(vk(KeyMapper.VK_SNAPSHOT), translator.translate(KeyEvent.KEYCODE_SYSRQ, KeyMapper.KEY_SYSRQ, 5));
        assertEquals(vk(KeyMapper.VK_APPS), translator.translate(KeyEvent.KEYCODE_MENU, KeyMapper.KEY_COMPOSE, 5));
        assertEquals(vk(KeyMapper.VK_RETURN), translator.translate(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyMapper.KEY_KPENTER, 5));
        assertEquals(vk(KeyMapper.VK_DIVIDE), translator.translate(KeyEvent.KEYCODE_NUMPAD_DIVIDE, KeyMapper.KEY_KPSLASH, 5));

        assertTrue(translator.hasNormalizedMapping(KeyEvent.KEYCODE_Z, KeyMapper.KEY_Y, 5));
        assertTrue(translator.hasNormalizedMapping(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_102ND, 5));
        assertTrue(translator.hasNormalizedMapping(KeyEvent.KEYCODE_PLUS, KeyMapper.KEY_RIGHTBRACE, 5));
        assertTrue(translator.hasNormalizedMapping(KeyEvent.KEYCODE_RIGHT_BRACKET, KeyMapper.KEY_RIGHTBRACE, 5));
        assertTrue(translator.hasNormalizedMapping(KeyEvent.KEYCODE_META_LEFT, KeyMapper.KEY_LEFTMETA, 5));
    }

    @Test
    public void nonForceQwerty_usesAndroidKeycodeAndMarksNonNormalized() {
        PreferenceConfiguration config = new PreferenceConfiguration();
        config.forceQwerty = false;
        KeyboardTranslator translator = new KeyboardTranslator(config);

        assertEquals(vk(KeyMapper.VK_Z), translator.translate(KeyEvent.KEYCODE_Z, KeyMapper.KEY_Y, 5));
        assertFalse(translator.hasNormalizedMapping(KeyEvent.KEYCODE_Z, KeyMapper.KEY_Y, 5));

        assertEquals(vk(KeyMapper.VK_ESCAPE), translator.translate(KeyEvent.KEYCODE_BACK, KeyMapper.KEY_ESC, 5));
        assertEquals(vk(KeyMapper.VK_RETURN), translator.translate(KeyEvent.KEYCODE_NUMPAD_ENTER, 0, 5));
        assertEquals(vk(KeyMapper.VK_OEM_102), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_102ND, 5));
        assertTrue(translator.hasNormalizedMapping(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_102ND, 5));
    }

    @Test
    public void virtualKeyboardCallsWithoutScancodeWork() {
        PreferenceConfiguration config = new PreferenceConfiguration();
        config.forceQwerty = true;
        KeyboardTranslator translator = new KeyboardTranslator(config);

        assertEquals(vk(KeyMapper.VK_LWIN), translator.translate(KeyEvent.KEYCODE_META_LEFT, 0, -1));
        assertEquals(vk(KeyMapper.VK_RETURN), translator.translate(KeyEvent.KEYCODE_ENTER, 0, -1));
        assertEquals(vk(KeyMapper.VK_BACK), translator.translate(KeyEvent.KEYCODE_DEL, 0, -1));
    }

    @Test
    public void mapsExtendedFunctionMediaAndNumpadKeys() {
        PreferenceConfiguration config = new PreferenceConfiguration();
        config.forceQwerty = true;
        KeyboardTranslator translator = new KeyboardTranslator(config);

        assertEquals(vk(0x7C), translator.translate(KeyEvent.KEYCODE_F13, 0, -1));
        assertEquals(vk(0x87), translator.translate(KeyEvent.KEYCODE_F24, 0, -1));
        assertEquals(vk(0xBB), translator.translate(KeyEvent.KEYCODE_NUMPAD_EQUALS, 0, -1));
        assertEquals(vk(0x6C), translator.translate(KeyEvent.KEYCODE_NUMPAD_COMMA, 0, -1));
        assertEquals(vk(0x2C), translator.translate(KeyEvent.KEYCODE_SCREENSHOT, 0, -1));
        assertEquals(vk(0xB3), translator.translate(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0, -1));
        assertEquals(vk(0x15), translator.translate(KeyEvent.KEYCODE_KANA, 0, -1));
        assertEquals(vk(0x1C), translator.translate(KeyEvent.KEYCODE_HENKAN, 0, -1));
        assertEquals(vk(0x1D), translator.translate(KeyEvent.KEYCODE_MUHENKAN, 0, -1));
        assertEquals(vk(0xF0), translator.translate(KeyEvent.KEYCODE_EISU, 0, -1));
        assertEquals(vk(0xF2), translator.translate(KeyEvent.KEYCODE_KATAKANA_HIRAGANA, 0, -1));
        assertEquals(vk(0xF3), translator.translate(KeyEvent.KEYCODE_ZENKAKU_HANKAKU, 0, -1));
        assertEquals(vk(0xC1), translator.translate(KeyEvent.KEYCODE_RO, 0, -1));
        assertEquals(vk(0xDC), translator.translate(KeyEvent.KEYCODE_YEN, 0, -1));

        // Scancode parity for JIS / Korean / ABNT2 / Numpad keys
        assertEquals(vk(0xC1), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_RO, -1));
        assertEquals(vk(0xDC), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_YEN, -1));
        assertEquals(vk(0x15), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_HANGEUL, -1));
        assertEquals(vk(0x19), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_HANJA, -1));
        assertEquals(vk(0x6C), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_KPCOMMA, -1));
        assertEquals(vk(0xBB), translator.translate(KeyEvent.KEYCODE_UNKNOWN, KeyMapper.KEY_KPEQUAL, -1));
    }

    @Test
    public void usesInputDeviceKeyboardMappingWhenScancodeZeroAndPreservesRemoteBack() {
        InputDevice alphabeticKbd = mock(InputDevice.class);
        when(alphabeticKbd.getKeyboardType()).thenReturn(InputDevice.KEYBOARD_TYPE_ALPHABETIC);
        when(alphabeticKbd.getKeyCodeForKeyLocation(KeyEvent.KEYCODE_Y)).thenReturn(KeyEvent.KEYCODE_Z);
        when(alphabeticKbd.getKeyCodeForKeyLocation(KeyEvent.KEYCODE_Z)).thenReturn(KeyEvent.KEYCODE_Y);

        InputDevice tvRemote = mock(InputDevice.class);
        when(tvRemote.getKeyboardType()).thenReturn(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC);

        KeyboardTranslator.InputDeviceLookup lookup = new KeyboardTranslator.InputDeviceLookup() {
            @Override
            public int[] getDeviceIds() {
                return new int[] {10, 20};
            }

            @Override
            public InputDevice getDevice(int deviceId) {
                if (deviceId == 10) {
                    return alphabeticKbd;
                }
                if (deviceId == 20) {
                    return tvRemote;
                }
                return null;
            }
        };

        PreferenceConfiguration config = new PreferenceConfiguration();
        config.forceQwerty = true;
        KeyboardTranslator translatorQwerty = new KeyboardTranslator(config, lookup);

        // When scancode == 0, KeyboardMapping still maps German Y/Z back to US positions
        assertEquals(vk(KeyMapper.VK_Y), translatorQwerty.translate(KeyEvent.KEYCODE_Z, 0, 10));
        assertTrue(translatorQwerty.hasNormalizedMapping(KeyEvent.KEYCODE_Z, 0, 10));

        // Non-alphabetic TV remote KEYCODE_BACK must NEVER be hijacked into VK_ESCAPE
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_BACK, KeyMapper.KEY_ESC, 20));
        assertFalse(translatorQwerty.hasNormalizedMapping(KeyEvent.KEYCODE_BACK, KeyMapper.KEY_ESC, 20));

        // Other keys of a non-alphabetic device follow Android's key code, not the scancode
        assertEquals(vk(KeyMapper.VK_A), translatorQwerty.translate(KeyEvent.KEYCODE_A, KeyMapper.KEY_Q, 20));
        assertFalse(translatorQwerty.hasNormalizedMapping(KeyEvent.KEYCODE_A, KeyMapper.KEY_Q, 20));

        // Volume and mute keys stay unmapped so Android TV handles TV/soundbar volume locally
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_VOLUME_UP, 0, 10));
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_VOLUME_DOWN, 0, 10));
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_VOLUME_MUTE, 0, 10));
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_VOLUME_UP, 0, 20));
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_VOLUME_DOWN, 0, 20));
        assertEquals(0, translatorQwerty.translate(KeyEvent.KEYCODE_VOLUME_MUTE, 0, 20));

        config.forceQwerty = false;
        KeyboardTranslator translatorNoQwerty = new KeyboardTranslator(config, lookup);
        assertEquals(0, translatorNoQwerty.translate(KeyEvent.KEYCODE_BACK, KeyMapper.KEY_ESC, 20));
        assertFalse(translatorNoQwerty.hasNormalizedMapping(KeyEvent.KEYCODE_BACK, KeyMapper.KEY_ESC, 20));
        assertEquals(0, translatorNoQwerty.translate(KeyEvent.KEYCODE_VOLUME_UP, 0, 10));
        assertEquals(0, translatorNoQwerty.translate(KeyEvent.KEYCODE_VOLUME_UP, 0, 20));
    }
}
