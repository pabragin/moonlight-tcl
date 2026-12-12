package com.limelight;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothDevice;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import com.limelight.binding.input.BluetoothHidRumble;
import com.limelight.binding.input.ControllerHandler;
import com.limelight.binding.input.EightBitDoReport;
import com.limelight.binding.input.GamepadBatteryMonitor;
import com.limelight.binding.input.driver.MenuUsbGamepads;
import com.limelight.nvstream.input.ControllerPacket;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.ui.GamepadTestView;
import com.limelight.utils.DeviceUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Gamepad test: press anything on any gamepad and it shows here, whatever drives the pad (Android for a
 * Bluetooth pad, Moonlight's own driver for a USB pad or dongle). The picture shows buttons, sticks and
 * triggers; the side shows the connection, the reports per second, the charge, the rumble path and the motion
 * sensors live. Start + A/B/X/Y runs the motors; holding B leaves (the remote's Back works as usual).
 */
public class DebugInfoActivity extends Activity implements MenuUsbGamepads.RawListener {

    private static final long EXIT_HOLD_MS = 1000;
    private static final long RUMBLE_MS = 1000;
    private static final long REFRESH_MS = 100;

    /** One gamepad seen on this screen */
    private static final class Pad {
        final String key;
        String name;
        String connection;
        // The Bluetooth proxy binds asynchronously: the connection is known once it was ready
        boolean connectionKnown;
        InputDevice device;          // null for a pad Moonlight's USB driver holds
        int usbControllerId = -1;
        int monitorId;               // its id in GamepadBatteryMonitor
        int vendorId, productId;
        int buttons;
        float lsx, lsy, rsx, rsy, lt, rt;
        int reports, reportsPerSecond;
        long rateWindowMs;
        int percent = -1;
        boolean charging;
        final float[] gyro = new float[3];
        final float[] accel = new float[3];
        String motionSource;
        long motionAtMs;
        String rumbleResult;
        // Back paddles: the pad says it has them, or one was pressed
        boolean hasPaddles;
        long bDownAtMs;

        Pad(String key) {
            this.key = key;
        }
    }

    private final Map<String, Pad> pads = new LinkedHashMap<>();
    private Pad active;
    private GamepadTestView padView;
    private TextView info;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private GamepadBatteryMonitor batteryMonitor;
    private BluetoothHidRumble btHidRumble;
    private SensorManager sensorManager;
    private SensorEventListener sensorListener;
    private InputDevice sensorDevice;
    private final List<String> preludesRun = new ArrayList<>();
    private boolean motionSetting;

    // Kept for the adb rumble autotest
    private final List<InputDevice> ids = new ArrayList<>();

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            render();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_axitest);

        padView = findViewById(R.id.pad_view);
        info = findViewById(R.id.tx_game_pad_info);
        TextView deviceFacts = findViewById(R.id.tx_content);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        deviceFacts.setText(getString(R.string.debug_info_android_version) + DeviceUtils.getSDKVersionName()
                + "   " + getString(R.string.debug_info_api_version) + Build.VERSION.SDK_INT
                + "   " + getString(R.string.debug_info_kernel_version) + System.getProperty("os.version")
                + "   " + getString(R.string.debug_info_brand_model) + DeviceUtils.getManufacturer() + " " + DeviceUtils.getModel());

        if (BluetoothHidRumble.hasPermission(this)) {
            btHidRumble = BluetoothHidRumble.openIfAvailable(this);
        }

        // adb shell am start -n <pkg>/com.limelight.DebugInfoActivity --ez bt_hid_autotest true [--es pad Xbox]
        // runs the Bluetooth HID rumble test on the first matching gamepad and logs the result (LimeLog)
        if (getIntent().getBooleanExtra("bt_hid_autotest", false)) {
            collectGamepadDevices();
            String wanted = getIntent().getStringExtra("pad");
            InputDevice target = null;
            for (InputDevice dev : ids) {
                if (wanted == null || dev.getName().toLowerCase().contains(wanted.toLowerCase())) {
                    target = dev;
                    break;
                }
            }
            startBtHidTest(target, getIntent().getStringExtra("mac"));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        motionSetting = com.limelight.preferences.PreferenceConfiguration.readPreferences(this).gamepadMotionSensors;
        MenuUsbGamepads.setRawListener(this);
        MenuUsbGamepads.addObserver(usbPadsChanged);
        usbPadsChanged.run();
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (dev != null && ControllerHandler.isAnnouncedGamepad(dev)) {
                padFor(dev);
            }
        }
        batteryMonitor = new GamepadBatteryMonitor(this, this::onBatteries);
        batteryMonitor.setRawReportTap(this::onRawReport);
        batteryMonitor.start();
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacksAndMessages(null);
        MenuUsbGamepads.setRawListener(null);
        MenuUsbGamepads.removeObserver(usbPadsChanged);
        if (batteryMonitor != null) {
            batteryMonitor.stop();
            batteryMonitor = null;
        }
        stopSensors();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (btHidRumble != null) {
            btHidRumble.close();
            btHidRumble = null;
        }
    }

    // ---- Pads ----

    private Pad padFor(InputDevice dev) {
        String key = "dev:" + dev.getDescriptor();
        Pad pad = pads.get(key);
        if (pad == null) {
            pad = new Pad(key);
            pads.put(key, pad);
        }
        if (pad.device != dev || !pad.connectionKnown) {
            pad.device = dev;
            pad.name = dev.getName();
            pad.vendorId = dev.getVendorId();
            pad.productId = dev.getProductId();
            pad.monitorId = dev.getId();
            for (boolean has : dev.hasKeys(KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_2,
                    KeyEvent.KEYCODE_BUTTON_3, KeyEvent.KEYCODE_BUTTON_4)) {
                pad.hasPaddles |= has;
            }
            BluetoothDevice bt = btHidRumble != null && btHidRumble.isReady() ? btHidRumble.resolve(dev) : null;
            pad.connection = bt != null ? getString(R.string.gamepad_test_bluetooth) + " " + bt.getAddress()
                    : dev.isExternal() ? getString(R.string.gamepad_test_system) : null;
            pad.connectionKnown = btHidRumble == null || btHidRumble.isReady() || btHidRumble.isUnavailable();
        }
        return pad;
    }

    private final Runnable usbPadsChanged = () -> {
        List<String> present = new ArrayList<>();
        for (MenuUsbGamepads.Pad usb : MenuUsbGamepads.getPads()) {
            String key = "usb:" + usb.controllerId;
            present.add(key);
            Pad pad = pads.get(key);
            if (pad == null) {
                pad = new Pad(key);
                pads.put(key, pad);
            }
            pad.name = usb.name;
            pad.vendorId = usb.vendorId;
            pad.productId = usb.productId;
            pad.usbControllerId = usb.controllerId;
            pad.hasPaddles |= (usb.supportedButtons & PADDLE_FLAGS) != 0;
            pad.monitorId = -1 - usb.controllerId;
            pad.connection = getString(R.string.gamepad_test_usb_app);
            pad.percent = usb.percent;
            pad.charging = usb.charging;
        }
        pads.entrySet().removeIf(e -> e.getKey().startsWith("usb:") && !present.contains(e.getKey()));
        if (active != null && !pads.containsValue(active)) {
            active = null;
        }
    };

    private void onBatteries(List<GamepadBatteryMonitor.Entry> entries) {
        for (GamepadBatteryMonitor.Entry entry : entries) {
            for (Pad pad : pads.values()) {
                if (pad.monitorId == entry.deviceId) {
                    pad.percent = entry.percent;
                    pad.charging = entry.charging;
                }
            }
        }
    }

    private void select(Pad pad) {
        if (active == pad) {
            return;
        }
        active = pad;
        startSensors(pad);
    }

    private void counted(Pad pad) {
        long now = SystemClock.uptimeMillis();
        pad.reports++;
        if (now - pad.rateWindowMs >= 1000) {
            pad.reportsPerSecond = pad.rateWindowMs == 0 ? 0 : pad.reports;
            pad.reports = 0;
            pad.rateWindowMs = now;
        }
    }

    // ---- Input from pads Android drives ----

    private static boolean isGamepad(InputDevice dev) {
        if (dev == null) {
            return false;
        }
        int sources = dev.getSources();
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private static int flagForKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: return ControllerPacket.A_FLAG;
            case KeyEvent.KEYCODE_BUTTON_B: return ControllerPacket.B_FLAG;
            case KeyEvent.KEYCODE_BUTTON_X: return ControllerPacket.X_FLAG;
            case KeyEvent.KEYCODE_BUTTON_Y: return ControllerPacket.Y_FLAG;
            case KeyEvent.KEYCODE_BUTTON_L1: return ControllerPacket.LB_FLAG;
            case KeyEvent.KEYCODE_BUTTON_R1: return ControllerPacket.RB_FLAG;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return ControllerPacket.LS_CLK_FLAG;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return ControllerPacket.RS_CLK_FLAG;
            case KeyEvent.KEYCODE_BUTTON_START: case KeyEvent.KEYCODE_MENU: return ControllerPacket.PLAY_FLAG;
            case KeyEvent.KEYCODE_BUTTON_SELECT: case KeyEvent.KEYCODE_BACK: return ControllerPacket.BACK_FLAG;
            case KeyEvent.KEYCODE_BUTTON_MODE: return ControllerPacket.SPECIAL_BUTTON_FLAG;
            case KeyEvent.KEYCODE_MEDIA_RECORD: return ControllerPacket.MISC_FLAG;
            case KeyEvent.KEYCODE_DPAD_UP: return ControllerPacket.UP_FLAG;
            case KeyEvent.KEYCODE_DPAD_DOWN: return ControllerPacket.DOWN_FLAG;
            case KeyEvent.KEYCODE_DPAD_LEFT: return ControllerPacket.LEFT_FLAG;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return ControllerPacket.RIGHT_FLAG;
            case KeyEvent.KEYCODE_BUTTON_1: return ControllerPacket.PADDLE1_FLAG;
            case KeyEvent.KEYCODE_BUTTON_2: return ControllerPacket.PADDLE2_FLAG;
            case KeyEvent.KEYCODE_BUTTON_3: return ControllerPacket.PADDLE3_FLAG;
            case KeyEvent.KEYCODE_BUTTON_4: return ControllerPacket.PADDLE4_FLAG;
            default: return 0;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        InputDevice dev = event.getDevice();
        // The remote and keyboards work the screen as usual (Back leaves)
        if (!isGamepad(dev)) {
            return super.dispatchKeyEvent(event);
        }
        Pad pad = padFor(dev);
        select(pad);
        counted(pad);
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_L2) {
            pad.lt = down ? Math.max(pad.lt, 1f) : 0;
        }
        else if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_R2) {
            pad.rt = down ? Math.max(pad.rt, 1f) : 0;
        }
        int flag = flagForKey(event.getKeyCode());
        if (flag != 0 && event.getRepeatCount() == 0) {
            applyButtons(pad, down ? pad.buttons | flag : pad.buttons & ~flag);
        }
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        InputDevice dev = event.getDevice();
        if (!isGamepad(dev) || (event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return super.dispatchGenericMotionEvent(event);
        }
        Pad pad = padFor(dev);
        counted(pad);
        pad.lsx = event.getAxisValue(MotionEvent.AXIS_X);
        pad.lsy = event.getAxisValue(MotionEvent.AXIS_Y);
        // Android's key layouts put the right stick on Z/RZ; a few pads only have RX/RY
        boolean zStick = dev.getMotionRange(MotionEvent.AXIS_Z) != null;
        pad.rsx = event.getAxisValue(zStick ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RX);
        pad.rsy = event.getAxisValue(zStick ? MotionEvent.AXIS_RZ : MotionEvent.AXIS_RY);
        pad.lt = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE));
        pad.rt = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS));
        float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X), hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        int buttons = pad.buttons & ~(ControllerPacket.UP_FLAG | ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG | ControllerPacket.RIGHT_FLAG);
        if (hatX < -0.5f) buttons |= ControllerPacket.LEFT_FLAG;
        if (hatX > 0.5f) buttons |= ControllerPacket.RIGHT_FLAG;
        if (hatY < -0.5f) buttons |= ControllerPacket.UP_FLAG;
        if (hatY > 0.5f) buttons |= ControllerPacket.DOWN_FLAG;
        if (Math.abs(pad.lsx) > 0.3f || Math.abs(pad.lsy) > 0.3f || Math.abs(pad.rsx) > 0.3f || Math.abs(pad.rsy) > 0.3f
                || pad.lt > 0.3f || pad.rt > 0.3f || buttons != pad.buttons) {
            select(pad);
        }
        applyButtons(pad, buttons);
        return true;
    }

    // ---- Input from pads Moonlight's USB driver holds ----

    @Override
    public void onUsbPadState(int controllerId, int buttonFlags, float leftStickX, float leftStickY,
                              float rightStickX, float rightStickY, float leftTrigger, float rightTrigger) {
        Pad pad = pads.get("usb:" + controllerId);
        if (pad == null) {
            usbPadsChanged.run();
            pad = pads.get("usb:" + controllerId);
            if (pad == null) {
                return;
            }
        }
        counted(pad);
        pad.lsx = leftStickX;
        pad.lsy = leftStickY;
        pad.rsx = rightStickX;
        pad.rsy = rightStickY;
        pad.lt = leftTrigger;
        pad.rt = rightTrigger;
        if (buttonFlags != pad.buttons || Math.abs(leftStickX) > 0.3f || Math.abs(leftStickY) > 0.3f
                || Math.abs(rightStickX) > 0.3f || Math.abs(rightStickY) > 0.3f || leftTrigger > 0.3f || rightTrigger > 0.3f) {
            select(pad);
        }
        applyButtons(pad, buttonFlags);
    }

    @Override
    public void onUsbPadMotion(int controllerId, byte motionType, float x, float y, float z) {
        Pad pad = pads.get("usb:" + controllerId);
        if (pad == null) {
            return;
        }
        float[] target = motionType == MoonBridge.LI_MOTION_TYPE_GYRO ? pad.gyro : pad.accel;
        target[0] = x;
        target[1] = y;
        target[2] = z;
        pad.motionSource = getString(R.string.gamepad_test_motion_driver);
        pad.motionAtMs = SystemClock.uptimeMillis();
    }

    // ---- Buttons: rumble combos and leaving ----

    private static final int PADDLE_FLAGS = ControllerPacket.PADDLE1_FLAG | ControllerPacket.PADDLE2_FLAG
            | ControllerPacket.PADDLE3_FLAG | ControllerPacket.PADDLE4_FLAG;

    private void applyButtons(Pad pad, int buttons) {
        pad.hasPaddles |= (buttons & PADDLE_FLAGS) != 0;
        int pressed = buttons & ~pad.buttons;
        boolean start = (buttons & ControllerPacket.PLAY_FLAG) != 0;
        if (start && (pressed & ControllerPacket.A_FLAG) != 0) {
            rumble(pad, (short) 0xFFFF, (short) 0, (short) 0, (short) 0, getString(R.string.gamepad_test_rumble_strong));
        }
        else if (start && (pressed & ControllerPacket.B_FLAG) != 0) {
            rumble(pad, (short) 0, (short) 0xFFFF, (short) 0, (short) 0, getString(R.string.gamepad_test_rumble_weak));
        }
        else if (start && (pressed & ControllerPacket.X_FLAG) != 0) {
            rumble(pad, (short) 0, (short) 0, (short) 0xFFFF, (short) 0xFFFF, getString(R.string.gamepad_test_rumble_triggers));
        }
        else if (start && (pressed & ControllerPacket.Y_FLAG) != 0) {
            rumble(pad, (short) 0xFFFF, (short) 0xFFFF, (short) 0xFFFF, (short) 0xFFFF, getString(R.string.gamepad_test_rumble_all));
        }

        // B alone held for a second leaves the screen
        boolean b = (buttons & ControllerPacket.B_FLAG) != 0;
        if (b && (pad.buttons & ControllerPacket.B_FLAG) == 0) {
            pad.bDownAtMs = start ? 0 : SystemClock.uptimeMillis();
        }
        else if (!b) {
            pad.bDownAtMs = 0;
        }
        pad.buttons = buttons;
    }

    private void checkExitHold() {
        long now = SystemClock.uptimeMillis();
        for (Pad pad : pads.values()) {
            if (pad.bDownAtMs != 0 && now - pad.bDownAtMs >= EXIT_HOLD_MS) {
                pad.bDownAtMs = 0;
                finish();
                return;
            }
        }
    }

    private void rumble(Pad pad, short low, short high, short leftTrigger, short rightTrigger, String what) {
        if (pad.usbControllerId >= 0) {
            final int id = pad.usbControllerId;
            pad.rumbleResult = what + ": " + getString(R.string.gamepad_test_usb_app);
            new Thread(() -> {
                MenuUsbGamepads.rumble(id, low, high, leftTrigger, rightTrigger);
                SystemClock.sleep(RUMBLE_MS);
                MenuUsbGamepads.rumble(id, (short) 0, (short) 0, (short) 0, (short) 0);
            }, "pad-test-rumble").start();
            return;
        }
        BluetoothHidRumble rumble = btHidRumble;
        BluetoothDevice device = rumble != null && pad.device != null ? rumble.resolve(pad.device) : null;
        BluetoothHidRumble.ReportFormat format = BluetoothHidRumble.reportFormatFor(pad.vendorId, pad.productId);
        if (rumble == null || device == null || format == null || !rumble.isReady()) {
            pad.rumbleResult = what + ": " + getString(rumble == null ? R.string.debug_info_bt_hid_permission : R.string.gamepad_test_rumble_none);
            if (rumble == null && !BluetoothHidRumble.hasPermission(this)) {
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_BT_CONNECT);
            }
            return;
        }
        if ((leftTrigger != 0 || rightTrigger != 0) && low == 0 && high == 0 && !format.hasTriggerMotors()) {
            pad.rumbleResult = what + ": " + getString(R.string.gamepad_test_rumble_no_triggers);
            return;
        }
        pad.rumbleResult = what + ": Bluetooth HID (" + format.name() + ")";
        final boolean prelude = !preludesRun.contains(device.getAddress());
        if (prelude) {
            preludesRun.add(device.getAddress());
        }
        new Thread(() -> {
            if (prelude) {
                rumble.runPrelude(device, format);
            }
            String level = format.build(low, high, leftTrigger, rightTrigger);
            rumble.send(device, level);
            int refreshMs = format.refreshIntervalMs();
            long until = SystemClock.uptimeMillis() + RUMBLE_MS;
            while (SystemClock.uptimeMillis() < until) {
                SystemClock.sleep(refreshMs > 0 ? Math.min(refreshMs, until - SystemClock.uptimeMillis()) : until - SystemClock.uptimeMillis());
                if (refreshMs > 0 && SystemClock.uptimeMillis() < until) {
                    rumble.send(device, format.build(low, high, leftTrigger, rightTrigger));
                }
            }
            rumble.send(device, format.build((short) 0, (short) 0, (short) 0, (short) 0));
        }, "pad-test-rumble").start();
    }

    // ---- Motion sensors ----

    // Pads with a kernel driver that reports motion (DualShock, DualSense, Switch) expose Android sensors
    private void startSensors(Pad pad) {
        stopSensors();
        if (pad.device == null) {
            return;
        }
        SensorManager sm = pad.device.getSensorManager();
        Sensor accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor gyroSensor = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (accelSensor == null && gyroSensor == null) {
            return;
        }
        final Pad target = pad;
        sensorListener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                boolean gyro = event.sensor.getType() == Sensor.TYPE_GYROSCOPE;
                float scale = gyro ? (float) Math.toDegrees(1) : 1f;
                float[] out = gyro ? target.gyro : target.accel;
                for (int i = 0; i < 3; i++) {
                    out[i] = event.values[i] * scale;
                }
                target.motionSource = getString(R.string.gamepad_test_motion_android);
                target.motionAtMs = SystemClock.uptimeMillis();
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {
            }
        };
        if (accelSensor != null) {
            sm.registerListener(sensorListener, accelSensor, SensorManager.SENSOR_DELAY_GAME);
        }
        if (gyroSensor != null) {
            sm.registerListener(sensorListener, gyroSensor, SensorManager.SENSOR_DELAY_GAME);
        }
        sensorManager = sm;
        sensorDevice = pad.device;
    }

    private void stopSensors() {
        if (sensorManager != null && sensorListener != null) {
            sensorManager.unregisterListener(sensorListener);
        }
        sensorManager = null;
        sensorListener = null;
        sensorDevice = null;
    }

    // Reader thread: a raw report of a pad read from the Bluetooth packet log (8BitDo)
    private void onRawReport(int deviceId, byte[] buffer, int offset, int length) {
        final float[] gyro = new float[3], accel = new float[3];
        EightBitDoReport.gyro(buffer, offset, gyro);
        EightBitDoReport.accel(buffer, offset, accel);
        handler.post(() -> {
            for (Pad pad : pads.values()) {
                if (pad.monitorId == deviceId && pad.device != null) {
                    System.arraycopy(gyro, 0, pad.gyro, 0, 3);
                    System.arraycopy(accel, 0, pad.accel, 0, 3);
                    pad.motionSource = getString(R.string.gamepad_test_motion_log);
                    pad.motionAtMs = SystemClock.uptimeMillis();
                }
            }
        });
    }

    // ---- Screen ----

    private void render() {
        checkExitHold();
        Pad pad = active;
        if (pad == null && !pads.isEmpty()) {
            pad = pads.values().iterator().next();
        }
        if (pad == null) {
            padView.setState(0, 0, 0, 0, 0, 0, 0);
            info.setText(getString(R.string.gamepad_test_none));
            return;
        }
        padView.setShowPaddles(pad.hasPaddles);
        padView.setState(pad.buttons, pad.lsx, pad.lsy, pad.rsx, pad.rsy, pad.lt, pad.rt);
        if (SystemClock.uptimeMillis() - pad.rateWindowMs > 1500) {
            pad.reportsPerSecond = 0;
        }

        StringBuilder sb = new StringBuilder();
        sb.append(pad.name).append('\n');
        sb.append(String.format(Locale.ROOT, "%04x:%04x", pad.vendorId, pad.productId)).append('\n');
        sb.append(getString(R.string.gamepad_test_connection)).append(' ')
                .append(pad.connection != null ? pad.connection : getString(R.string.gamepad_test_unknown)).append('\n');
        sb.append(getString(R.string.gamepad_test_reports)).append(' ').append(pad.reportsPerSecond).append("/s\n");
        sb.append(getString(R.string.gamepad_test_battery)).append(' ')
                .append(pad.percent >= 0 ? pad.percent + " %" : getString(R.string.gamepad_test_unknown))
                .append(pad.charging ? ", " + getString(R.string.gamepad_test_charging) : "").append("\n\n");

        sb.append(getString(R.string.gamepad_test_rumble)).append('\n');
        sb.append("  ").append(pad.rumbleResult != null ? pad.rumbleResult : getString(R.string.gamepad_test_rumble_how)).append("\n\n");

        sb.append(getString(R.string.gamepad_test_motion)).append('\n');
        if (pad.motionSource != null && SystemClock.uptimeMillis() - pad.motionAtMs < 2000) {
            sb.append("  ").append(pad.motionSource).append('\n');
            sb.append(String.format(Locale.ROOT, "  gyro  %+7.1f %+7.1f %+7.1f °/s%n", pad.gyro[0], pad.gyro[1], pad.gyro[2]));
            sb.append(String.format(Locale.ROOT, "  accel %+7.2f %+7.2f %+7.2f m/s²%n", pad.accel[0], pad.accel[1], pad.accel[2]));
            // What the pad gives, not what a stream sends: the setting decides that
            if (!motionSetting) {
                sb.append("  ").append(getString(R.string.gamepad_test_motion_setting_off)).append('\n');
            }
        }
        else if (pad.device != null && pad.usbControllerId < 0 && EightBitDoReport.isSupportedPad(pad.vendorId, pad.productId)) {
            sb.append("  ").append(getString(R.string.gamepad_test_motion_log_off)).append('\n');
        }
        else {
            sb.append("  ").append(getString(R.string.gamepad_test_motion_none)).append('\n');
        }

        if (pads.size() > 1) {
            sb.append('\n').append(getString(R.string.gamepad_test_other_pads)).append('\n');
            for (Pad other : pads.values()) {
                if (other != pad) {
                    sb.append("  ").append(other.name).append(" · ").append(other.connection).append('\n');
                }
            }
        }
        info.setText(sb.toString());
    }

    private void collectGamepadDevices() {
        ids.clear();
        for (int deviceId : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(deviceId);
            if (dev != null && isGamepad(dev) && dev.getMotionRange(MotionEvent.AXIS_X) != null) {
                ids.add(dev);
            }
        }
    }

    // ---- Bluetooth HID output report test: rumble through the Bluetooth stack, not the input stack ----

    private static final int REQUEST_BT_CONNECT = 0x4254;

    private void startBtHidTest(final InputDevice dev, final String mac) {
        if (!BluetoothHidRumble.hasPermission(this)) {
            Toast.makeText(this, R.string.debug_info_bt_hid_permission, Toast.LENGTH_LONG).show();
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_BT_CONNECT);
            return;
        }
        if (btHidRumble == null) {
            btHidRumble = BluetoothHidRumble.openIfAvailable(this);
            if (btHidRumble == null) {
                showBtHidResult("BluetoothHidRumble.openIfAvailable() returned null: Bluetooth off or no adapter");
                return;
            }
        }
        Toast.makeText(this, R.string.debug_info_bt_hid_running, Toast.LENGTH_SHORT).show();
        // The worker keeps its own reference: onDestroy() may close and drop the field meanwhile
        final BluetoothHidRumble rumble = btHidRumble;
        new Thread(new Runnable() {
            @Override
            public void run() {
                runBtHidTest(rumble, dev, mac);
            }
        }, "BtHidTest").start();
    }

    // Worker thread: sendData() is a blocking binder call into the Bluetooth process
    private void runBtHidTest(BluetoothHidRumble btHidRumble, InputDevice dev, String mac) {
        StringBuilder sb = new StringBuilder();
        long start = SystemClock.uptimeMillis();
        while (!btHidRumble.isReady() && !btHidRumble.isUnavailable() && SystemClock.uptimeMillis() - start < 5000) {
            SystemClock.sleep(50);
        }
        sb.append("hidden API exempted: ").append(btHidRumble.hiddenApiExempted()).append('\n');
        sb.append("proxy ready: ").append(btHidRumble.isReady()).append(" after ")
                .append(SystemClock.uptimeMillis() - start).append(" ms\n");
        BluetoothDevice device;
        BluetoothHidRumble.ReportFormat format;
        if (mac != null) {
            device = btHidRumble.deviceForAddress(mac);
            format = BluetoothHidRumble.XBOX_03;
            sb.append("target by address: ").append(mac).append(" -> ").append(device != null ? "ok" : "invalid").append('\n');
        } else {
            if (dev == null) {
                sb.append("no gamepad connected (").append(ids.size()).append(" candidates)\n");
                showBtHidResult(sb.toString());
                return;
            }
            sb.append("pad: ").append(dev.getName())
                    .append(String.format(" [%04x:%04x]", dev.getVendorId(), dev.getProductId())).append('\n');
            device = btHidRumble.resolve(dev);
            sb.append("bluetooth device: ").append(device != null ? device.getAddress() : "null")
                    .append(" (").append(btHidRumble.lastResolveMethod()).append(")\n");
            format = BluetoothHidRumble.reportFormatFor(dev.getVendorId(), dev.getProductId());
            sb.append("report format: ").append(format != null ? format.name() : "none").append('\n');
        }
        if (device == null || !btHidRumble.isReady()) {
            showBtHidResult(sb.toString());
            return;
        }
        final short full = (short) 0xFFFF, half = (short) 0x8000, zero = 0;
        String stop;
        String[][] steps;
        if (format == null || format == BluetoothHidRumble.XBOX_03) {
            // Xbox: also probe the enable-bit variants and the trigger motors
            stop = BluetoothHidRumble.buildXbox03(0x0F, 0, 0, 0, 0);
            steps = new String[][]{
                    {"strong + weak 100%, enable 0F", BluetoothHidRumble.buildXbox03(0x0F, 0, 0, 100, 100)},
                    {"triggers 100%, enable 0C", BluetoothHidRumble.buildXbox03(0x0C, 100, 100, 0, 0)},
                    {"strong only (byte 5)", BluetoothHidRumble.buildXbox03(0x0F, 0, 0, 100, 0)},
                    {"weak only (byte 6)", BluetoothHidRumble.buildXbox03(0x0F, 0, 0, 0, 100)},
                    {"strong + weak 100%, enable 03", BluetoothHidRumble.buildXbox03(0x03, 0, 0, 100, 100)},
                    {"format.build(low 50%, high 50%)", format != null ? format.build(half, half, zero, zero) : stop},
            };
        } else {
            // Other families: the prelude first (Switch enable-vibration, 8BitDo enhanced mode), then levels
            long t = SystemClock.uptimeMillis();
            btHidRumble.runPrelude(device, format);
            sb.append("prelude for ").append(format.name()).append(": feature report ")
                    .append(format.preludeFeatureReportId()).append(", ").append(format.preludeReports().size())
                    .append(" report(s), ").append(SystemClock.uptimeMillis() - t).append(" ms\n");
            stop = format.build(zero, zero, zero, zero);
            steps = new String[][]{
                    {"strong + weak 100%", format.build(full, full, zero, zero)},
                    {"strong only", format.build(full, zero, zero, zero)},
                    {"weak only", format.build(zero, full, zero, zero)},
                    {"strong + weak 50%", format.build(half, half, zero, zero)},
                    {"triggers 100%", format.hasTriggerMotors() ? format.build(zero, zero, full, full) : null},
            };
        }
        boolean anyFailure = false;
        if (mac != null) {
            // Call-path check against an arbitrary HID device: one report, one stop
            steps = new String[][]{steps[0]};
        }
        int refreshMs = format != null ? format.refreshIntervalMs() : 0;
        for (String[] step : steps) {
            if (step[1] == null) {
                continue;
            }
            long t = SystemClock.uptimeMillis();
            boolean ok = btHidRumble.send(device, step[1]);
            sb.append(ok ? "OK   " : "FAIL ").append(step[0]).append(' ').append(step[1])
                    .append(' ').append(SystemClock.uptimeMillis() - t).append(" ms\n");
            anyFailure |= !ok;
            // Hold the level for 1.2 s, repeating it for pads that stop without a refresh (Switch)
            long holdUntil = SystemClock.uptimeMillis() + 1200;
            while (SystemClock.uptimeMillis() < holdUntil) {
                long remaining = holdUntil - SystemClock.uptimeMillis();
                SystemClock.sleep(refreshMs > 0 ? Math.min(refreshMs, remaining) : remaining);
                if (refreshMs > 0 && SystemClock.uptimeMillis() < holdUntil) {
                    btHidRumble.send(device, step[1]);
                }
            }
            // Stateful formats need a fresh stop report each time (sequence counters)
            stop = format != null ? format.build(zero, zero, zero, zero) : stop;
            ok = btHidRumble.send(device, stop);
            sb.append(ok ? "OK   " : "FAIL ").append("stop\n");
            SystemClock.sleep(600);
        }
        if (anyFailure) {
            long t = SystemClock.uptimeMillis();
            boolean ok = btHidRumble.sendSetReport(device, steps[0][1]);
            sb.append(ok ? "OK   " : "FAIL ").append("setReport(OUTPUT) variant ")
                    .append(SystemClock.uptimeMillis() - t).append(" ms\n");
            SystemClock.sleep(1200);
            btHidRumble.sendSetReport(device, stop);
        }
        showBtHidResult(sb.toString());
    }

    private void showBtHidResult(final String text) {
        LimeLog.info("Bluetooth HID rumble test:\n" + text);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                com.limelight.utils.Dialog.compact(new AlertDialog.Builder(DebugInfoActivity.this)
                        .setTitle(R.string.debug_info_bt_hid_result)
                        .setMessage(text)
                        .setPositiveButton(android.R.string.ok, null)
                        .show());
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BT_CONNECT) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast.makeText(this, granted ? R.string.debug_info_bt_hid_granted : R.string.debug_info_bt_hid_permission, Toast.LENGTH_SHORT).show();
        }
    }

}
