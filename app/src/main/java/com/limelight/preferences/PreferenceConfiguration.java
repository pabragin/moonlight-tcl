package com.limelight.preferences;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.view.Display;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.profiles.ProfilesManager;

public class PreferenceConfiguration {

    public enum ScaleMode {
        FIT,
        FILL,
        STRETCH
    }

    public enum FormatOption {
        AUTO,
        FORCE_AV1,
        FORCE_HEVC,
        FORCE_H264,
    };

    public enum AnalogStickForScrolling {
        NONE,
        RIGHT,
        LEFT
    }

    public static final String CUSTOM_BITRATE_PREF_STRING = "edit_diy_bitrate";
    public static final String CUSTOM_REFRESH_RATE_PREF_STRING = "custom_refresh_rate";
    public static final String CUSTOM_RESOLUTION_PREF_STRING = "edit_diy_w_h";

    private static final String LEGACY_RES_FPS_PREF_STRING = "list_resolution_fps";
    private static final String LEGACY_ENABLE_51_SURROUND_PREF_STRING = "checkbox_51_surround";
    private static final String LEGACY_STRETCH_PREF_STRING = "checkbox_stretch_video";
    private static final String LEGACY_ENFORCE_REFRESH_RATE_STRING = "checkbox_enforce_refresh_rate";

    static final String RESOLUTION_PREF_STRING = "list_resolution";
    static final String FPS_PREF_STRING = "list_fps";
    static final String BITRATE_PREF_STRING = "seekbar_bitrate_kbps";
    private static final String BITRATE_PREF_OLD_STRING = "seekbar_bitrate";
    private static final String METERED_BITRATE_PREF_STRING = "seekbar_metered_bitrate_kbps";
    private static final String ENFORCE_DISPLAY_MODE_PREF_STRING = "checkbox_enforce_display_mode";
    private static final String USE_VIRTUAL_DISPLAY_PREF_STRING = "checkbox_use_virtual_display";
    private static final String RESOLUTION_SCALE_FACTOR_PREF_STRING = "seekbar_resolution_scale_factor";
    private static final String RESUME_WITHOUT_CONFIRM_PREF_STRING = "checkbox_resume_without_confirm";
    private static final String VIDEO_SCALE_MODE_PREF_STRING = "list_video_scale_mode";
    private static final String SOPS_PREF_STRING = "checkbox_enable_sops";
    private static final String DISABLE_TOASTS_PREF_STRING = "checkbox_disable_warnings";
    private static final String HOST_AUDIO_PREF_STRING = "checkbox_host_audio";
    private static final String DEADZONE_PREF_STRING = "seekbar_deadzone";
    private static final String LANGUAGE_PREF_STRING = "list_languages";
    private static final String SMALL_ICONS_PREF_STRING = "checkbox_small_icon_mode";
    private static final String MULTI_CONTROLLER_PREF_STRING = "checkbox_multi_controller";
    static final String AUDIO_CONFIG_PREF_STRING = "list_audio_config";
    private static final String USB_DRIVER_PREF_SRING = "checkbox_usb_driver";
    private static final String VIDEO_FORMAT_PREF_STRING = "video_format";
    private static final String LEGACY_DISABLE_FRAME_DROP_PREF_STRING = "checkbox_disable_frame_drop";
    private static final String ENABLE_HDR_PREF_STRING = "checkbox_enable_hdr";
    private static final String ENABLE_PERF_OVERLAY_STRING = "checkbox_enable_perf_overlay";
    private static final String ENABLE_PERF_LOGGING = "checkbox_enable_perf_logging";
    private static final String BIND_ALL_USB_STRING = "checkbox_usb_bind_all";
    /** Who drives Xbox gamepads on USB: "all" (the app, even pads the TV knows), "unknown" (the app, only pads the TV does not know), "off" (the TV) */
    public static final String USB_GAMEPAD_DRIVER_PREF_STRING = "list_usb_gamepad_driver";
    // Moonlight's own USB driver takes every cabled gamepad: its rumble goes over USB, never through the input stack
    public static final String DEFAULT_USB_GAMEPAD_DRIVER = "all";
    private static final String MOUSE_EMULATION_STRING = "checkbox_mouse_emulation";
    private static final String ANALOG_SCROLLING_PREF_STRING = "analog_scrolling";
    private static final String MOUSE_NAV_BUTTONS_STRING = "checkbox_mouse_nav_buttons";
    private static final String SEEKBAR_MOUSE_SPEED = "seekbar_mouse_speed";
    static final String UNLOCK_FPS_STRING = "checkbox_unlock_fps";
    private static final String FLIP_FACE_BUTTONS_PREF_STRING = "checkbox_flip_face_buttons";
    private static final String LATENCY_TOAST_PREF_STRING = "checkbox_enable_post_stream_toast";
    private static final String FRAME_PACING_PREF_STRING = "frame_pacing";
    private static final String ABSOLUTE_MOUSE_MODE_PREF_STRING = "checkbox_absolute_mouse_mode";
    private static final String ENABLE_AUDIO_FX_PREF_STRING = "checkbox_enable_audiofx";
    private static final String AAUDIO_PREF_STRING = "checkbox_aaudio_renderer";
    private static final String REDUCE_REFRESH_RATE_PREF_STRING = "checkbox_reduce_refresh_rate";
    private static final String FULL_RANGE_PREF_STRING = "checkbox_full_range";
    private static final String MINIMAL_POST_PROCESSING_PREF_STRING = "checkbox_minimal_post_processing";
    private static final String TV_COMPOSITOR_LAYER_PREF_STRING = "checkbox_tv_compositor_layer";
    private static final String GAMEPAD_TOUCHPAD_AS_MOUSE_PREF_STRING = "checkbox_gamepad_touchpad_as_mouse";
    private static final String GAMEPAD_MOTION_SENSORS_PREF_STRING = "checkbox_gamepad_motion_sensors";
    private static final String FULL_SCREEN_PREF_STRING = "checkbox_full_screen";

    private static final String ENABLE_RUMBLE_PREF_STRING = "checkbox_enable_rumble";
    private static final String LATENCY_TEST_PREF_STRING = "checkbox_latency_test";
    private static final String PREVENT_PACKET_LOSS_PREF_STRING = "checkbox_prevent_packet_loss";


    private static final String CHECKBOX_ENABLE_BATTERY_REPORT = "checkbox_gamepad_enable_battery_report";
    private static final String CHECKBOX_GAMEPAD_NOTICES = "checkbox_gamepad_notices";
    private static final String CHECKBOX_USB_KEYBOARD_DRIVER = "checkbox_usb_keyboard_driver";
    private static final String CHECKBOX_FORCE_QWERTY = "checkbox_force_qwerty";
    private static final String CHECKBOX_BACK_AS_META = "checkbox_back_as_meta";
    private static final String CHECKBOX_IGNORE_SYNTH_EVENTS = "checkbox_ignore_synth_events";
    private static final String CHECKBOX_BACK_AS_GUIDE = "checkbox_back_as_guide";
    private static final String CHECKBOX_SMART_CLIPBOARD_SYNC = "checkbox_smart_clipboard_sync";
    private static final String CHECKBOX_SMART_CLIPBOARD_SYNC_TOAST = "checkbox_smart_clipboard_sync_toast";
    private static final String CHECKBOX_HIDE_CLIPBOARD_CONTENT = "checkbox_hide_clipboard_content";


    private static final String CHECKBOX_ENABLE_QUIT_DIALOG = "checkbox_enable_quit_dialog";

    private static final String CHECKBOX_ENABLE_FLOATING_BUTTON = "checkbox_enable_floating_button";


    //竖屏模式
    //屏幕特殊按键

    //屏幕特殊按键 震动

    //自动摇杆

    //触控屏幕灵敏度
    private static final String SEEKBAR_TRACKPAD_SENSITIVITY_X = "seekbar_trackpad_sensitivity_x";
    private static final String SEEKBAR_TRACKPAD_SENSITIVITY_Y = "seekbar_trackpad_sensitivity_y";
    private static final String CHECKBOX_TRACKPAD_DRAG_DROP_VIBRATION = "checkbox_trackpad_drag_drop_vibration";
    private static final String SEEKBAR_TRACKPAD_DRAG_DROP_THRESHOLD = "seekbar_trackpad_drag_drop_threshold";
    private static final String CHECKBOX_TRACKPAD_SWAP_AXIS = "checkbox_trackpad_swap_axis";

    private static final String CHECKBOX_ENABLE_COMMIT_TEXT = "checkbox_enable_commit_text";

    // This build targets 4K TVs (TCL C8K and similar): default to 4K60 at 80 Mbps (see getDefaultBitrate)
    static final String DEFAULT_RESOLUTION = "3840x2160";
    static final String DEFAULT_FPS = "60";
    private static final boolean DEFAULT_ENFORCE_DISPLAY_MODE = false;
    private static final boolean DEFAULT_USE_VIRTUAL_DISPLAY = false;
    private static final String DEFAULT_VIDEO_SCALE_MODE = "fit";
    private static final int DEFAULT_RESOLUTION_SCALE_FACTOR = 100;
    private static final boolean DEFAULT_RESUME_WITHOUT_CONFIRM = false;
    private static final boolean DEFAULT_SOPS = true;
    private static final boolean DEFAULT_DISABLE_TOASTS = false;
    private static final boolean DEFAULT_HOST_AUDIO = false;
    private static final int DEFAULT_DEADZONE = 5;
    public static final String DEFAULT_LANGUAGE = "default";
    private static final boolean DEFAULT_MULTI_CONTROLLER = true;
    private static final String DEFAULT_VIDEO_FORMAT = "auto";

    private static final boolean DEFAULT_ENABLE_HDR = true;
    private static final boolean DEFAULT_ENABLE_PERF_OVERLAY = false;
    private static final boolean DEFAULT_PERF_OVERLAY_BOTTOM = false;
    private static final boolean DEFAULT_ENABLE_PERF_LOGGING = false;
    private static final boolean DEFAULT_MOUSE_EMULATION = true;
    private static final String DEFAULT_ANALOG_STICK_FOR_SCROLLING = "right";
    private static final boolean DEFAULT_MOUSE_NAV_BUTTONS = false;
    private static final int DEFAULT_MOUSE_SPEED = 100;
    private static final boolean DEFAULT_UNLOCK_FPS = false;
    private static final boolean DEFAULT_FLIP_FACE_BUTTONS = false;
    private static final String DEFAULT_AUDIO_CONFIG = "2"; // Stereo
    private static final boolean DEFAULT_LATENCY_TOAST = false;
    private static final String DEFAULT_FRAME_PACING = "latency";
    private static final boolean DEFAULT_ABSOLUTE_MOUSE_MODE = false;
    private static final boolean DEFAULT_ENABLE_AUDIO_FX = false;
    private static final boolean DEFAULT_REDUCE_REFRESH_RATE = false;
    private static final boolean DEFAULT_FULL_RANGE = false;
    // Off by default only on TCL G15 firmware older than V048.000462 (see isTclG15WithCorruptGameMode())
    private static final boolean DEFAULT_MINIMAL_POST_PROCESSING = !isTclG15WithCorruptGameMode();
    // On by default only on TCL firmware that freezes on exit (see isTclFirmwareWithExitFreeze())
    private static final boolean DEFAULT_TV_COMPOSITOR_LAYER = isTclFirmwareWithExitFreeze();
    private static final boolean DEFAULT_GAMEPAD_TOUCHPAD_AS_MOUSE = false;
    private static final boolean DEFAULT_GAMEPAD_MOTION_SENSORS = true;
    // On: Bluetooth pads rumble through the Bluetooth stack (BluetoothHidRumble), which never touches
    // system_server's InputReader and its Android 14 crash; on TVs with that crash there is no other path.
    private static final boolean DEFAULT_ENABLE_RUMBLE = true;
    private static final boolean DEFAULT_PREVENT_PACKET_LOSS = false;
    // A TV has no battery indicator worth the extra InputReader traffic
    private static final boolean DEFAULT_GAMEPAD_ENABLE_BATTERY_REPORT = true;
    // Cards over the stream when a gamepad joins or its battery runs low
    private static final boolean DEFAULT_GAMEPAD_NOTICES = true;
    private static final boolean DEFAULT_USB_KEYBOARD_DRIVER = false;
    private static final boolean DEFAULT_FORCE_QWERTY = true;
    private static final boolean DEFAULT_SEND_META_ON_PHYSICAL_BACK = false;
    private static final boolean DEFAULT_IGNORE_SYNTH_EVENTS = false;
    private static final boolean DEFAULT_ENABLE_FLOATING_BUTTON = false;
    private static final boolean DEFAULT_BACK_AS_GUIDE = false;
    private static final boolean DEFAULT_SMART_CLIPBOARD_SYNC = false;
    private static final boolean DEFAULT_SMART_CLIPBOARD_SYNC_TOAST = true;
    private static final boolean DEFAULT_HIDE_CLIPBOARD_CONTENT = true;
    private static final int DEFAULT_TRACKPAD_SENSITIVITY_X = 100;
    private static final int DEFAULT_TRACKPAD_SENSITIVITY_Y = 100;
    private static final boolean DEFAULT_TRACKPAD_DRAG_DROP_VIBRATION = false;
    private static final int DEFAULT_TRACKPAD_DRAG_DROP_THRESHOLD = 250;
    private static final boolean DEFAULT_TRACKPAD_SWAP_AXIS = false;
    private static final boolean DEFAULT_ENABLE_COMMIT_TEXT = false;

    private static final boolean DEFAULT_FULL_SCREEN = true;

    public static final int FRAME_PACING_MIN_LATENCY = 0;
    public static final int FRAME_PACING_BALANCED = 1;
    public static final int FRAME_PACING_CAP_FPS = 2;
    public static final int FRAME_PACING_MAX_SMOOTHNESS = 3;

    public static final String RES_360P = "640x360";
    public static final String RES_480P = "854x480";
    public static final String RES_720P = "1280x720";
    public static final String RES_1080P = "1920x1080";
    public static final String RES_1440P = "2560x1440";
    public static final String RES_4K = "3840x2160";

    public int width, height, bitrate;
    public float fps;
//    public String customBitrate;
    public String customResolution;
    public String customRefreshRate;
    public int meteredBitrate;
    public FormatOption videoFormat;
    public int framePacingWarpFactor = 0;
    public int deadzonePercentage;
    public boolean enforceDisplayMode, useVirtualDisplay, enableSops, playHostAudio, disableWarnings, fullScreen;
    public ScaleMode videoScaleMode;
    public String language;
    public boolean smallIconMode, multiController, usbDriver, flipFaceButtons;
    public boolean enableBatteryReport;
    public boolean gamepadNotices;
    public boolean usbKeyboardDriver;
    public boolean forceQwerty;
    public boolean backAsMeta;
    public boolean ignoreSynthEvents;
    public boolean backAsGuide;
    public boolean smartClipboardSync;
    public boolean smartClipboardSyncToast;
    public boolean hideClipboardContent;
    public boolean enableHdr;

    public boolean enablePerfOverlay;
    public boolean enablePerfLogging;
    //简化版性能信息
    public boolean enablePerfOverlayLite;

    public boolean enablePerfOverlayLiteDialog;

    public boolean enablePerfOverlayBottom;

    public boolean enableLatencyToast;
    public boolean enableBackMenu;
    public boolean enableFloatingButton;

    //Invert video width/height
    public int resolutionScaleFactor;
    public boolean resumeWithoutConfirm;
    //竖屏模式
    //修复JoyCon十字键
    public boolean enableJoyConFix;



    //串流画面顶部居中显示

    //触控屏幕灵敏度
    //超出边界自动回中心点

    //触控灵敏度调节范围

    //多点触控灵敏度调节

    //触控板模式灵敏度


    //多点触控模式

    //物理光标捕获
    public boolean enableMouseLocalCursor;


    //禁用内置的特殊指令
    public boolean disableDefaultExtraKeys;

    //强制使用设备自身的震动马达

    // Enable forwarding of commitText from soft keyboard
    public boolean enableCommitText;





    public int trackpadSensitivityX;
    public int trackpadSensitivityY;
    public boolean trackpadDragDropVibration;
    public int trackpadDragDropThreshold;
    public boolean trackpadSwapAxis;

    public boolean bindAllUsb;
    public boolean mouseEmulation;
    public AnalogStickForScrolling analogStickForScrolling;
    public boolean mouseNavButtons;
    public int mouseSpeed;
    public boolean unlockFps;

    public MoonBridge.AudioConfiguration audioConfiguration;
    public int framePacing;
    public boolean absoluteMouseMode;
    public boolean enableAudioFx;
    public boolean useAAudio;
    public boolean reduceRefreshRate;
    public boolean minimalPostProcessing;
    public boolean tvCompositorLayer;
    public boolean fullRange;
    public boolean gamepadMotionSensors;
    public boolean gamepadTouchpadAsMouse;
    public boolean enableRumble;
    /** Pads with trigger motors repeat the main rumble in the triggers (hosts with an Xbox 360 pad send none) */
    public boolean rumbleInTriggers;
    /** DualSense adaptive trigger effects from the host play as vibration on pads with motors in the triggers */
    public boolean adaptiveTriggersAsRumble;
    public boolean preventPacketLoss;

    public boolean latencyTest;




    public static boolean isNativeResolution(int width, int height) {
        // It's not a native resolution if it matches an existing resolution option
        if (width == 640 && height == 360) {
            return false;
        }
        else if (width == 854 && height == 480) {
            return false;
        }
        else if (width == 1280 && height == 720) {
            return false;
        }
        else if (width == 1920 && height == 1080) {
            return false;
        }
        else if (width == 2560 && height == 1440) {
            return false;
        }
        else if (width == 3840 && height == 2160) {
            return false;
        }

        return true;
    }

    // If we have a screen that has semi-square dimensions, we may want to change our behavior
    // to allow any orientation and vertical+horizontal resolutions.
    public static boolean isSquarishScreen(int width, int height) {
        float longDim = Math.max(width, height);
        float shortDim = Math.min(width, height);

        // We just put the arbitrary cutoff for a square-ish screen at 1.3
        return longDim / shortDim < 1.3f;
    }

    public static boolean isSquarishScreen(Display display) {
        int width, height;

        width = display.getMode().getPhysicalWidth();
        height = display.getMode().getPhysicalHeight();

        return isSquarishScreen(width, height);
    }

    private static String convertFromLegacyResolutionString(String resString) {
        if (resString.equalsIgnoreCase("360p")) {
            return RES_360P;
        }
        else if (resString.equalsIgnoreCase("480p")) {
            return RES_480P;
        }
        else if (resString.equalsIgnoreCase("720p")) {
            return RES_720P;
        }
        else if (resString.equalsIgnoreCase("1080p")) {
            return RES_1080P;
        }
        else if (resString.equalsIgnoreCase("1440p")) {
            return RES_1440P;
        }
        else if (resString.equalsIgnoreCase("4K")) {
            return RES_4K;
        }
        else {
            // Should be unreachable
            return RES_720P;
        }
    }

    private static int getWidthFromResolutionString(String resString) {
        return Integer.parseInt(resString.split("x")[0]);
    }

    private static int getHeightFromResolutionString(String resString) {
        return Integer.parseInt(resString.split("x")[1]);
    }

    private static String getResolutionString(int width, int height) {
        switch (height) {
            case 360:
                return RES_360P;
            case 480:
                return RES_480P;
            default:
            case 720:
                return RES_720P;
            case 1080:
                return RES_1080P;
            case 1440:
                return RES_1440P;
            case 2160:
                return RES_4K;
        }
    }

    public static int getDefaultBitrate(String resString, String fpsString) {
        int width = getWidthFromResolutionString(resString);
        int height = getHeightFromResolutionString(resString);
        int fps = Math.round(Float.parseFloat(fpsString));

        // This logic is shamelessly stolen from Moonlight Qt:
        // https://github.com/moonlight-stream/moonlight-qt/blob/master/app/settings/streamingpreferences.cpp

        // Don't scale bitrate linearly beyond 60 FPS. It's definitely not a linear
        // bitrate increase for frame rate once we get to values that high.
        double frameRateFactor = (fps <= 60 ? fps : (Math.sqrt(fps / 60.f) * 60.f)) / 30.f;

        // TODO: Collect some empirical data to see if these defaults make sense.
        // We're just using the values that the Shield used, as we have for years.
        int[] pixelVals = {
            640 * 360,
            854 * 480,
            1280 * 720,
            1920 * 1080,
            2560 * 1440,
            3840 * 2160,
            -1,
        };
        float[] factorVals = {
            1,
            2,
            5,
            10,
            20,
            // 4K60 -> 80 Mbps, the same as upstream. It fits the TV's built-in 100 Mbps Ethernet port together
            // with audio and overhead. Measured on a TCL C8K with a clean gigabit link: the MediaTek decoder needs
            // 12 ms per 4K60 HEVC HDR frame at 60 Mbps, 13 ms at 100 Mbps (58-60 fps reach the screen in a heavy
            // scene) and 15 ms at 150 Mbps (49-59 fps).
            40,
            -1
        };

        // Calculate the resolution factor by linear interpolation of the resolution table
        float resolutionFactor;
        int pixels = width * height;
        for (int i = 0; ; i++) {
            if (pixels == pixelVals[i]) {
                // We can bail immediately for exact matches
                resolutionFactor = factorVals[i];
                break;
            }
            else if (pixels < pixelVals[i]) {
                if (i == 0) {
                    // Never go below the lowest resolution entry
                    resolutionFactor = factorVals[i];
                }
                else {
                    // Interpolate between the entry greater than the chosen resolution (i) and the entry less than the chosen resolution (i-1)
                    resolutionFactor = ((float)(pixels - pixelVals[i-1]) / (pixelVals[i] - pixelVals[i-1])) * (factorVals[i] - factorVals[i-1]) + factorVals[i-1];
                }
                break;
            }
            else if (pixelVals[i] == -1) {
                // Never go above the highest resolution entry
                resolutionFactor = factorVals[i-1];
                break;
            }
        }

        return (int)Math.round(resolutionFactor * frameRateFactor) * 1000;
    }

    // TCL Pentonic 700 firmware that freezes the TV when leaving the stream or opening a menu over it.
    // MediaTek fixed it in the composer (vsync-wait timeout, frame-sync mode change handling) in
    // T653T01 V655 ("V8-T653T01-LF1V655": C6K-C8K, X11K, C955...) and in the North American branch
    // T653T02 V339 ("V8-0012T02-LF1V339": QM8K, QM7K, Q77K, QM6K, 2024 QM8/QM7), numbered separately.
    // The second layer starts on below those versions; an unparseable version counts as old.
    public static boolean isTclFirmwareWithExitFreeze() {
        String sw = tclSoftwareVersion();
        int fixedIn;
        if (sw.contains("T653T02") || sw.contains("0012T02")) {
            fixedIn = 339;
        } else if (sw.contains("T653T01") || sw.contains("0012T01")) {
            fixedIn = 655;
        } else {
            return false;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("LF1V(\\d+)").matcher(sw);
        return !m.find() || Integer.parseInt(m.group(1)) < fixedIn;
    }

    // TCL's G15 platform (Realtek RTD2881, board rtd6748: C6K in Brazil and Asia-Pacific, P8K, P8L,
    // A400M) corrupted video above 1080p in game mode until firmware V8-0016T01-LF1V048.000462.
    // A G15 set whose version can't be parsed is treated as old.
    public static boolean isTclG15WithCorruptGameMode() {
        String sw = tclSoftwareVersion();
        boolean g15 = sw.contains("0016T01") || sw.contains("6748")
                || Build.HARDWARE.contains("6748") || Build.BOARD.contains("6748");
        if (!g15) {
            return false;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("LF1V(\\d+)(?:\\.(\\d+))?").matcher(sw);
        if (!m.find()) {
            return true;
        }
        int major = Integer.parseInt(m.group(1));
        long build = m.group(2) != null ? Long.parseLong(m.group(2)) : Long.MAX_VALUE;
        return major < 48 || (major == 48 && build < 462);
    }

    // TCL firmware version, e.g. "V8-T653T01-LF1V667"; empty when unreadable
    private static String tclSoftwareVersion() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object value = sp.getMethod("get", String.class).invoke(null, "persist.software.version_id");
            return value != null ? value.toString() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    public static int getDefaultBitrate(Context context) {
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);
        return getDefaultBitrate(
                prefs.getString(RESOLUTION_PREF_STRING, DEFAULT_RESOLUTION),
                prefs.getString(FPS_PREF_STRING, DEFAULT_FPS));
    }

    private static FormatOption getVideoFormatValue(Context context) {
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);

        String str = prefs.getString(VIDEO_FORMAT_PREF_STRING, DEFAULT_VIDEO_FORMAT);
        if (str.equals("auto")) {
            return FormatOption.AUTO;
        }
        else if (str.equals("forceav1")) {
            return FormatOption.FORCE_AV1;
        }
        else if (str.equals("forceh265")) {
            return FormatOption.FORCE_HEVC;
        }
        else if (str.equals("neverh265")) {
            return FormatOption.FORCE_H264;
        }
        else {
            // Should never get here
            return FormatOption.AUTO;
        }
    }

    private static ScaleMode getVideoScaleMode(Context context) {
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);

        String str = prefs.getString(VIDEO_SCALE_MODE_PREF_STRING, DEFAULT_VIDEO_SCALE_MODE);
        if (str.equals("fit")) {
            return ScaleMode.FIT;
        }
        else if (str.equals("fill")) {
            return ScaleMode.FILL;
        }
        else if (str.equals("stretch")) {
            return ScaleMode.STRETCH;
        }
        else {
            // Should never get here
            return ScaleMode.FIT;
        }
    }

    public static String getSelectedFramePacingName(Context context) {
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);
        return prefs.getString(FRAME_PACING_PREF_STRING, DEFAULT_FRAME_PACING);
    }

private static int getFramePacingValue(Context context) {
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);

        // Migrate legacy never drop frames option to the new location
        if (prefs.contains(LEGACY_DISABLE_FRAME_DROP_PREF_STRING)) {
            boolean legacyNeverDropFrames = prefs.getBoolean(LEGACY_DISABLE_FRAME_DROP_PREF_STRING, false);
            prefs.edit()
                    .remove(LEGACY_DISABLE_FRAME_DROP_PREF_STRING)
                    .putString(FRAME_PACING_PREF_STRING, legacyNeverDropFrames ? "balanced" : "latency")
                    .apply();
        }

        String str = prefs.getString(FRAME_PACING_PREF_STRING, DEFAULT_FRAME_PACING);
        if (str.equals("latency")) {
            return FRAME_PACING_MIN_LATENCY;
        }
        else if (str.equals("balanced")) {
            return FRAME_PACING_BALANCED;
        }
        else if (str.equals("cap-fps")) {
            return FRAME_PACING_CAP_FPS;
        }
        else if (str.equals("smoothness")) {
            return FRAME_PACING_MAX_SMOOTHNESS;
        }
        else {
            // Should never get here
            return FRAME_PACING_MIN_LATENCY;
        }
    }

    private static AnalogStickForScrolling getAnalogStickForScrollingValue(Context context) {
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);

        String str = prefs.getString(ANALOG_SCROLLING_PREF_STRING, DEFAULT_ANALOG_STICK_FOR_SCROLLING);
        if (str.equals("right")) {
            return AnalogStickForScrolling.RIGHT;
        }
        else if (str.equals("left")) {
            return AnalogStickForScrolling.LEFT;
        }
        else {
            return AnalogStickForScrolling.NONE;
        }
    }

    public static void resetStreamingSettings(Context context) {
        // We consider resolution, FPS, bitrate, HDR, and video format as "streaming settings" here
        SharedPreferences prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);
        prefs.edit()
                .remove(BITRATE_PREF_STRING)
                .remove(BITRATE_PREF_OLD_STRING)
                .remove(LEGACY_RES_FPS_PREF_STRING)
                .remove(RESOLUTION_PREF_STRING)
                .remove(FPS_PREF_STRING)
                .remove(VIDEO_FORMAT_PREF_STRING)
                .remove(ENABLE_HDR_PREF_STRING)
                .remove(UNLOCK_FPS_STRING)
                .remove(FULL_RANGE_PREF_STRING)
                .apply();
    }

//    public static void completeLanguagePreferenceMigration(Context context) {
//        // Put our language option back to default which tells us that we've already migrated it
//        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
//        prefs.edit().putString(LANGUAGE_PREF_STRING, DEFAULT_LANGUAGE).apply();
//    }

    public static PreferenceConfiguration readPreferences(Context context) {
        return readPreferences(context, null);
    }

    public static PreferenceConfiguration readPreferences(Context context, SharedPreferences prefs) {
        if (prefs == null) {
            prefs = ProfilesManager.getInstance().getOverlayingSharedPreferences(context);
        }
        PreferenceConfiguration config = new PreferenceConfiguration();

        // Migrate legacy preferences to the new locations
        if (prefs.contains(LEGACY_ENABLE_51_SURROUND_PREF_STRING)) {
            if (prefs.getBoolean(LEGACY_ENABLE_51_SURROUND_PREF_STRING, false)) {
                prefs.edit()
                        .remove(LEGACY_ENABLE_51_SURROUND_PREF_STRING)
                        .putString(AUDIO_CONFIG_PREF_STRING, "51")
                        .apply();
            }
        }

        String str = prefs.getString(LEGACY_RES_FPS_PREF_STRING, null);
        if (str != null) {
            if (str.equals("360p30")) {
                config.width = 640;
                config.height = 360;
                config.fps = 30;
            }
            else if (str.equals("360p60")) {
                config.width = 640;
                config.height = 360;
                config.fps = 60;
            }
            else if (str.equals("720p30")) {
                config.width = 1280;
                config.height = 720;
                config.fps = 30;
            }
            else if (str.equals("720p60")) {
                config.width = 1280;
                config.height = 720;
                config.fps = 60;
            }
            else if (str.equals("1080p30")) {
                config.width = 1920;
                config.height = 1080;
                config.fps = 30;
            }
            else if (str.equals("1080p60")) {
                config.width = 1920;
                config.height = 1080;
                config.fps = 60;
            }
            else if (str.equals("4K30")) {
                config.width = 3840;
                config.height = 2160;
                config.fps = 30;
            }
            else if (str.equals("4K60")) {
                config.width = 3840;
                config.height = 2160;
                config.fps = 60;
            }
            else {
                // Should never get here
                config.width = 1280;
                config.height = 720;
                config.fps = 60;
            }

            prefs.edit()
                    .remove(LEGACY_RES_FPS_PREF_STRING)
                    .putString(RESOLUTION_PREF_STRING, getResolutionString(config.width, config.height))
                    .putString(FPS_PREF_STRING, ""+config.fps)
                    .apply();
        }
        else {
            // Use the new preference location
            String resStr = prefs.getString(RESOLUTION_PREF_STRING, PreferenceConfiguration.DEFAULT_RESOLUTION);

            // Convert legacy resolution strings to the new style
            if (!resStr.contains("x")) {
                resStr = PreferenceConfiguration.convertFromLegacyResolutionString(resStr);
                prefs.edit().putString(RESOLUTION_PREF_STRING, resStr).apply();
            }

            config.width = PreferenceConfiguration.getWidthFromResolutionString(resStr);
            config.height = PreferenceConfiguration.getHeightFromResolutionString(resStr);
            config.fps = Float.parseFloat(prefs.getString(FPS_PREF_STRING, PreferenceConfiguration.DEFAULT_FPS));
        }

        if (prefs.contains(LEGACY_STRETCH_PREF_STRING)) {
            boolean stretch = prefs.getBoolean(LEGACY_STRETCH_PREF_STRING, false);
            prefs.edit()
                    .remove(LEGACY_STRETCH_PREF_STRING)
                    .putString(VIDEO_SCALE_MODE_PREF_STRING, stretch ? "stretch" : "fit")
                    .apply();
        }

        if (prefs.contains(LEGACY_ENFORCE_REFRESH_RATE_STRING)) {
            boolean enforce = prefs.getBoolean(LEGACY_ENFORCE_REFRESH_RATE_STRING, false);
            prefs.edit()
                    .remove(LEGACY_ENFORCE_REFRESH_RATE_STRING)
                    .putBoolean(ENFORCE_DISPLAY_MODE_PREF_STRING, enforce)
                    .apply();
        }

        // This must happen after the preferences migration to ensure the preferences are populated
        config.bitrate = prefs.getInt(BITRATE_PREF_STRING, prefs.getInt(BITRATE_PREF_OLD_STRING, 0) * 1000);
        if (config.bitrate == 0) {
            config.bitrate = getDefaultBitrate(context);
        }

        config.meteredBitrate = prefs.getInt((METERED_BITRATE_PREF_STRING), 0);
        if (config.meteredBitrate == 0) {
            config.meteredBitrate = config.bitrate / 4;
            prefs.edit().putInt(METERED_BITRATE_PREF_STRING, 0).apply();
        }

        String audioConfig = prefs.getString(AUDIO_CONFIG_PREF_STRING, DEFAULT_AUDIO_CONFIG);
        if (audioConfig.equals("71")) {
            config.audioConfiguration = MoonBridge.AUDIO_CONFIGURATION_71_SURROUND;
        }
        else if (audioConfig.equals("51")) {
            config.audioConfiguration = MoonBridge.AUDIO_CONFIGURATION_51_SURROUND;
        }
        else /* if (audioConfig.equals("2")) */ {
            config.audioConfiguration = MoonBridge.AUDIO_CONFIGURATION_STEREO;
        }

        config.videoScaleMode = getVideoScaleMode(context);

        config.videoFormat = getVideoFormatValue(context);
        config.framePacing = getFramePacingValue(context);


        String warpFactorStr = prefs.getString(FRAME_PACING_PREF_STRING, "");
        if (warpFactorStr.equals("warp")) {
            config.framePacingWarpFactor = 2;
        } else if (warpFactorStr.equals("warp2")) {
            config.framePacingWarpFactor = 4;
        }

        config.analogStickForScrolling = getAnalogStickForScrollingValue(context);

        config.deadzonePercentage = prefs.getInt(DEADZONE_PREF_STRING, DEFAULT_DEADZONE);


        config.language = prefs.getString(LANGUAGE_PREF_STRING, DEFAULT_LANGUAGE);

        // Checkbox preferences
        config.disableWarnings = prefs.getBoolean(DISABLE_TOASTS_PREF_STRING, DEFAULT_DISABLE_TOASTS);
        config.enforceDisplayMode = prefs.getBoolean(ENFORCE_DISPLAY_MODE_PREF_STRING, DEFAULT_ENFORCE_DISPLAY_MODE);
        config.useVirtualDisplay = prefs.getBoolean(USE_VIRTUAL_DISPLAY_PREF_STRING, DEFAULT_USE_VIRTUAL_DISPLAY);
        config.enableSops = prefs.getBoolean(SOPS_PREF_STRING, DEFAULT_SOPS);
        config.playHostAudio = prefs.getBoolean(HOST_AUDIO_PREF_STRING, DEFAULT_HOST_AUDIO);
        config.smallIconMode = prefs.getBoolean(SMALL_ICONS_PREF_STRING, false);
        config.multiController = prefs.getBoolean(MULTI_CONTROLLER_PREF_STRING, DEFAULT_MULTI_CONTROLLER);
        String usbGamepadDriver = prefs.getString(USB_GAMEPAD_DRIVER_PREF_STRING, DEFAULT_USB_GAMEPAD_DRIVER);
        config.usbDriver = !"off".equals(usbGamepadDriver);
        config.fullScreen = prefs.getBoolean(FULL_SCREEN_PREF_STRING, DEFAULT_FULL_SCREEN);

        config.enableHdr = prefs.getBoolean(ENABLE_HDR_PREF_STRING, DEFAULT_ENABLE_HDR);
        config.enablePerfOverlay = prefs.getBoolean(ENABLE_PERF_OVERLAY_STRING, DEFAULT_ENABLE_PERF_OVERLAY);
        config.enablePerfLogging = prefs.getBoolean(ENABLE_PERF_LOGGING, DEFAULT_ENABLE_PERF_LOGGING);
        config.enablePerfOverlayLite = prefs.getBoolean("checkbox_enable_perf_overlay_lite",DEFAULT_ENABLE_PERF_OVERLAY);
        config.enablePerfOverlayBottom = prefs.getBoolean("checkbox_enable_perf_overlay_bottom",DEFAULT_PERF_OVERLAY_BOTTOM);
        config.bindAllUsb = DEFAULT_USB_GAMEPAD_DRIVER.equals(usbGamepadDriver);
        config.mouseEmulation = prefs.getBoolean(MOUSE_EMULATION_STRING, DEFAULT_MOUSE_EMULATION);
        config.mouseNavButtons = prefs.getBoolean(MOUSE_NAV_BUTTONS_STRING, DEFAULT_MOUSE_NAV_BUTTONS);
        config.mouseSpeed = prefs.getInt(SEEKBAR_MOUSE_SPEED, DEFAULT_MOUSE_SPEED);
        config.unlockFps = prefs.getBoolean(UNLOCK_FPS_STRING, DEFAULT_UNLOCK_FPS);
        config.flipFaceButtons = prefs.getBoolean(FLIP_FACE_BUTTONS_PREF_STRING, DEFAULT_FLIP_FACE_BUTTONS);
        config.enableLatencyToast = prefs.getBoolean(LATENCY_TOAST_PREF_STRING, DEFAULT_LATENCY_TOAST);
        config.enableBackMenu = prefs.getBoolean(CHECKBOX_ENABLE_QUIT_DIALOG,true);
        config.enableFloatingButton = prefs.getBoolean(CHECKBOX_ENABLE_FLOATING_BUTTON,DEFAULT_ENABLE_FLOATING_BUTTON);
        config.resolutionScaleFactor = prefs.getInt(RESOLUTION_SCALE_FACTOR_PREF_STRING, DEFAULT_RESOLUTION_SCALE_FACTOR);

        config.resumeWithoutConfirm = prefs.getBoolean(RESUME_WITHOUT_CONFIRM_PREF_STRING, DEFAULT_RESUME_WITHOUT_CONFIRM);


        //兼容joycon手柄
        config.enableJoyConFix = prefs.getBoolean("checkbox_enable_joyconfix", false);
        //全键盘透明度












        config.enableMouseLocalCursor=prefs.getBoolean("checkbox_mouse_local_cursor",false);



        config.enablePerfOverlayLiteDialog=prefs.getBoolean("checkbox_enable_perf_overlay_lite_dialog",false);

        config.disableDefaultExtraKeys =prefs.getBoolean("checkbox_enable_clear_default_special_button", false);


        config.enableCommitText = prefs.getBoolean(CHECKBOX_ENABLE_COMMIT_TEXT, DEFAULT_ENABLE_COMMIT_TEXT);




        config.trackpadSensitivityX = prefs.getInt(SEEKBAR_TRACKPAD_SENSITIVITY_X, DEFAULT_TRACKPAD_SENSITIVITY_X);
        config.trackpadSensitivityY = prefs.getInt(SEEKBAR_TRACKPAD_SENSITIVITY_Y, DEFAULT_TRACKPAD_SENSITIVITY_Y);
        config.trackpadDragDropVibration = prefs.getBoolean(CHECKBOX_TRACKPAD_DRAG_DROP_VIBRATION, DEFAULT_TRACKPAD_DRAG_DROP_VIBRATION);
        config.trackpadDragDropThreshold = prefs.getInt(SEEKBAR_TRACKPAD_DRAG_DROP_THRESHOLD, DEFAULT_TRACKPAD_DRAG_DROP_THRESHOLD);
        config.trackpadSwapAxis = prefs.getBoolean(CHECKBOX_TRACKPAD_SWAP_AXIS, DEFAULT_TRACKPAD_SWAP_AXIS);

        config.absoluteMouseMode = prefs.getBoolean(ABSOLUTE_MOUSE_MODE_PREF_STRING, DEFAULT_ABSOLUTE_MOUSE_MODE);
        // Battery polling of the gamepad goes through the same InputReader path as everything else;
        // a TV has no battery indicator worth the extra traffic, so default it off there.
        config.enableBatteryReport = prefs.getBoolean(CHECKBOX_ENABLE_BATTERY_REPORT, DEFAULT_GAMEPAD_ENABLE_BATTERY_REPORT);
        config.gamepadNotices = prefs.getBoolean(CHECKBOX_GAMEPAD_NOTICES, DEFAULT_GAMEPAD_NOTICES);
        config.usbKeyboardDriver = prefs.getBoolean(CHECKBOX_USB_KEYBOARD_DRIVER, DEFAULT_USB_KEYBOARD_DRIVER);
        config.forceQwerty = prefs.getBoolean(CHECKBOX_FORCE_QWERTY, DEFAULT_FORCE_QWERTY);
        config.backAsMeta = prefs.getBoolean(CHECKBOX_BACK_AS_META, DEFAULT_SEND_META_ON_PHYSICAL_BACK);
        config.ignoreSynthEvents = prefs.getBoolean(CHECKBOX_IGNORE_SYNTH_EVENTS, DEFAULT_IGNORE_SYNTH_EVENTS);
        config.backAsGuide = prefs.getBoolean(CHECKBOX_BACK_AS_GUIDE, DEFAULT_BACK_AS_GUIDE);
        config.smartClipboardSync = prefs.getBoolean(CHECKBOX_SMART_CLIPBOARD_SYNC, DEFAULT_SMART_CLIPBOARD_SYNC);
        config.smartClipboardSyncToast = prefs.getBoolean(CHECKBOX_SMART_CLIPBOARD_SYNC_TOAST, DEFAULT_SMART_CLIPBOARD_SYNC_TOAST);
        config.hideClipboardContent = prefs.getBoolean(CHECKBOX_HIDE_CLIPBOARD_CONTENT, DEFAULT_HIDE_CLIPBOARD_CONTENT);
        config.enableAudioFx = prefs.getBoolean(ENABLE_AUDIO_FX_PREF_STRING, DEFAULT_ENABLE_AUDIO_FX);
        config.useAAudio = prefs.getBoolean(AAUDIO_PREF_STRING, true);
        config.reduceRefreshRate = prefs.getBoolean(REDUCE_REFRESH_RATE_PREF_STRING, DEFAULT_REDUCE_REFRESH_RATE);
        config.fullRange = prefs.getBoolean(FULL_RANGE_PREF_STRING, DEFAULT_FULL_RANGE);
        config.minimalPostProcessing = prefs.getBoolean(MINIMAL_POST_PROCESSING_PREF_STRING, DEFAULT_MINIMAL_POST_PROCESSING);
        config.tvCompositorLayer = prefs.getBoolean(TV_COMPOSITOR_LAYER_PREF_STRING, DEFAULT_TV_COMPOSITOR_LAYER);
        config.gamepadTouchpadAsMouse = prefs.getBoolean(GAMEPAD_TOUCHPAD_AS_MOUSE_PREF_STRING, DEFAULT_GAMEPAD_TOUCHPAD_AS_MOUSE);
        config.gamepadMotionSensors = prefs.getBoolean(GAMEPAD_MOTION_SENSORS_PREF_STRING, DEFAULT_GAMEPAD_MOTION_SENSORS);
        config.enableRumble = prefs.getBoolean(ENABLE_RUMBLE_PREF_STRING, DEFAULT_ENABLE_RUMBLE);
        config.rumbleInTriggers = prefs.getBoolean("checkbox_rumble_in_triggers", false);
        config.adaptiveTriggersAsRumble = prefs.getBoolean("checkbox_adaptive_triggers_rumble", true);
        config.preventPacketLoss = prefs.getBoolean(PREVENT_PACKET_LOSS_PREF_STRING, DEFAULT_PREVENT_PACKET_LOSS);

        // Default to "on" only on TVs known to need the workarounds; the user can override either way
        config.latencyTest = prefs.getBoolean(LATENCY_TEST_PREF_STRING, false);

        // Read custom values
        config.customResolution = prefs.getString(CUSTOM_RESOLUTION_PREF_STRING, null);
        config.customRefreshRate = prefs.getString(CUSTOM_REFRESH_RATE_PREF_STRING, null);
//        config.customBitrate = prefs.getString(CUSTOM_BITRATE_PREF_STRING, null);



        return config;
    }

    /**
     * The switches "own driver for USB gamepads" and "take over all Xbox gamepads on USB" are one choice now.
     * Rewrites a settings map (the stored settings or a profile's options) in place; true when it changed.
     * A missing old switch counts as its default, on.
     */
    public static boolean migrateUsbDriverOptions(Map<String, Object> options) {
        if (!options.containsKey(USB_DRIVER_PREF_SRING) && !options.containsKey(BIND_ALL_USB_STRING)) {
            return false;
        }
        Object driver = options.remove(USB_DRIVER_PREF_SRING);
        Object all = options.remove(BIND_ALL_USB_STRING);
        if (!options.containsKey(USB_GAMEPAD_DRIVER_PREF_STRING)) {
            boolean driverOn = !(driver instanceof Boolean) || (Boolean) driver;
            boolean allOn = !(all instanceof Boolean) || (Boolean) all;
            options.put(USB_GAMEPAD_DRIVER_PREF_STRING, !driverOn ? "off" : allOn ? "all" : "unknown");
        }
        return true;
    }

    /** Settings stored by older versions, rewritten once at app start before anything reads them */
    public static void migrateLegacyPrefs(Context context) {
        SharedPreferences prefs = android.preference.PreferenceManager.getDefaultSharedPreferences(context);
        Map<String, Object> options = new HashMap<>(prefs.getAll());
        SharedPreferences.Editor editor = prefs.edit();
        boolean changed = false;
        if (migrateUsbDriverOptions(options)) {
            editor.remove(USB_DRIVER_PREF_SRING).remove(BIND_ALL_USB_STRING)
                    .putString(USB_GAMEPAD_DRIVER_PREF_STRING, (String) options.get(USB_GAMEPAD_DRIVER_PREF_STRING));
            changed = true;
        }
        // The 8BitDo raw report switch is gone: the packet log is read whenever the TV keeps one
        if (prefs.contains("checkbox_pad_raw_reports")) {
            editor.remove("checkbox_pad_raw_reports");
            changed = true;
        }
        if (changed) {
            editor.apply();
        }
    }
}
