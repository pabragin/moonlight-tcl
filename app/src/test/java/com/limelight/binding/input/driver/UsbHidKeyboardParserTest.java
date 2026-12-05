package com.limelight.binding.input.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class UsbHidKeyboardParserTest {

    private static final class RecordedListener implements UsbHidKeyboardParser.Listener {
        final List<String> events = new ArrayList<>();

        @Override
        public void onKey(short wireKey, boolean down, byte modifiers, int hidUsage) {
            events.add(String.format("KEY:%04X:%s:%02X:%02X",
                    wireKey & 0xFFFF, down ? "D" : "U", modifiers & 0xFF, hidUsage & 0xFF));
        }
    }

    @Test
    public void mapsIsoInternationalAndSystemHidUsagesToWindowsVks() {
        assertEquals(0xE2, UsbHidKeyboardParser.hidUsageToWindowsVk(0x64)); // ISO 102nd key (< > |)
        assertEquals(0xDC, UsbHidKeyboardParser.hidUsageToWindowsVk(0x32)); // Non-US # / ~ (ISO)
        assertEquals(0xDD, UsbHidKeyboardParser.hidUsageToWindowsVk(0x30)); // Right Bracket / OEM_6
        assertEquals(0x1B, UsbHidKeyboardParser.hidUsageToWindowsVk(0x29)); // Esc
        assertEquals(0x5B, UsbHidKeyboardParser.hidUsageToWindowsVk(0xE3)); // Left Win
        assertEquals(0xA5, UsbHidKeyboardParser.hidUsageToWindowsVk(0xE6)); // Right Alt (AltGr)
        assertEquals(0x70, UsbHidKeyboardParser.hidUsageToWindowsVk(0x3A)); // F1
        assertEquals(0x7B, UsbHidKeyboardParser.hidUsageToWindowsVk(0x45)); // F12
        assertEquals(0x7C, UsbHidKeyboardParser.hidUsageToWindowsVk(0x68)); // F13
        assertEquals(0x87, UsbHidKeyboardParser.hidUsageToWindowsVk(0x73)); // F24
        assertEquals(0x2E, UsbHidKeyboardParser.hidUsageToWindowsVk(0x4C)); // Delete
        assertEquals(0xC1, UsbHidKeyboardParser.hidUsageToWindowsVk(0x87)); // ABNT2 /? / JIS Ro
        assertEquals(0xF2, UsbHidKeyboardParser.hidUsageToWindowsVk(0x88)); // JIS Katakana/Hiragana
        assertEquals(0xDC, UsbHidKeyboardParser.hidUsageToWindowsVk(0x89)); // JIS Yen
        assertEquals(0x1C, UsbHidKeyboardParser.hidUsageToWindowsVk(0x8A)); // JIS Henkan
        assertEquals(0x1D, UsbHidKeyboardParser.hidUsageToWindowsVk(0x8B)); // JIS Muhenkan
        assertEquals(0x15, UsbHidKeyboardParser.hidUsageToWindowsVk(0x90)); // Hangul / Kana
        assertEquals(0x19, UsbHidKeyboardParser.hidUsageToWindowsVk(0x91)); // Hanja

        assertEquals(KeyEvent.KEYCODE_META_LEFT, UsbHidKeyboardParser.hidUsageToAndroidKeyCode(0xE3));
        assertEquals(KeyEvent.KEYCODE_Q, UsbHidKeyboardParser.hidUsageToAndroidKeyCode(0x14));
        assertEquals(KeyEvent.KEYCODE_Z, UsbHidKeyboardParser.hidUsageToAndroidKeyCode(0x1D));
        assertEquals(KeyEvent.KEYCODE_C, UsbHidKeyboardParser.hidUsageToAndroidKeyCode(0x06));
    }

    @Test
    public void bootKeyboardHandlesAltTabCtrlAltDelAndRollover() {
        UsbHidKeyboardParser parser = new UsbHidKeyboardParser();
        RecordedListener listener = new RecordedListener();

        // Press Left Alt (bit 2 = 0x04) + Tab (0x2B)
        parser.processBootKeyboardReport(new byte[] {0x04, 0x00, 0x2B, 0, 0, 0, 0, 0}, 0, 8, true, listener);
        assertEquals(2, listener.events.size());
        assertEquals("KEY:80A4:D:04:E2", listener.events.get(0));
        assertEquals("KEY:8009:D:04:2B", listener.events.get(1));

        // Release Tab while holding Left Alt
        listener.events.clear();
        parser.processBootKeyboardReport(new byte[] {0x04, 0x00, 0, 0, 0, 0, 0, 0}, 0, 8, true, listener);
        assertEquals(1, listener.events.size());
        assertEquals("KEY:8009:U:04:2B", listener.events.get(0));

        // ErrorRollOver (0x01) preserves current held Alt without bogus releases
        listener.events.clear();
        parser.processBootKeyboardReport(new byte[] {0x04, 0x00, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01}, 0, 8, true, listener);
        assertTrue(listener.events.isEmpty());

        // Hold Left Alt (HID 0x04) + Left Ctrl (HID 0x01) + Del (0x4C) -> Moonlight MODIFIER_CTRL(0x02)|MODIFIER_ALT(0x04)=0x06
        listener.events.clear();
        parser.processBootKeyboardReport(new byte[] {0x05, 0x00, 0x4C, 0, 0, 0, 0, 0}, 0, 8, true, listener);
        assertEquals(2, listener.events.size());
        assertEquals("KEY:80A2:D:06:E0", listener.events.get(0));
        assertEquals("KEY:802E:D:06:4C", listener.events.get(1));
    }

    @Test
    public void resolvesBootKeyboardReportOffsetSafely() {
        assertEquals(-1, UsbBootKeyboardDriver.resolveBootKeyboardReportOffset(null, 8));
        assertEquals(-1, UsbBootKeyboardDriver.resolveBootKeyboardReportOffset(new byte[7], 7));
        assertEquals(0, UsbBootKeyboardDriver.resolveBootKeyboardReportOffset(new byte[8], 8));
        assertEquals(1, UsbBootKeyboardDriver.resolveBootKeyboardReportOffset(
                new byte[] {0x01, 0, 0, 4, 0, 0, 0, 0, 0}, 9));
        assertEquals(-1, UsbBootKeyboardDriver.resolveBootKeyboardReportOffset(
                new byte[] {0x02, 0, 0, 0, 0, 0, 0, 0, 0}, 9));
    }
}
