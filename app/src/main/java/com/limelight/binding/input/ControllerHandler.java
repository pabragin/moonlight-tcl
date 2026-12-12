package com.limelight.binding.input;

import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.BatteryState;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.input.InputManager;
import android.hardware.lights.Light;
import android.hardware.lights.LightState;
import android.hardware.lights.LightsManager;
import android.hardware.lights.LightsRequest;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.widget.Toast;

import com.limelight.GameMenu;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.binding.input.driver.AbstractController;
import com.limelight.binding.input.driver.UsbDriverListener;
import com.limelight.binding.input.driver.UsbDriverService;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.ControllerPacket;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.ui.BatteryDrawable;
import com.limelight.ui.GameGestures;
import com.limelight.ui.GamepadNoticeOverlay;
import com.limelight.utils.Vector2d;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public class ControllerHandler implements InputManager.InputDeviceListener, UsbDriverListener {

    private static final int MAXIMUM_BUMPER_UP_DELAY_MS = 100;

    // Mouse emulation: sample the sticks every 10 ms instead of 50 ms for smoother cursor motion.
    // Each report carries 1/5 of the old per-report movement, so the overall speed is unchanged.
    private static final int MOUSE_EMULATION_REPORT_PERIOD_MS = 10;
    private static final float MOUSE_EMULATION_SPEED_SCALE = MOUSE_EMULATION_REPORT_PERIOD_MS / 50.0f;
    // Holding LT while in mouse emulation scrolls this much faster (stick and D-pad alike)
    private static final int MOUSE_EMULATION_FAST_SCROLL_MULTIPLIER = 3;

    private static final int START_DOWN_TIME_MOUSE_MODE_MS = 750;

    private static final int MINIMUM_BUTTON_DOWN_TIME_MS = 25;

    // Rumble goes through the Bluetooth stack's HID host (BluetoothHidRumble), never through the Android
    // input stack (system_server's InputReader crashes on it on this TV's Android 14 firmware). It is paced
    // for the radio and the pad's firmware: at most one output report per ReportFormat.minIntervalMs() per
    // gamepad, every level change delivered.
    // Consecutive failed sendData() calls after which the gamepad leaves the Bluetooth HID path
    private static final int BT_HID_RUMBLE_MAX_FAILURES = 3;
    // Delay before a report that did not reach the pad (proxy still binding, transient failure) is retried
    private static final int BT_HID_RUMBLE_RETRY_MS = 100;

    private static final int QUICK_MENU_FIRST_STAGE_MS = 200;

    private static final int EMULATING_SPECIAL = 0x1;
    private static final int EMULATING_SELECT = 0x2;
    private static final int EMULATING_TOUCHPAD = 0x4;

    private static final short MAX_GAMEPADS = 16; // Limited by bits in activeGamepadMask

    private static final int BATTERY_RECHECK_INTERVAL_MS = 120 * 1000;

    // On-screen gamepad cards (GamepadNoticeOverlay): how long the connect card waits for the first battery
    // reading, how long after the stream starts the attached pads are announced, and the second warning
    // level below GamepadNoticeOverlay.LOW_BATTERY_PERCENT
    private static final int GAMEPAD_NOTICE_BATTERY_WAIT_MS = 2000;
    private static final int GAMEPAD_NOTICE_STREAM_START_DELAY_MS = 1000;
    private static final int CRITICAL_BATTERY_PERCENT = 10;
    // A Bluetooth pad's Battery Service carries no charging flag: a level that climbs this much above the
    // lowest reading is the charger (a reading that wobbles under rumble load is not)
    private static final int CHARGE_DETECT_RISE_PERCENT = 2;
    // A level that jumps more than this in one reading is not a charger, which raises it slowly; it is the pad's
    // placeholder giving way to the real value
    private static final int CHARGE_DETECT_MAX_JUMP_PERCENT = 15;
    // The Xbox Wireless Controller answers 50 % for the first seconds after it connects and sends the real level
    // once measured (seen: 50 % at 0.1 s, 100 % at 4 s): readings inside this window after the pad appeared are
    // provisional, the connect card waits for a settled one
    private static final int BATTERY_SETTLE_MS = 6000;
    // `adb shell am broadcast -a com.limelight.DEBUG_BATTERY -p <package>`: re-read every pad's charge now and
    // log the value even when it did not change
    private static final String ACTION_DEBUG_BATTERY = "com.limelight.DEBUG_BATTERY";

    private static final Map<Integer, Integer> ANDROID_TO_LI_BUTTON_MAP = Map.ofEntries(
            Map.entry(KeyEvent.KEYCODE_BUTTON_A, ControllerPacket.A_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_B, ControllerPacket.B_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_X, ControllerPacket.X_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_Y, ControllerPacket.Y_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP, ControllerPacket.UP_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_DOWN, ControllerPacket.DOWN_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_LEFT, ControllerPacket.LEFT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_RIGHT, ControllerPacket.RIGHT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP_LEFT, ControllerPacket.UP_FLAG | ControllerPacket.LEFT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_UP_RIGHT, ControllerPacket.UP_FLAG | ControllerPacket.RIGHT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_DOWN_LEFT, ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG),
            Map.entry(KeyEvent.KEYCODE_DPAD_DOWN_RIGHT, ControllerPacket.DOWN_FLAG | ControllerPacket.RIGHT_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_L1, ControllerPacket.LB_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_R1, ControllerPacket.RB_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_THUMBL, ControllerPacket.LS_CLK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_THUMBR, ControllerPacket.RS_CLK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_START, ControllerPacket.PLAY_FLAG),
            Map.entry(KeyEvent.KEYCODE_MENU, ControllerPacket.PLAY_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_SELECT, ControllerPacket.BACK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BACK, ControllerPacket.BACK_FLAG),
            Map.entry(KeyEvent.KEYCODE_BUTTON_MODE, ControllerPacket.SPECIAL_BUTTON_FLAG),

            // This is the Xbox Series X Share button
            Map.entry(KeyEvent.KEYCODE_MEDIA_RECORD, ControllerPacket.MISC_FLAG),

            // This is a weird one, but it's what Android does prior to 4.10 kernels
            // where DualShock/DualSense touchpads weren't mapped as separate devices.
            // https://android.googlesource.com/platform/frameworks/base/+/master/data/keyboards/Vendor_054c_Product_0ce6_fallback.kl
            // https://android.googlesource.com/platform/frameworks/base/+/master/data/keyboards/Vendor_054c_Product_09cc.kl
            Map.entry(KeyEvent.KEYCODE_BUTTON_1, ControllerPacket.TOUCHPAD_FLAG)

            // FIXME: Paddles?
    );

    private final Vector2d inputVector = new Vector2d();

    private final SparseArray<InputDeviceContext> inputDeviceContexts = new SparseArray<>();
    private final SparseArray<UsbDeviceContext> usbDeviceContexts = new SparseArray<>();
    private static final int USB_NOTICE_KEY_BASE = 0x40000000;

    private final NvConnection conn;
    private final Activity activityContext;
    private final double stickDeadzone;
    private final InputDeviceContext defaultContext = new InputDeviceContext();
    private final GameGestures gestures;
    private final InputManager inputManager;
    private final Handler mainThreadHandler;
    private final HandlerThread backgroundHandlerThread;
    private final Handler backgroundThreadHandler;
    // Rumble for Bluetooth gamepads through the Bluetooth stack (null: rumble off, no permission, Bluetooth off)
    private final BluetoothHidRumble btHidRumble;
    // Cards over the stream about gamepads (connect, low battery); null when turned off in the settings
    private final GamepadNoticeOverlay notices;
    private final BroadcastReceiver debugBatteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshAllBatteries();
        }
    };
    // Raw input reports of Bluetooth pads out of the stack's packet log (BluetoothSnoopReader): the charge and
    // the motion sensors of pads whose reports the kernel's HID driver only half decodes. Idle while the TV keeps no log
    private final BluetoothSnoopReader snoopReader;
    // The pads read that way. Written on the main thread, read on the reader thread
    private final java.util.concurrent.CopyOnWriteArrayList<InputDeviceContext> rawReportPads = new java.util.concurrent.CopyOnWriteArrayList<>();
    // Reader thread only: the pad behind each Bluetooth link, when the last attempt to tell was made, scratch values
    private final SparseArray<InputDeviceContext> rawReportLinks = new SparseArray<>();
    private long rawReportBindTriedAtMs;
    private final float[] rawMotion = new float[3];
    private final BluetoothSnoopReader.Listener snoopListener = new BluetoothSnoopReader.Listener() {
        @Override
        public void onHidInputReport(int aclHandle, byte[] buffer, int offset, int length) {
            if (stopped || !EightBitDoReport.matches(buffer, offset, length)) {
                return;
            }
            InputDeviceContext pad = rawReportLinks.get(aclHandle);
            if (pad == null || !pad.rawReports) {
                pad = bindRawReportLink(aclHandle);
                if (pad == null) {
                    return;
                }
            }
            onRawPadReport(pad, buffer, offset);
        }

        @Override
        public void onLinkDown(int aclHandle) {
            rawReportLinks.remove(aclHandle);
        }
    };
    // Answers from a pad's GATT battery client (Bluetooth binder threads)
    private final BluetoothGattBattery.Listener btBatteryListener = new BluetoothGattBattery.Listener() {
        @Override
        public void onBatteryLevel(BluetoothDevice device, int percent) {
            onBtBatteryLevel(device, percent);
        }

        @Override
        public void onChargerConnected(BluetoothDevice device) {
            onBtChargerConnected(device);
        }
    };
    private boolean stopped = false;

    private final PreferenceConfiguration prefConfig;
    private short currentControllers, initialControllers;

    public ControllerHandler(Activity activityContext, NvConnection conn, GameGestures gestures, PreferenceConfiguration prefConfig) {
        this.activityContext = activityContext;
        this.conn = conn;
        this.gestures = gestures;
        this.prefConfig = prefConfig;
        // VibratorManager.getDefaultVibrator() replaces the deprecated VIBRATOR_SERVICE lookup, which
        // stopped rumbling on newer Android releases (upstream moonlight-android 3c6a0d12).
        this.inputManager = (InputManager) activityContext.getSystemService(Context.INPUT_SERVICE);
        this.mainThreadHandler = new Handler(Looper.getMainLooper());

        // Create a HandlerThread to process battery state updates. These can be slow enough
        // that they lead to ANRs if we do them on the main thread.
        this.backgroundHandlerThread = new HandlerThread("ControllerHandler");
        this.backgroundHandlerThread.start();
        this.backgroundThreadHandler = new Handler(backgroundHandlerThread.getLooper());

        // Bluetooth gamepads rumble through the Bluetooth stack's HID host, which bypasses system_server's
        // InputReader and its Android 14 crash (see BluetoothHidRumble). The profile proxy binds
        // asynchronously while the stream starts.
        // The battery path needs the same proxy to find the pad's BluetoothDevice (BluetoothHidRumble.resolve)
        // The gamepad cards need it too, for the name given to the pad in the TV's Bluetooth settings
        this.btHidRumble = prefConfig.enableRumble || prefConfig.enableBatteryReport || prefConfig.gamepadNotices
                ? BluetoothHidRumble.openIfAvailable(activityContext) : null;
        if (btHidRumble != null) {
            btHidRumble.setReportListener(this::onBtHidReport);
        }
        // Raw reports of pads whose kernel driver hides battery and sensors (8BitDo Ultimate 3); idle while the TV keeps no packet log
        this.snoopReader = new BluetoothSnoopReader(snoopListener);
        snoopReader.start();
        if (prefConfig.enableRumble) {
            LimeLog.info("Bluetooth HID rumble: " + (btHidRumble != null ? "binding HID host proxy" :
                    BluetoothHidRumble.hasPermission(activityContext) ? "unavailable (Bluetooth off)" : "no BLUETOOTH_CONNECT permission"));
        }

        // Cards over the stream about gamepads: player number, name from the TV's Bluetooth settings, charge
        GamepadNoticeOverlay overlay = prefConfig.gamepadNotices ? new GamepadNoticeOverlay(activityContext) : null;
        this.notices = overlay != null && overlay.isAvailable() ? overlay : null;

        activityContext.registerReceiver(debugBatteryReceiver, new IntentFilter(ACTION_DEBUG_BATTERY), Context.RECEIVER_EXPORTED);

        int deadzonePercentage = prefConfig.deadzonePercentage;

        this.stickDeadzone = (double)deadzonePercentage / 100.0;

        // Initialize the default context for events with no device
        defaultContext.leftStickXAxis = MotionEvent.AXIS_X;
        defaultContext.leftStickYAxis = MotionEvent.AXIS_Y;
        defaultContext.leftStickDeadzoneRadius = (float) stickDeadzone;
        defaultContext.rightStickXAxis = MotionEvent.AXIS_Z;
        defaultContext.rightStickYAxis = MotionEvent.AXIS_RZ;
        defaultContext.rightStickDeadzoneRadius = (float) stickDeadzone;
        defaultContext.leftTriggerAxis = MotionEvent.AXIS_BRAKE;
        defaultContext.rightTriggerAxis = MotionEvent.AXIS_GAS;
        defaultContext.hatXAxis = MotionEvent.AXIS_HAT_X;
        defaultContext.hatYAxis = MotionEvent.AXIS_HAT_Y;
        defaultContext.controllerNumber = (short) 0;
        defaultContext.assignedControllerNumber = true;
        defaultContext.external = false;

        // Some devices (GPD XD) have a back button which sends input events
        // with device ID == 0. This hits the default context which would normally
        // consume these. Instead, let's ignore them since that's probably the
        // most likely case.
        defaultContext.ignoreBack = true;

        // Get the initially attached set of gamepads. As each gamepad receives
        // its initial InputEvent, we will move these from this set onto the
        // currentControllers set which will allow them to properly unplug
        // if they are removed.
        initialControllers = getAttachedControllerMask(activityContext);

        // Register ourselves for input device notifications
        inputManager.registerInputDeviceListener(this, null);
    }

    private static InputDevice.MotionRange getMotionRangeForJoystickAxis(InputDevice dev, int axis) {
        InputDevice.MotionRange range;

        // First get the axis for SOURCE_JOYSTICK
        range = dev.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK);
        if (range == null) {
            // Now try the axis for SOURCE_GAMEPAD
            range = dev.getMotionRange(axis, InputDevice.SOURCE_GAMEPAD);
        }

        return range;
    }

    @Override
    public void onInputDeviceAdded(int deviceId) {
        if (stopped || notices == null) {
            return;
        }
        InputDevice dev = inputManager.getInputDevice(deviceId);
        if (dev == null || inputDeviceContexts.get(deviceId) != null || !isAnnouncedGamepad(dev)) {
            return;
        }
        // A context normally appears with the pad's first input; the card needs it now (the Bluetooth battery
        // client lives in it). The controller number is still assigned on the first input, as before.
        InputDeviceContext context = createInputDeviceContextForDevice(dev);
        context.attachedAtMs = SystemClock.uptimeMillis();
        inputDeviceContexts.put(deviceId, context);
        announceGamepad(context);
    }

    @Override
    public void onInputDeviceRemoved(int deviceId) {
        InputDeviceContext context = inputDeviceContexts.get(deviceId);
        if (context != null) {
            LimeLog.info("Removed controller: "+context.name+" ("+deviceId+")");
            if (notices != null) {
                notices.dismiss(deviceId);
            }
            releaseControllerNumber(context);
            context.destroy();
            inputDeviceContexts.remove(deviceId);
        }
    }

    // This can happen when gaining/losing input focus with some devices.
    // Input devices that have a trackpad may gain/lose AXIS_RELATIVE_X/Y.
    @Override
    public void onInputDeviceChanged(int deviceId) {
        InputDevice device = InputDevice.getDevice(deviceId);
        if (device == null) {
            return;
        }

        // If we don't have a context for this device, we don't need to update anything
        InputDeviceContext existingContext = inputDeviceContexts.get(deviceId);
        if (existingContext == null) {
            return;
        }

        LimeLog.info("Device changed: "+existingContext.name+" ("+deviceId+")");

        // Migrate the existing context into this new one by moving any stateful elements
        InputDeviceContext newContext = createInputDeviceContextForDevice(device);
        newContext.migrateContext(existingContext);
        inputDeviceContexts.put(deviceId, newContext);
    }

    public void stop() {
        if (stopped) {
            return;
        }

        // Stop new device contexts from being created or used
        stopped = true;

        // Unregister our input device callbacks
        inputManager.unregisterInputDeviceListener(this);

        if (notices != null) {
            mainThreadHandler.post(notices::dismissAll);
        }

        for (int i = 0; i < inputDeviceContexts.size(); i++) {
            InputDeviceContext deviceContext = inputDeviceContexts.valueAt(i);
            // Stop the motors at stream end so they never keep the last level
            if (deviceContext.usesBtHid()) {
                boolean running;
                synchronized (deviceContext.rumbleLock) {
                    running = deviceContext.sentLowFreqMotor != 0 || deviceContext.sentHighFreqMotor != 0 ||
                            deviceContext.sentLeftTriggerMotor != 0 || deviceContext.sentRightTriggerMotor != 0;
                }
                if (running) {
                    // Blocking binder call: stays on the rumble thread, runs before destroy() quits it
                    final InputDeviceContext ctx = deviceContext;
                    backgroundThreadHandler.post(() -> deliverBtHidRumble(ctx, (short)0, (short)0, (short)0, (short)0));
                }
            }
            deviceContext.destroy();
        }

        for (int i = 0; i < usbDeviceContexts.size(); i++) {
            UsbDeviceContext deviceContext = usbDeviceContexts.valueAt(i);
            deviceContext.destroy();
        }
    }

    public void destroy() {
        if (!stopped) {
            stop();
        }

        try {
            activityContext.unregisterReceiver(debugBatteryReceiver);
        } catch (IllegalArgumentException ignored) {
        }

        if (snoopReader != null) {
            snoopReader.close();
        }
        if (btHidRumble != null) {
            // Queued after any final zero report from stop()
            backgroundThreadHandler.post(btHidRumble::close);
        }
        backgroundHandlerThread.quitSafely();
    }

    public void enableSensors() {
        if (stopped) {
            return;
        }

        for (int i = 0; i < inputDeviceContexts.size(); i++) {
            InputDeviceContext deviceContext = inputDeviceContexts.valueAt(i);
            deviceContext.enableSensors();
        }
    }

    private static boolean hasJoystickAxes(InputDevice device) {
        return (device.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
                getMotionRangeForJoystickAxis(device, MotionEvent.AXIS_X) != null &&
                getMotionRangeForJoystickAxis(device, MotionEvent.AXIS_Y) != null;
    }

    private static boolean hasGamepadButtons(InputDevice device) {
        return (device.getSources() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
    }

    public static boolean isGameControllerDevice(InputDevice device) {
        if (device == null) {
            return true;
        }

        if (hasJoystickAxes(device) || hasGamepadButtons(device)) {
            // Has real joystick axes or gamepad buttons
            return true;
        }

        // Otherwise, we'll try anything that claims to be a non-alphabetic keyboard
        return device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    public static short getAttachedControllerMask(Context context) {
        int count = 0;
        short mask = 0;

        // Count all input devices that are gamepads
        InputManager im = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
        for (int id : im.getInputDeviceIds()) {
            InputDevice dev = im.getInputDevice(id);
            if (dev == null) {
                continue;
            }

            if (hasJoystickAxes(dev)) {
                LimeLog.info("Counting InputDevice: "+dev.getName());
                mask |= 1 << count++;
            }
        }

        // Count all USB devices that match our drivers
        if (PreferenceConfiguration.readPreferences(context).usbDriver) {
            UsbManager usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            if (usbManager != null) {
                for (UsbDevice dev : usbManager.getDeviceList().values()) {
                    // We explicitly check not to claim devices that appear as InputDevices
                    // otherwise we will double count them.
                    if (UsbDriverService.shouldClaimDevice(dev, false) &&
                            !UsbDriverService.isRecognizedInputDevice(dev)) {
                        LimeLog.info("Counting UsbDevice: "+dev.getDeviceName());
                        mask |= 1 << count++;
                    }
                }
            }
        }

        LimeLog.info("Enumerated "+count+" gamepads");
        return mask;
    }

    private void releaseControllerNumber(GenericControllerContext context) {
        // If we reserved a controller number, remove that reservation
        if (context.reservedControllerNumber) {
            LimeLog.info("Controller number "+context.controllerNumber+" is now available");
            currentControllers &= ~(1 << context.controllerNumber);
        }

        // If this device sent data as a gamepad, zero the values before removing.
        // We must do this after clearing the currentControllers entry so this
        // causes the device to be removed on the server PC.
        if (context.assignedControllerNumber) {
            conn.sendControllerInput(context.controllerNumber, getActiveControllerMask(),
                    (short) 0,
                    (byte) 0, (byte) 0,
                    (short) 0, (short) 0,
                    (short) 0, (short) 0);
        }
    }

    private boolean isAssociatedJoystick(InputDevice originalDevice, InputDevice possibleAssociatedJoystick) {
        if (possibleAssociatedJoystick == null) {
            return false;
        }

        // This can't be an associated joystick if it's not a joystick
        if ((possibleAssociatedJoystick.getSources() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) {
            return false;
        }

        // Make sure the device names *don't* match in order to prevent us from accidentally matching
        // on another of the exact same device.
        if (possibleAssociatedJoystick.getName().equals(originalDevice.getName())) {
            return false;
        }

        // Make sure the descriptor matches. This can match in cases where two of the exact same
        // input device are connected, so we perform the name check to exclude that case.
        if (!possibleAssociatedJoystick.getDescriptor().equals(originalDevice.getDescriptor())) {
            return false;
        }

        return true;
    }

    // Called before sending input but after we've determined that this
    // is definitely a controller (not a keyboard, mouse, or something else)
    private void assignControllerNumberIfNeeded(GenericControllerContext context) {
        if (context.assignedControllerNumber) {
            return;
        }

        if (context instanceof InputDeviceContext) {
            InputDeviceContext devContext = (InputDeviceContext) context;

            if (context instanceof UsbDeviceContext) {
                if (prefConfig.multiController) {
                    LimeLog.info("Reserving the next available controller number for USB device");
                    for (short i = 0; i < MAX_GAMEPADS; i++) {
                        if ((currentControllers & (1 << i)) == 0) {
                            // Found an unused controller value
                            currentControllers |= (1 << i);

                            // Take this value out of the initial gamepad set
                            initialControllers &= ~(1 << i);

                            context.controllerNumber = i;
                            context.reservedControllerNumber = true;
                            break;
                        }
                    }
                }
                else {
                    LimeLog.info("Not reserving a controller number");
                    context.controllerNumber = 0;
                }
            } else {

                LimeLog.info(devContext.name+" ("+context.id+") needs a controller number assigned");
                if (!devContext.external) {
                    LimeLog.info("Built-in buttons hardcoded as controller 0");
                    context.controllerNumber = 0;
                }
                else if (prefConfig.multiController && devContext.hasJoystickAxes) {
                    LimeLog.info("Reserving the next available controller number");
                    for (short i = 0; i < MAX_GAMEPADS; i++) {
                        if ((currentControllers & (1 << i)) == 0) {
                            // Found an unused controller value
                            currentControllers |= (1 << i);

                            // Take this value out of the initial gamepad set
                            initialControllers &= ~(1 << i);

                            context.controllerNumber = i;
                            context.reservedControllerNumber = true;
                            break;
                        }
                    }
                }
                else if (!devContext.hasJoystickAxes) {
                    // If this device doesn't have joystick axes, it may be an input device associated
                    // with another joystick (like a PS4 touchpad). We'll propagate that joystick's
                    // controller number to this associated device.

                    context.controllerNumber = 0;

                    // For the DS4 case, the associated joystick is the next device after the touchpad.
                    // We'll try the opposite case too, just to be a little future-proof.
                    InputDevice associatedDevice = InputDevice.getDevice(devContext.id + 1);
                    if (!isAssociatedJoystick(devContext.inputDevice, associatedDevice)) {
                        associatedDevice = InputDevice.getDevice(devContext.id - 1);
                        if (!isAssociatedJoystick(devContext.inputDevice, associatedDevice)) {
                            LimeLog.info("No associated joystick device found");
                            associatedDevice = null;
                        }
                    }

                    if (associatedDevice != null) {
                        InputDeviceContext associatedDeviceContext = inputDeviceContexts.get(associatedDevice.getId());

                        // Create a new context for the associated device if one doesn't exist
                        if (associatedDeviceContext == null) {
                            associatedDeviceContext = createInputDeviceContextForDevice(associatedDevice);
                            inputDeviceContexts.put(associatedDevice.getId(), associatedDeviceContext);
                        }

                        // Assign a controller number for the associated device if one isn't assigned
                        if (!associatedDeviceContext.assignedControllerNumber) {
                            assignControllerNumberIfNeeded(associatedDeviceContext);
                        }

                        // Propagate the associated controller number
                        context.controllerNumber = associatedDeviceContext.controllerNumber;

                        LimeLog.info("Propagated controller number from "+associatedDeviceContext.name);
                    }
                }
                else {
                    LimeLog.info("Not reserving a controller number");
                    context.controllerNumber = 0;
                }
            }
        }

        LimeLog.info("Assigned as controller "+context.controllerNumber);
        context.assignedControllerNumber = true;

        // Report attributes of this new controller to the host
        context.sendControllerArrival();
    }

    private UsbDeviceContext createUsbDeviceContextForDevice(AbstractController device) {
        UsbDeviceContext context = new UsbDeviceContext();

        context.id = device.getControllerId();
        context.device = device;
        context.name = device.getName() != null ? device.getName() : "USB gamepad";
        context.external = true;

        context.vendorId = device.getVendorId();
        context.productId = device.getProductId();

        context.leftStickDeadzoneRadius = (float) stickDeadzone;
        context.rightStickDeadzoneRadius = (float) stickDeadzone;
        context.triggerDeadzone = 0.13f;

        return context;
    }

    private static boolean hasButtonUnderTouchpad(InputDevice dev, byte type) {
        // It has to have a touchpad to have a button under it
        if ((dev.getSources() & InputDevice.SOURCE_TOUCHPAD) != InputDevice.SOURCE_TOUCHPAD) {
            return false;
        }

        // We can't use the platform API, so we'll have to just guess based on the gamepad type.
        // If this is a PlayStation controller with a touchpad, we know it has a clickpad.
        return type == MoonBridge.LI_CTYPE_PS;
    }

    private static boolean isExternal(InputDevice dev) {
        // The ASUS Tinker Board inaccurately reports Bluetooth gamepads as internal,
        // causing shouldIgnoreBack() to believe it should pass through back as a
        // navigation event for any attached gamepads.
        if (Build.MODEL.equals("Tinker Board")) {
            return true;
        }

        String deviceName = dev.getName();
        if (deviceName.contains("gpio") || // This is the back button on Shield portable consoles
                deviceName.contains("joy_key") || // These are the gamepad buttons on the Archos Gamepad 2
                deviceName.contains("keypad") || // These are gamepad buttons on the XPERIA Play
                deviceName.equalsIgnoreCase("NVIDIA Corporation NVIDIA Controller v01.01") || // Gamepad on Shield Portable
                deviceName.equalsIgnoreCase("NVIDIA Corporation NVIDIA Controller v01.02") || // Gamepad on Shield Portable (?)
                deviceName.equalsIgnoreCase("GR0006") // Gamepad on Logitech G Cloud
        )
        {
            LimeLog.info(dev.getName()+" is internal by hardcoded mapping");
            return false;
        }

        // Landroid/view/InputDevice;->isExternal()Z is officially public on Android Q
        return dev.isExternal();
    }

    private boolean shouldIgnoreBack(InputDevice dev) {
        String devName = dev.getName();

        // The Serval has a Select button but the framework doesn't
        // know about that because it uses a non-standard scancode.
        if (devName.contains("Razer Serval")) {
            return true;
        }

        // Classify this device as a remote by name if it has no joystick axes
        if (!hasJoystickAxes(dev) && devName.toLowerCase().contains("remote")) {
            return true;
        }

        // TCL firmware can expose an internal "virtual-search" gamepad alongside its IR receiver.
        // Keep the receiver's Back key for navigation even when that gamepad has no Select key.
        if (devName.equals("MTK Smart TV IR Receiver") &&
                !hasJoystickAxes(dev) && !hasGamepadButtons(dev)) {
            return true;
        }

        // Otherwise, dynamically try to determine whether we should allow this
        // back button to function for navigation.
        //
        // First, check if this is an internal device we're being called on.
        if (!isExternal(dev)) {
            InputManager im = (InputManager) activityContext.getSystemService(Context.INPUT_SERVICE);

            boolean foundInternalGamepad = false;
            boolean foundInternalSelect = false;
            for (int id : im.getInputDeviceIds()) {
                InputDevice currentDev = im.getInputDevice(id);

                // Ignore external devices
                if (currentDev == null || isExternal(currentDev)) {
                    continue;
                }

                // Note that we are explicitly NOT excluding the current device we're examining here,
                // since the other gamepad buttons may be on our current device and that's fine.
                if (currentDev.hasKeys(KeyEvent.KEYCODE_BUTTON_SELECT)[0]) {
                    foundInternalSelect = true;
                }

                // We don't check KEYCODE_BUTTON_A here, since the Shield Android TV has a
                // virtual mouse device that claims to have KEYCODE_BUTTON_A. Instead, we rely
                // on the SOURCE_GAMEPAD flag to be set on gamepad devices.
                if (hasGamepadButtons(currentDev)) {
                    foundInternalGamepad = true;
                }
            }

            // Allow the back button to function for navigation if we either:
            // a) have no internal gamepad (most phones)
            // b) have an internal gamepad but also have an internal select button (GPD XD)
            // but not:
            // c) have an internal gamepad but no internal select button (NVIDIA SHIELD Portable)
            return !foundInternalGamepad || foundInternalSelect;
        }
        else {
            // For external devices, we want to pass through the back button if the device
            // has no gamepad axes or gamepad buttons.
            return !hasJoystickAxes(dev) && !hasGamepadButtons(dev);
        }
    }

    private InputDeviceContext createInputDeviceContextForDevice(InputDevice dev) {
        InputDeviceContext context = new InputDeviceContext();
        String devName = dev.getName();

        LimeLog.info("Creating controller context for device: "+devName);
        LimeLog.info("Vendor ID: " + dev.getVendorId());
        LimeLog.info("Product ID: "+dev.getProductId());
        LimeLog.debug(dev.toString());

        context.inputDevice = dev;
        context.name = devName;
        context.id = dev.getId();
        context.external = isExternal(dev);

        context.vendorId = dev.getVendorId();
        context.productId = dev.getProductId();

        // These aren't always present in the Android key layout files, so they won't show up
        // in our normal InputDevice.hasKeys() probing.
        context.hasPaddles = MoonBridge.guessControllerHasPaddles(context.vendorId, context.productId);
        context.hasShare = MoonBridge.guessControllerHasShareButton(context.vendorId, context.productId);

        // Rumble never goes through the Android input stack here: InputDevice vibrators run on system_server's
        // InputReader thread, which has a crashing data race on TCL's Android 14 firmware. A Bluetooth pad with a
        // known report format rumbles through the Bluetooth stack (BluetoothHidRumble), a gamepad on USB is driven
        // by Moonlight's own USB driver, anything else stays silent.
        if (btHidRumble != null && context.external) {
            BluetoothHidRumble.ReportFormat format = prefConfig.enableRumble ?
                    BluetoothHidRumble.reportFormatFor(context.vendorId, context.productId) : null;
            // The Bluetooth device also gives the gamepad card its name from the TV's Bluetooth settings
            BluetoothDevice btDevice = format != null || prefConfig.enableBatteryReport || notices != null || snoopReader != null
                    ? btHidRumble.resolve(dev) : null;
            if (btDevice != null) {
                context.btDevice = btDevice;
                if (format != null) {
                    context.btReport = format;
                }
                // Charge of a Bluetooth pad: the kernel exposes no battery for HID devices here, so a LE pad is asked
                // through the standard GATT Battery Service; a classic-Bluetooth Xbox pad through its HID report 0x04
                if (prefConfig.enableBatteryReport && btDevice.getType() != BluetoothDevice.DEVICE_TYPE_CLASSIC) {
                    context.btBattery = new BluetoothGattBattery(activityContext, btDevice, btBatteryListener);
                }
            }
            else if (format != null) {
                LimeLog.info("Bluetooth HID rumble: no Bluetooth device for " + devName + " (" + btHidRumble.lastResolveMethod() + ")");
            }
        }
        LimeLog.info("Rumble path for " + devName + ": " + (context.usesBtHid() ? "bluetooth-hid" : "none"));

        // On Android 12, we can try to use the InputDevice's sensors. This may not work if the
        // Linux kernel version doesn't have motion sensor support, which is common for third-party
        // gamepads.
        //
        // Android 12 has a bug that causes InputDeviceSensorManager to cause a NPE on a background
        // thread due to bad error checking in InputListener callbacks. InputDeviceSensorManager is
        // created upon the first call to InputDevice.getSensorManager(), so we avoid calling this
        // on Android 12 unless we have a gamepad that could plausibly have motion sensors.
        // https://cs.android.com/android/_/android/platform/frameworks/base/+/8970010a5e9f3dc5c069f56b4147552accfcbbeb
        if (prefConfig.gamepadMotionSensors) {
            if (dev.getSensorManager().getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null || dev.getSensorManager().getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) {
                context.sensorManager = dev.getSensorManager();
            }
        }

        // The pad's own reports from the Bluetooth packet log carry what the kernel's HID driver leaves out.
        // Its 2.4G dongle has the same USB IDs, so the pad must be a Bluetooth one.
        if (snoopReader != null && context.external && context.btDevice != null
                && EightBitDoReport.isSupportedPad(context.vendorId, context.productId)) {
            context.rawReports = true;
            rawReportPads.add(context);
        }

        // Check if this device has a usable RGB LED and cache that result
        for (Light light : dev.getLightsManager().getLights()) {
            if (light.hasRgbControl()) {
                context.hasRgbLed = true;
                break;
            }
        }

        // Detect if the gamepad has Mode and Select buttons according to the Android key layouts.
        // We do this first because other codepaths below may override these defaults.
        boolean[] buttons = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK, 0);
        context.hasMode = buttons[0];
        context.hasSelect = buttons[1] || buttons[2];

        context.touchpadXRange = dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD);
        context.touchpadYRange = dev.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD);
        context.touchpadPressureRange = dev.getMotionRange(MotionEvent.AXIS_PRESSURE, InputDevice.SOURCE_TOUCHPAD);

        context.leftStickXAxis = MotionEvent.AXIS_X;
        context.leftStickYAxis = MotionEvent.AXIS_Y;
        if (getMotionRangeForJoystickAxis(dev, context.leftStickXAxis) != null &&
                getMotionRangeForJoystickAxis(dev, context.leftStickYAxis) != null) {
            // This is a gamepad
            context.hasJoystickAxes = true;
        }

        // This is hack to deal with the Nvidia Shield's modifications that causes the DS4 clickpad
        // to work as a duplicate Select button instead of a unique button we can handle separately.
        context.isDualShockStandaloneTouchpad =
                context.vendorId == 0x054c && // Sony
                devName.endsWith(" Touchpad") &&
                dev.getSources() == (InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_MOUSE);

        InputDevice.MotionRange leftTriggerRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_LTRIGGER);
        InputDevice.MotionRange rightTriggerRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RTRIGGER);
        InputDevice.MotionRange brakeRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_BRAKE);
        InputDevice.MotionRange gasRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_GAS);
        InputDevice.MotionRange throttleRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_THROTTLE);
        if (leftTriggerRange != null && rightTriggerRange != null)
        {
            // Some controllers use LTRIGGER and RTRIGGER (like Ouya)
            context.leftTriggerAxis = MotionEvent.AXIS_LTRIGGER;
            context.rightTriggerAxis = MotionEvent.AXIS_RTRIGGER;
        }
        else if (brakeRange != null && gasRange != null)
        {
            // Others use GAS and BRAKE (like Moga)
            context.leftTriggerAxis = MotionEvent.AXIS_BRAKE;
            context.rightTriggerAxis = MotionEvent.AXIS_GAS;
        }
        else if (brakeRange != null && throttleRange != null)
        {
            // Others use THROTTLE and BRAKE (like Xiaomi)
            context.leftTriggerAxis = MotionEvent.AXIS_BRAKE;
            context.rightTriggerAxis = MotionEvent.AXIS_THROTTLE;
        }
        else
        {
            InputDevice.MotionRange rxRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RX);
            InputDevice.MotionRange ryRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RY);
            if (rxRange != null && ryRange != null && devName != null) {
                if (dev.getVendorId() == 0x054c) { // Sony
                    if (dev.hasKeys(KeyEvent.KEYCODE_BUTTON_C)[0]) {
                        LimeLog.info("Detected non-standard DualShock 4 mapping");
                        context.isNonStandardDualShock4 = true;
                    } else {
                        LimeLog.info("Detected DualShock 4 (Linux standard mapping)");
                        context.usesLinuxGamepadStandardFaceButtons = true;
                    }
                }

                if (context.isNonStandardDualShock4) {
                    // The old DS4 driver uses RX and RY for triggers
                    context.leftTriggerAxis = MotionEvent.AXIS_RX;
                    context.rightTriggerAxis = MotionEvent.AXIS_RY;

                    // DS4 has Select and Mode buttons (possibly mapped non-standard)
                    context.hasSelect = true;
                    context.hasMode = true;
                }
                else {
                    // If it's not a non-standard DS4 controller, it's probably an Xbox controller or
                    // other sane controller that uses RX and RY for right stick and Z and RZ for triggers.
                    context.rightStickXAxis = MotionEvent.AXIS_RX;
                    context.rightStickYAxis = MotionEvent.AXIS_RY;

                    // While it's likely that Z and RZ are triggers, we may have digital trigger buttons
                    // instead. We must check that we actually have Z and RZ axes before assigning them.
                    if (getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_Z) != null &&
                            getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RZ) != null) {
                        context.leftTriggerAxis = MotionEvent.AXIS_Z;
                        context.rightTriggerAxis = MotionEvent.AXIS_RZ;
                    }
                }

                // Triggers always idle negative on axes that are centered at zero
                context.triggersIdleNegative = true;
            }
        }

        if (context.rightStickXAxis == -1 && context.rightStickYAxis == -1) {
            InputDevice.MotionRange zRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_Z);
            InputDevice.MotionRange rzRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RZ);

            // Most other controllers use Z and RZ for the right stick
            if (zRange != null && rzRange != null) {
                context.rightStickXAxis = MotionEvent.AXIS_Z;
                context.rightStickYAxis = MotionEvent.AXIS_RZ;
            }
            else {
                InputDevice.MotionRange rxRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RX);
                InputDevice.MotionRange ryRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_RY);

                // Try RX and RY now
                if (rxRange != null && ryRange != null) {
                    context.rightStickXAxis = MotionEvent.AXIS_RX;
                    context.rightStickYAxis = MotionEvent.AXIS_RY;
                }
            }
        }

        // Some devices have "hats" for d-pads
        InputDevice.MotionRange hatXRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_HAT_X);
        InputDevice.MotionRange hatYRange = getMotionRangeForJoystickAxis(dev, MotionEvent.AXIS_HAT_Y);
        if (hatXRange != null && hatYRange != null) {
            context.hatXAxis = MotionEvent.AXIS_HAT_X;
            context.hatYAxis = MotionEvent.AXIS_HAT_Y;
        }

        if (context.leftStickXAxis != -1 && context.leftStickYAxis != -1) {
            context.leftStickDeadzoneRadius = (float) stickDeadzone;
        }

        if (context.rightStickXAxis != -1 && context.rightStickYAxis != -1) {
            context.rightStickDeadzoneRadius = (float) stickDeadzone;
        }

        if (context.leftTriggerAxis != -1 && context.rightTriggerAxis != -1) {
            InputDevice.MotionRange ltRange = getMotionRangeForJoystickAxis(dev, context.leftTriggerAxis);
            InputDevice.MotionRange rtRange = getMotionRangeForJoystickAxis(dev, context.rightTriggerAxis);

            // It's important to have a valid deadzone so controller packet batching works properly
            context.triggerDeadzone = Math.max(Math.abs(ltRange.getFlat()), Math.abs(rtRange.getFlat()));

            // For triggers without (valid) deadzones, we'll use 13% (around XInput's default)
            if (context.triggerDeadzone < 0.13f ||
                context.triggerDeadzone > 0.30f)
            {
                context.triggerDeadzone = 0.13f;
            }
        }

        // The ADT-1 controller needs a similar fixup to the ASUS Gamepad
        if (dev.getVendorId() == 0x18d1 && dev.getProductId() == 0x2c40) {
            context.backIsStart = true;
            context.modeIsSelect = true;
            context.triggerDeadzone = 0.30f;
            context.hasSelect = true;
            context.hasMode = false;
        }

        context.ignoreBack = shouldIgnoreBack(dev);

        if (devName != null) {
            // For the Nexus Player (and probably other ATV devices), we should
            // use the back button as start since it doesn't have a start/menu button
            // on the controller
            if (devName.contains("ASUS Gamepad")) {
                boolean[] hasStartKey = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU, 0);
                if (!hasStartKey[0] && !hasStartKey[1]) {
                    context.backIsStart = true;
                    context.modeIsSelect = true;
                    context.hasSelect = true;
                    context.hasMode = false;
                }

                // The ASUS Gamepad has triggers that sit far forward and are prone to false presses
                // so we increase the deadzone on them to minimize this
                context.triggerDeadzone = 0.30f;
            }
            // SHIELD controllers will use small stick deadzones
            else if (devName.contains("SHIELD") || devName.contains("NVIDIA Controller")) {
                // The big Nvidia button on the Shield controllers acts like a Search button. It
                // summons the Google Assistant on the Shield TV. On my Pixel 4, it seems to do
                // nothing, so we can hijack it to act like a mode button.
                if (devName.contains("NVIDIA Controller v01.03") || devName.contains("NVIDIA Controller v01.04")) {
                    context.searchIsMode = true;
                    context.hasMode = true;
                }
            }
            // The Serval has a couple of unknown buttons that are start and select. It also has
            // a back button which we want to ignore since there's already a select button.
            else if (devName.contains("Razer Serval")) {
                context.isServal = true;

                // Serval has Select and Mode buttons (possibly mapped non-standard)
                context.hasMode = true;
                context.hasSelect = true;
            }
            // The Xbox One S Bluetooth controller has some mappings that need fixing up.
            // However, Microsoft released a firmware update with no change to VID/PID
            // or device name that fixed the mappings for Android. Since there's
            // no good way to detect this, we'll use the presence of GAS/BRAKE axes
            // that were added in the latest firmware. If those are present, the only
            // required fixup is ignoring the select button.
            else if (devName.equals("Xbox Wireless Controller")) {
                if (gasRange == null) {
                    context.isNonStandardXboxBtController = true;

                    // Xbox One S has Select and Mode buttons (possibly mapped non-standard)
                    context.hasMode = true;
                    context.hasSelect = true;
                }
            }
        }

        // Thrustmaster Score A gamepad home button reports directly to android as
        // KEY_HOMEPAGE event on another event channel
        if (dev.getVendorId() == 0x044f && dev.getProductId() == 0xb328) {
            context.hasMode = false;
        }

        LimeLog.info("Analog stick deadzone: "+context.leftStickDeadzoneRadius+" "+context.rightStickDeadzoneRadius);
        LimeLog.info("Trigger deadzone: "+context.triggerDeadzone);

        return context;
    }

    private InputDeviceContext getContextForEvent(InputEvent event) {
        // Don't return a context if we're stopped
        if (stopped) {
            return null;
        }
        else if (event.getDeviceId() == 0) {
            // Unknown devices use the default context
            return defaultContext;
        }
        else if (event.getDevice() == null) {
            // During device removal, sometimes we can get events after the
            // input device has been destroyed. In this case we'll see a
            // != 0 device ID but no device attached.
            return null;
        }

        // Return the existing context if it exists
        InputDeviceContext context = inputDeviceContexts.get(event.getDeviceId());
        if (context != null) {
            return context;
        }

        // Otherwise create a new context
        context = createInputDeviceContextForDevice(event.getDevice());
        inputDeviceContexts.put(event.getDeviceId(), context);

        return context;
    }

    private byte maxByMagnitude(byte a, byte b) {
        int absA = Math.abs(a);
        int absB = Math.abs(b);
        if (absA > absB) {
            return a;
        }
        else {
            return b;
        }
    }

    private short maxByMagnitude(short a, short b) {
        int absA = Math.abs(a);
        int absB = Math.abs(b);
        if (absA > absB) {
            return a;
        }
        else {
            return b;
        }
    }

    private short getActiveControllerMask() {
        if (prefConfig.multiController) {
            return (short)(currentControllers | initialControllers);
        }
        else {
            // Only Player 1 is active with multi-controller disabled
            return 1;
        }
    }

    private static boolean areBatteryCapacitiesEqual(float first, float second) {
        // With no NaNs involved, it is a simple equality comparison.
        if (!Float.isNaN(first) && !Float.isNaN(second)) {
            return first == second;
        }
        else {
            // If we have a NaN in one or both positions, compare NaN-ness instead.
            // Equality comparisons will always return false for NaN.
            return Float.isNaN(first) == Float.isNaN(second);
        }
    }

    // This must not be called on the main thread due to risk of ANRs!
    private void sendControllerBatteryPacket(InputDeviceContext context) {
        int currentBatteryStatus = BatteryState.STATUS_FULL;
        float currentBatteryCapacity = 0;

        boolean batteryPresent = false;

        // Use the BatteryState object introduced in Android S, if it's available and present.
        BatteryState batteryState = context.inputDevice.getBatteryState();
        batteryPresent = batteryState.isPresent();
        if (batteryPresent) {
            currentBatteryStatus = batteryState.getStatus();
            currentBatteryCapacity = batteryState.getCapacity();
        }

        if (!batteryPresent) {
            // No battery from the kernel (this TV exposes none for HID devices): a Bluetooth pad is asked directly,
            // the answer arrives in onBtBatteryLevel() (GATT) or onBtHidReport() (HID report)
            if (context.rawBatteryStatus >= 0) {
                reportRawBattery(context);
            }
            else if (context.btBattery != null) {
                context.btBattery.refresh();
            }
            else if (btHidRumble != null && btHidRumble.isReady() && context.btDevice != null
                    && context.btDevice.getType() == BluetoothDevice.DEVICE_TYPE_CLASSIC
                    && BluetoothHidRumble.reportFormatFor(context.vendorId, context.productId) == BluetoothHidRumble.XBOX_03) {
                btHidRumble.requestInputReport(context.btDevice, BluetoothHidRumble.XBOX_BATTERY_REPORT_ID);
            }
            return;
        }

        if (currentBatteryStatus != context.lastReportedBatteryStatus ||
                !areBatteryCapacitiesEqual(currentBatteryCapacity, context.lastReportedBatteryCapacity)) {
            byte state;
            byte percentage;

            switch (currentBatteryStatus) {
                case BatteryState.STATUS_UNKNOWN:
                    state = MoonBridge.LI_BATTERY_STATE_UNKNOWN;
                    break;

                case BatteryState.STATUS_CHARGING:
                    state = MoonBridge.LI_BATTERY_STATE_CHARGING;
                    break;

                case BatteryState.STATUS_DISCHARGING:
                    state = MoonBridge.LI_BATTERY_STATE_DISCHARGING;
                    break;

                case BatteryState.STATUS_NOT_CHARGING:
                    state = MoonBridge.LI_BATTERY_STATE_NOT_CHARGING;
                    break;

                case BatteryState.STATUS_FULL:
                    state = MoonBridge.LI_BATTERY_STATE_FULL;
                    break;

                default:
                    return;
            }

            if (Float.isNaN(currentBatteryCapacity)) {
                percentage = MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN;
            }
            else {
                percentage = (byte)(currentBatteryCapacity * 100);
            }

            onBatteryReading(context, state, percentage, true);
            if (!context.assignedControllerNumber) {
                // Read for the card only: the host does not know this pad yet
                return;
            }

            conn.sendControllerBatteryEvent((byte)context.controllerNumber, state, percentage);

            context.lastReportedBatteryStatus = currentBatteryStatus;
            context.lastReportedBatteryCapacity = currentBatteryCapacity;
        }
    }

    // Reply to requestInputReport(): runs on the main thread, so hop to the background thread that
    // owns the battery state and the connection calls
    private void onBtHidReport(final BluetoothDevice device, final byte[] report) {
        if (stopped) {
            return;
        }
        backgroundThreadHandler.post(() -> {
            for (int i = 0; i < inputDeviceContexts.size(); i++) {
                InputDeviceContext ctx = inputDeviceContexts.valueAt(i);
                if (ctx.btDevice == null || !device.getAddress().equals(ctx.btDevice.getAddress())) {
                    continue;
                }
                BluetoothHidRumble.BatteryInfo battery = BluetoothHidRumble.reportFormatFor(ctx.vendorId, ctx.productId) == BluetoothHidRumble.XBOX_03
                        ? BluetoothHidRumble.parseXboxBattery(report) : null;
                if (battery != null) {
                    reportBtBattery(ctx, "HID report " + battery, battery.state, battery.percentage, true);
                }
                break;
            }
        });
    }

    // Reader thread. Which pad sends over this link: by address when the link came up while the reader listened,
    // otherwise the one pad of that kind that has no link yet.
    private InputDeviceContext bindRawReportLink(int aclHandle) {
        long now = SystemClock.uptimeMillis();
        if (now - rawReportBindTriedAtMs < 500) {
            return null;
        }
        rawReportBindTriedAtMs = now;
        rawReportLinks.remove(aclHandle);

        String address = snoopReader.addressOf(aclHandle);
        InputDeviceContext match = null;
        int candidates = 0;
        for (InputDeviceContext pad : rawReportPads) {
            BluetoothDevice device = pad.btDevice;
            if (address != null && device != null) {
                if (address.equalsIgnoreCase(device.getAddress())) {
                    match = pad;
                    candidates = 1;
                    break;
                }
            }
            else if (rawReportLinks.indexOfValue(pad) < 0) {
                match = pad;
                candidates++;
            }
        }
        if (candidates != 1) {
            return null;
        }
        rawReportLinks.put(aclHandle, match);
        LimeLog.info("Raw reports of " + match.name + " on Bluetooth link " + Integer.toHexString(aclHandle)
                + (address != null ? " (" + address + ")" : ""));
        return match;
    }

    // Reader thread, some 200 times a second per pad
    private void onRawPadReport(InputDeviceContext pad, byte[] buffer, int offset) {
        int status = EightBitDoReport.batteryStatus(buffer, offset);
        if (status != pad.rawBatteryStatus) {
            pad.rawBatteryStatus = status;
            backgroundThreadHandler.post(() -> reportRawBattery(pad));
        }
        if (!pad.assignedControllerNumber) {
            return;
        }
        long now = System.nanoTime();
        short accelRate = pad.accelReportRateHz;
        if (accelRate > 0 && now >= pad.rawAccelDueNs) {
            pad.rawAccelDueNs = nextMotionDue(pad.rawAccelDueNs, now, accelRate);
            EightBitDoReport.accel(buffer, offset, rawMotion);
            conn.sendControllerMotionEvent((byte) pad.controllerNumber, MoonBridge.LI_MOTION_TYPE_ACCEL,
                    rawMotion[0], rawMotion[1], rawMotion[2]);
        }
        short gyroRate = pad.gyroReportRateHz;
        if (gyroRate > 0 && now >= pad.rawGyroDueNs) {
            pad.rawGyroDueNs = nextMotionDue(pad.rawGyroDueNs, now, gyroRate);
            EightBitDoReport.gyro(buffer, offset, rawMotion);
            conn.sendControllerMotionEvent((byte) pad.controllerNumber, MoonBridge.LI_MOTION_TYPE_GYRO,
                    rawMotion[0], rawMotion[1], rawMotion[2]);
        }
    }

    // Due times step by the host's period, not from the last send: the pad reports every ~7.5 ms, and a minimum
    // gap of one period after each send let only every second report through (66 Hz for an asked 100 Hz).
    // After a pause the next report goes out at once, one per report, never a burst.
    private static long nextMotionDue(long due, long now, short rateHz) {
        return Math.max(due + 1_000_000_000L / rateHz, now);
    }

    // Background thread. The charge the pad last sent in its own report
    private void reportRawBattery(InputDeviceContext pad) {
        int status = pad.rawBatteryStatus;
        int percent = status < 0 ? -1 : EightBitDoReport.batteryPercent(status);
        if (percent < 0 || stopped) {
            return;
        }
        if (!EightBitDoReport.batteryTrusted(android.preference.PreferenceManager.getDefaultSharedPreferences(activityContext), status)) {
            if (!pad.rawBatteryDistrustLogged) {
                pad.rawBatteryDistrustLogged = true;
                LimeLog.info("Battery over Bluetooth for " + pad.name + ": the pad says 100% and has never said anything else, not shown");
            }
            return;
        }
        reportBtBattery(pad, "input report " + percent + "%", EightBitDoReport.batteryState(status), (byte) percent, true);
    }

    // Battery Level from the pad's GATT Battery Service: a bare percentage, the service says nothing about
    // charging, so the pad is reported as discharging at that level
    private void onBtBatteryLevel(final BluetoothDevice device, final int percent) {
        if (stopped) {
            return;
        }
        backgroundThreadHandler.post(() -> {
            for (int i = 0; i < inputDeviceContexts.size(); i++) {
                InputDeviceContext ctx = inputDeviceContexts.valueAt(i);
                if (ctx.btDevice == null || !device.getAddress().equals(ctx.btDevice.getAddress())) {
                    continue;
                }
                reportBtBattery(ctx, "GATT Battery Level " + percent + "%", MoonBridge.LI_BATTERY_STATE_DISCHARGING, (byte) percent, false);
                break;
            }
        });
    }

    // The pad's plug-in counter grew (BluetoothGattBattery): the cable is in. The pad never says when it comes
    // out again, so the state stays "charging" until the level falls (inferChargingState).
    private void onBtChargerConnected(final BluetoothDevice device) {
        if (stopped) {
            return;
        }
        backgroundThreadHandler.post(() -> {
            for (int i = 0; i < inputDeviceContexts.size(); i++) {
                InputDeviceContext ctx = inputDeviceContexts.valueAt(i);
                if (ctx.btDevice == null || !device.getAddress().equals(ctx.btDevice.getAddress())) {
                    continue;
                }
                LimeLog.info("Charger plugged into " + ctx.name + " at " + ctx.batteryPercent + "%");
                ctx.chargingByLevel = true;
                ctx.chargeCeilingPercent = Math.max(ctx.chargeCeilingPercent, ctx.batteryPercent);
                ctx.chargerCardDue = true;
                int percent = ctx.batteryPercent;
                byte percentage = percent < 0 ? MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN : (byte) percent;
                byte state = percent >= 100 ? MoonBridge.LI_BATTERY_STATE_FULL : MoonBridge.LI_BATTERY_STATE_CHARGING;
                if (ctx.assignedControllerNumber) {
                    conn.sendControllerBatteryEvent((byte) ctx.controllerNumber, state, percentage);
                    ctx.lastReportedBatteryStatus = state;
                    ctx.lastReportedBatteryCapacity = percent < 0 ? Float.NaN : percent / 100f;
                }
                onBatteryReading(ctx, state, percentage, true);
                break;
            }
        });
    }

    // Every pad's charge read again now, the value logged whatever it is (the debug broadcast). Any thread.
    private void refreshAllBatteries() {
        if (stopped) {
            return;
        }
        mainThreadHandler.post(() -> {
            for (int i = 0; i < inputDeviceContexts.size(); i++) {
                InputDeviceContext ctx = inputDeviceContexts.valueAt(i);
                ctx.logNextBattery = true;
                LimeLog.info("Battery re-read requested for " + ctx.name + " (last " + ctx.batteryPercent + "%)");
                backgroundThreadHandler.post(() -> sendControllerBatteryPacket(ctx));
            }
        });
    }

    // Background thread only (shares lastReportedBattery* with sendControllerBatteryPacket)
    // stateKnown: the pad says itself whether it is charging (HID report), nothing to infer from the level
    private void reportBtBattery(InputDeviceContext ctx, String source, byte state, byte percentage, boolean stateKnown) {
        if (stopped) {
            return;
        }
        float capacity = percentage == MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN ? Float.NaN : (percentage & 0xFF) / 100f;
        boolean settled = settledReading(ctx, percentage);
        if (settled && stateKnown) {
            boolean charging = state == MoonBridge.LI_BATTERY_STATE_CHARGING || state == MoonBridge.LI_BATTERY_STATE_FULL;
            if (charging && !ctx.chargingByLevel) {
                ctx.chargerCardDue = true;
            }
            ctx.chargingByLevel = charging;
            ctx.chargeFloorPercent = ctx.chargeCeilingPercent = -1;
        }
        else if (settled) {
            state = inferChargingState(ctx, state, percentage);
        }
        if (!ctx.btBatteryLogged || ctx.logNextBattery || state != ctx.lastBtBatteryState || !areBatteryCapacitiesEqual(capacity, ctx.lastBtBatteryCapacity)) {
            ctx.logNextBattery = false;
            LimeLog.info("Battery over Bluetooth for " + ctx.name + ": " + source
                    + (state == MoonBridge.LI_BATTERY_STATE_CHARGING ? " (charging)" : state == MoonBridge.LI_BATTERY_STATE_FULL ? " (full)" : "")
                    + (settled ? "" : " (provisional)"));
            ctx.btBatteryLogged = true;
            ctx.lastBtBatteryState = state;
            ctx.lastBtBatteryCapacity = capacity;
        }
        onBatteryReading(ctx, state, percentage, settled);
        if (!ctx.assignedControllerNumber) {
            // Read for the card only: the host does not know this pad yet
            return;
        }
        if (state != ctx.lastReportedBatteryStatus || !areBatteryCapacitiesEqual(capacity, ctx.lastReportedBatteryCapacity)) {
            conn.sendControllerBatteryEvent((byte) ctx.controllerNumber, state, percentage);
            ctx.lastReportedBatteryStatus = state;
            ctx.lastReportedBatteryCapacity = capacity;
        }
    }

    // Background thread. A reading inside BATTERY_SETTLE_MS after the pad appeared is provisional until a
    // different one follows (the real level replacing the placeholder) or the window has passed. Settled once,
    // settled for good; pads whose context was created later than their arrival count as settled.
    private boolean settledReading(InputDeviceContext ctx, byte percentage) {
        long attachedAt = ctx.attachedAtMs;
        if (attachedAt == 0) {
            return true;
        }
        int percent = percentage == MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN ? -1 : percentage & 0xFF;
        boolean settled = SystemClock.uptimeMillis() - attachedAt >= BATTERY_SETTLE_MS
                || (percent >= 0 && ctx.provisionalPercent >= 0 && percent != ctx.provisionalPercent);
        if (settled) {
            ctx.attachedAtMs = 0;
        }
        else if (percent >= 0) {
            ctx.provisionalPercent = percent;
        }
        return settled;
    }

    // Background thread. Charging from the level alone, for readings that do not know better (the GATT Battery
    // Service is a bare percentage): a level that climbs CHARGE_DETECT_RISE_PERCENT above the lowest reading
    // means a charger, a level that falls that much below the highest reading while charging means it is gone.
    // Sets chargerCardDue when the charger appears; onBatteryReading() turns that into the card.
    private byte inferChargingState(InputDeviceContext ctx, byte state, byte percentage) {
        int percent = percentage == MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN ? -1 : percentage & 0xFF;
        if (percent < 0 || (state != MoonBridge.LI_BATTERY_STATE_DISCHARGING && state != MoonBridge.LI_BATTERY_STATE_UNKNOWN)) {
            // The source knows the state itself (Xbox HID report) or gives no level to reason about
            ctx.chargingByLevel = false;
            ctx.chargeFloorPercent = ctx.chargeCeilingPercent = -1;
            return state;
        }
        if (ctx.chargingByLevel) {
            if (percent > ctx.chargeCeilingPercent) {
                ctx.chargeCeilingPercent = percent;
            }
            else if (percent <= ctx.chargeCeilingPercent - CHARGE_DETECT_RISE_PERCENT) {
                // Draining again: unplugged
                ctx.chargingByLevel = false;
                ctx.chargeFloorPercent = percent;
            }
        }
        else if (ctx.chargeFloorPercent < 0 || percent < ctx.chargeFloorPercent) {
            ctx.chargeFloorPercent = percent;
        }
        else if (percent > ctx.chargeFloorPercent + CHARGE_DETECT_MAX_JUMP_PERCENT) {
            // Too big a step for a charger: a corrected reading, start over from it
            ctx.chargeFloorPercent = percent;
        }
        else if (percent >= ctx.chargeFloorPercent + CHARGE_DETECT_RISE_PERCENT) {
            ctx.chargingByLevel = true;
            ctx.chargeCeilingPercent = percent;
            ctx.chargerCardDue = true;
        }
        if (!ctx.chargingByLevel) {
            return state;
        }
        return percent >= 100 ? MoonBridge.LI_BATTERY_STATE_FULL : MoonBridge.LI_BATTERY_STATE_CHARGING;
    }

    // ---- Cards over the stream about gamepads (GamepadNoticeOverlay) ----

    /** External pads with sticks; the TV remote (a joystick without axes to Android) stays out. */
    public static boolean isAnnouncedGamepad(InputDevice dev) {
        return isExternal(dev) && hasJoystickAxes(dev);
    }

    /** Cards for the gamepads that are already attached when the stream starts. Any thread. */
    public void announceAttachedGamepads() {
        if (notices == null) {
            return;
        }
        mainThreadHandler.postDelayed(() -> {
            if (!stopped) {
                forEachAttachedGamepad(this::announceGamepad);
            }
        }, GAMEPAD_NOTICE_STREAM_START_DELAY_MS);
    }

    /** Main thread. Every gamepad's charge in the corners for as long as the game menu is open. */
    public void setGamepadStatusPinned(boolean pinned) {
        if (notices == null || stopped) {
            return;
        }
        notices.setPinned(pinned);
        if (!pinned) {
            return;
        }
        forEachAttachedGamepad(context -> {
            showGamepadNotice(context, GamepadNoticeOverlay.REASON_STATUS);
            // A fresh reading follows through onBatteryReading() and refreshes the card
            backgroundThreadHandler.post(() -> sendControllerBatteryPacket(context));
        });
        // Pads on the USB driver report their charge themselves: the card shows the last report
        for (int i = 0; i < usbDeviceContexts.size(); i++) {
            UsbDeviceContext context = usbDeviceContexts.valueAt(i);
            if (context.usbBatteryKnown) {
                showGamepadNotice(context, GamepadNoticeOverlay.REASON_STATUS);
            }
        }
    }

    // Main thread. Every external pad with sticks attached right now, with a context (created when the pad
    // has not sent anything yet)
    private void forEachAttachedGamepad(Consumer<InputDeviceContext> action) {
        for (int id : inputManager.getInputDeviceIds()) {
            InputDevice dev = inputManager.getInputDevice(id);
            if (dev == null || !isAnnouncedGamepad(dev)) {
                continue;
            }
            InputDeviceContext context = inputDeviceContexts.get(id);
            if (context == null) {
                context = createInputDeviceContextForDevice(dev);
                inputDeviceContexts.put(id, context);
            }
            action.accept(context);
        }
    }

    // Main thread. The connect card follows the first battery reading, or the timeout when there is none.
    private void announceGamepad(InputDeviceContext context) {
        if (context.noticeShown || context.noticePending) {
            return;
        }
        context.noticePending = true;
        backgroundThreadHandler.post(() -> sendControllerBatteryPacket(context));
        // A pad that has just appeared answers with a placeholder first: read again once the window has passed
        long settleDelay = context.attachedAtMs == 0 ? 0
                : Math.max(0, context.attachedAtMs + BATTERY_SETTLE_MS - SystemClock.uptimeMillis());
        if (settleDelay > 0) {
            backgroundThreadHandler.postDelayed(() -> sendControllerBatteryPacket(context), settleDelay);
        }
        mainThreadHandler.postDelayed(context.noticeTimeoutRunnable, settleDelay + GAMEPAD_NOTICE_BATTERY_WAIT_MS);
    }

    // Main thread
    private void showGamepadNotice(InputDeviceContext context, int reason) {
        mainThreadHandler.removeCallbacks(context.noticeTimeoutRunnable);
        context.noticePending = false;
        // A context that was removed or migrated in the meantime has nothing to show
        if (stopped || notices == null || (context instanceof UsbDeviceContext
                ? usbDeviceContexts.get(context.id) : inputDeviceContexts.get(context.id)) != context) {
            return;
        }
        if (reason == GamepadNoticeOverlay.REASON_CONNECTED) {
            context.noticeShown = true;
        }
        int player = context.assignedControllerNumber ? context.controllerNumber : predictControllerNumber(context);
        notices.show(noticeKey(context), reason, player, displayNameOf(context), context.batteryPercent, context.batteryCharging);
    }

    // Pads on Moonlight's USB driver are numbered apart from the system's input devices
    private static int noticeKey(InputDeviceContext context) {
        return context instanceof UsbDeviceContext ? USB_NOTICE_KEY_BASE + context.id : context.id;
    }

    // The number assignControllerNumberIfNeeded() will hand out on the pad's first input
    private int predictControllerNumber(InputDeviceContext context) {
        if (context.external && prefConfig.multiController && context.hasJoystickAxes) {
            for (int i = 0; i < MAX_GAMEPADS; i++) {
                if ((currentControllers & (1 << i)) == 0) {
                    return i;
                }
            }
        }
        return 0;
    }

    // The name given to the pad in the TV's Bluetooth settings, else the input device's name
    private static String displayNameOf(InputDeviceContext context) {
        BluetoothDevice btDevice = context.btDevice;
        if (btDevice != null) {
            try {
                String alias = btDevice.getAlias();
                if (alias != null && !alias.trim().isEmpty()) {
                    return alias.trim();
                }
            } catch (SecurityException ignored) {
                // No BLUETOOTH_CONNECT: the input device's name will do
            }
        }
        return context.name;
    }

    // Background thread. Every battery reading, kernel or Bluetooth, before or after the host knows the pad:
    // completes the pending connect card, raises the low battery card at 20 % and once more at 10 %
    private void onBatteryReading(InputDeviceContext context, byte state, byte percentage, boolean settled) {
        if (!settled) {
            // The pad's placeholder: neither the cards nor the warnings see it
            return;
        }
        int percent = percentage == MoonBridge.LI_BATTERY_PERCENTAGE_UNKNOWN ? BatteryDrawable.LEVEL_UNKNOWN : percentage & 0xFF;
        boolean charging = state == MoonBridge.LI_BATTERY_STATE_CHARGING || state == MoonBridge.LI_BATTERY_STATE_FULL;
        context.batteryPercent = percent;
        context.batteryCharging = charging;
        boolean chargerCard = context.chargerCardDue;
        context.chargerCardDue = false;
        if (notices == null) {
            return;
        }
        int stage = percent < 0 || charging ? 0 : percent <= CRITICAL_BATTERY_PERCENT ? 2
                : percent <= GamepadNoticeOverlay.LOW_BATTERY_PERCENT ? 1 : 0;
        boolean warn = false;
        if (stage == 0) {
            // Charged (or on the charger) again: the next drop warns anew; a few percent above the line do not
            if (percent < 0 || charging || percent > GamepadNoticeOverlay.LOW_BATTERY_PERCENT + 5) {
                context.lowBatteryWarnedStage = 0;
            }
        }
        else if (stage > context.lowBatteryWarnedStage) {
            context.lowBatteryWarnedStage = stage;
            warn = true;
        }
        final boolean warnLow = warn;
        mainThreadHandler.post(() -> {
            if (context.noticePending) {
                // The connect card shows the level (in red when low); no second card for that
                showGamepadNotice(context, GamepadNoticeOverlay.REASON_CONNECTED);
            }
            else if (chargerCard) {
                showGamepadNotice(context, GamepadNoticeOverlay.REASON_CHARGING);
            }
            else if (warnLow) {
                showGamepadNotice(context, GamepadNoticeOverlay.REASON_LOW_BATTERY);
            }
            else {
                notices.update(noticeKey(context), context.batteryPercent, context.batteryCharging);
            }
        });
    }

    private void sendControllerInputPacket(GenericControllerContext originalContext) {
        assignControllerNumberIfNeeded(originalContext);

        // Take the context's controller number and fuse all inputs with the same number
        short controllerNumber = originalContext.controllerNumber;
        int inputMap = 0;
        byte leftTrigger = 0;
        byte rightTrigger = 0;
        short leftStickX = 0;
        short leftStickY = 0;
        short rightStickX = 0;
        short rightStickY = 0;

        // In order to properly handle controllers that are split into multiple devices,
        // we must aggregate all controllers with the same controller number into a single
        // device before we send it.
        for (int i = 0; i < inputDeviceContexts.size(); i++) {
            GenericControllerContext context = inputDeviceContexts.valueAt(i);
            if (context.assignedControllerNumber &&
                    context.controllerNumber == controllerNumber &&
                    context.mouseEmulationActive == originalContext.mouseEmulationActive) {
                inputMap |= context.inputMap;
                leftTrigger |= maxByMagnitude(leftTrigger, context.leftTrigger);
                rightTrigger |= maxByMagnitude(rightTrigger, context.rightTrigger);
                leftStickX |= maxByMagnitude(leftStickX, context.leftStickX);
                leftStickY |= maxByMagnitude(leftStickY, context.leftStickY);
                rightStickX |= maxByMagnitude(rightStickX, context.rightStickX);
                rightStickY |= maxByMagnitude(rightStickY, context.rightStickY);
            }
        }
        for (int i = 0; i < usbDeviceContexts.size(); i++) {
            GenericControllerContext context = usbDeviceContexts.valueAt(i);
            if (context.assignedControllerNumber &&
                    context.controllerNumber == controllerNumber &&
                    context.mouseEmulationActive == originalContext.mouseEmulationActive) {
                inputMap |= context.inputMap;
                leftTrigger |= maxByMagnitude(leftTrigger, context.leftTrigger);
                rightTrigger |= maxByMagnitude(rightTrigger, context.rightTrigger);
                leftStickX |= maxByMagnitude(leftStickX, context.leftStickX);
                leftStickY |= maxByMagnitude(leftStickY, context.leftStickY);
                rightStickX |= maxByMagnitude(rightStickX, context.rightStickX);
                rightStickY |= maxByMagnitude(rightStickY, context.rightStickY);
            }
        }
        if (defaultContext.controllerNumber == controllerNumber) {
            inputMap |= defaultContext.inputMap;
            leftTrigger |= maxByMagnitude(leftTrigger, defaultContext.leftTrigger);
            rightTrigger |= maxByMagnitude(rightTrigger, defaultContext.rightTrigger);
            leftStickX |= maxByMagnitude(leftStickX, defaultContext.leftStickX);
            leftStickY |= maxByMagnitude(leftStickY, defaultContext.leftStickY);
            rightStickX |= maxByMagnitude(rightStickX, defaultContext.rightStickX);
            rightStickY |= maxByMagnitude(rightStickY, defaultContext.rightStickY);
        }

        if (originalContext.mouseEmulationActive) {
            int changedMask = inputMap ^  originalContext.mouseEmulationLastInputMap;

            boolean aDown = (inputMap & ControllerPacket.A_FLAG) != 0;
            boolean bDown = (inputMap & ControllerPacket.B_FLAG) != 0;

            boolean xDown = (inputMap & ControllerPacket.X_FLAG) != 0;
            boolean yDown = (inputMap & ControllerPacket.Y_FLAG) != 0;

            originalContext.mouseEmulationLastInputMap = inputMap;

            // Set the flag for the fixed pixel mouse movement while X_FLAG button is pressed
            if((changedMask & ControllerPacket.X_FLAG) != 0)
            {
                // Set true when pressed
                if( xDown ) {
                    originalContext.mouseEmulationXDown = true;
                }
                // Set false when released
                else
                {
                    originalContext.mouseEmulationXDown = false;
                }
            }

            if((changedMask & ControllerPacket.Y_FLAG) != 0)
            {
                if( yDown )
                {
                    // Double the pixel multiplier every button press
                    originalContext.mouseEmulationPixelMultiplier *= 2;
                    if( originalContext.mouseEmulationPixelMultiplier > 255 )
                    {
                        // Reset the multiplier back to 1 if it gets too big
                        originalContext.mouseEmulationPixelMultiplier = 1;
                    }
                }
                else {
                    // Do nothing as this is when the button is released; Holding the button will not continuously increase the pixel multiplier
                }
            }
            if ((changedMask & ControllerPacket.A_FLAG) != 0) {
                if (aDown) {
                    conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                }
                else {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
                }
            }
            if ((changedMask & ControllerPacket.B_FLAG) != 0) {
                if (bDown) {
                    conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                }
                else {
                    conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                }
            }
            // D-pad scrolls one notch per press, more while LT is held
            byte scrollStep = (byte) ((leftTrigger & 0xFF) > 0 ? MOUSE_EMULATION_FAST_SCROLL_MULTIPLIER : 1);
            if ((changedMask & ControllerPacket.UP_FLAG) != 0) {
                if ((inputMap & ControllerPacket.UP_FLAG) != 0) {
                    conn.sendMouseScroll(scrollStep);
                }
            }
            if ((changedMask & ControllerPacket.DOWN_FLAG) != 0) {
                if ((inputMap & ControllerPacket.DOWN_FLAG) != 0) {
                    conn.sendMouseScroll((byte) -scrollStep);
                }
            }
            if ((changedMask & ControllerPacket.RIGHT_FLAG) != 0) {
                if ((inputMap & ControllerPacket.RIGHT_FLAG) != 0) {
                    conn.sendMouseHScroll(scrollStep);
                }
            }
            if ((changedMask & ControllerPacket.LEFT_FLAG) != 0) {
                if ((inputMap & ControllerPacket.LEFT_FLAG) != 0) {
                    conn.sendMouseHScroll((byte) -scrollStep);
                }
            }

            conn.sendControllerInput(controllerNumber, getActiveControllerMask(),
                    (short)0, (byte)0, (byte)0, (short)0, (short)0, (short)0, (short)0);
        }
        else {
            conn.sendControllerInput(controllerNumber, getActiveControllerMask(),
                    inputMap,
                    leftTrigger, rightTrigger,
                    leftStickX, leftStickY,
                    rightStickX, rightStickY);
        }
    }

    private final int REMAP_IGNORE = -1;
    private final int REMAP_CONSUME = -2;

    // Return a valid keycode, -2 to consume, or -1 to not consume the event
    // Device MAY BE NULL
    private int handleRemapping(InputDeviceContext context, KeyEvent event) {
        // Don't capture the back button if configured
        if (context.ignoreBack) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                return REMAP_IGNORE;
            }
        }

        // If we know this gamepad has a share button and receive an unmapped
        // KEY_RECORD event, report that as a share button press.
        if (context.hasShare) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN &&
                    event.getScanCode() == 167) {
                return KeyEvent.KEYCODE_MEDIA_RECORD;
            }
        }

        // The Shield's key layout files map the DualShock 4 clickpad button to
        // BUTTON_SELECT instead of something sane like BUTTON_1 as the standard AOSP
        // mapping does. If we get a button from a Sony device reported as BUTTON_SELECT
        // that matches the keycode used by hid-sony for the clickpad or it's from the
        // separate touchpad input device, remap it to BUTTON_1 to match the current AOSP
        // layout and trigger our touchpad button logic.
        if (context.vendorId == 0x054c &&
                event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_SELECT &&
                (event.getScanCode() == 317 || context.isDualShockStandaloneTouchpad)) {
            return KeyEvent.KEYCODE_BUTTON_1;
        }

        // Override mode button for 8BitDo controllers
        if (context.vendorId == 0x2dc8 && event.getScanCode() == 306) {
            return KeyEvent.KEYCODE_BUTTON_MODE;
        }

        // This mapping was adding in Android 10, then changed based on
        // kernel changes (adding hid-nintendo) in Android 11. If we're
        // on anything newer than Pie, just use the built-in mapping.
        if (context.vendorId == 0x0f0d && context.productId == 0x00c1) { // HORIPAD for Switch
            switch (event.getScanCode()) {
                case 0x130://304
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 0x131:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 0x132:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 0x133:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 0x134:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 0x135:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                case 0x136:
                    return KeyEvent.KEYCODE_BUTTON_L2;
                case 0x137:
                    return KeyEvent.KEYCODE_BUTTON_R2;
                case 0x138:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 0x139:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 0x13A:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
                case 0x13B:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
                case 0x13D:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
            }
        }


        //fix joycon-left 十字键
        if(prefConfig.enableJoyConFix&&context.vendorId == 0x057e && context.productId == 0x2006){
            switch (event.getScanCode())
            {
                case 546://十字键
                    return KeyEvent.KEYCODE_DPAD_LEFT;
                case 547:
                    return KeyEvent.KEYCODE_DPAD_RIGHT;
                case 544:
                    return KeyEvent.KEYCODE_DPAD_UP;
                case 545:
                    return KeyEvent.KEYCODE_DPAD_DOWN;
                case 309://截图键
                    return KeyEvent.KEYCODE_BUTTON_MODE;
                case 310:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 312:
                    return KeyEvent.KEYCODE_BUTTON_L2;
                case 314:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 317:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
            }
        }
        //fix JoyCon-right xy互换
        if(prefConfig.enableJoyConFix&&context.vendorId == 0x057e && context.productId == 0x2007){
            switch (event.getScanCode())
            {
                case 307://XY相反
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 304:
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 305:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 311:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                case 313:
                    return KeyEvent.KEYCODE_BUTTON_R2;
                case 315:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 316:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
                case 318:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
            }
        }


        if (context.usesLinuxGamepadStandardFaceButtons) {
            // Android's Generic.kl swaps BTN_NORTH and BTN_WEST
            switch (event.getScanCode()) {
                case 304:
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 305:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 307:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_X;
            }
        }

        if (context.isNonStandardDualShock4) {
            switch (event.getScanCode()) {
                case 304:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 305:
                    return KeyEvent.KEYCODE_BUTTON_A;
                case 306:
                    return KeyEvent.KEYCODE_BUTTON_B;
                case 307:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 309:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                /*
                **** Using analog triggers instead ****
                case 310:
                    return KeyEvent.KEYCODE_BUTTON_L2;
                case 311:
                    return KeyEvent.KEYCODE_BUTTON_R2;
                */
                case 312:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 313:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 314:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
                case 315:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
                case 316:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
                default:
                    return REMAP_CONSUME;
            }
        }
        // If this is a Serval controller sending an unknown key code, it's probably
        // the start and select buttons
        else if (context.isServal && event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN) {
            switch (event.getScanCode())  {
                case 314:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 315:
                    return KeyEvent.KEYCODE_BUTTON_START;
            }
        }
        else if (context.isNonStandardXboxBtController) {
            switch (event.getScanCode()) {
                case 306:
                    return KeyEvent.KEYCODE_BUTTON_X;
                case 307:
                    return KeyEvent.KEYCODE_BUTTON_Y;
                case 308:
                    return KeyEvent.KEYCODE_BUTTON_L1;
                case 309:
                    return KeyEvent.KEYCODE_BUTTON_R1;
                case 310:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
                case 311:
                    return KeyEvent.KEYCODE_BUTTON_START;
                case 312:
                    return KeyEvent.KEYCODE_BUTTON_THUMBL;
                case 313:
                    return KeyEvent.KEYCODE_BUTTON_THUMBR;
                case 139:
                    return KeyEvent.KEYCODE_BUTTON_MODE;
                default:
                    // Other buttons are mapped correctly
            }

            // The Xbox button is sent as MENU
            if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
                return KeyEvent.KEYCODE_BUTTON_MODE;
            }
        }
        else if (context.vendorId == 0x0b05 && // ASUS
                     (context.productId == 0x7900 || // Kunai - USB
                      context.productId == 0x7902)) // Kunai - Bluetooth
        {
            // ROG Kunai has special M1-M4 buttons that are accessible via the
            // joycon-style detachable controllers that we should map to Start
            // and Select.
            switch (event.getScanCode()) {
                case 264:
                case 266:
                    return KeyEvent.KEYCODE_BUTTON_START;

                case 265:
                case 267:
                    return KeyEvent.KEYCODE_BUTTON_SELECT;
            }
        }

        if (context.hatXAxis == -1 &&
                 context.hatYAxis == -1 &&
                 /* FIXME: There's no good way to know for sure if xpad is bound
                    to this device, so we won't use the name to validate if these
                    scancodes should be mapped to DPAD

                    context.isXboxController &&
                  */
                 event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN) {
            // If there's not a proper Xbox controller mapping, we'll translate the raw d-pad
            // scan codes into proper key codes
            switch (event.getScanCode())
            {
            case 704:
                return KeyEvent.KEYCODE_DPAD_LEFT;
            case 705:
                return KeyEvent.KEYCODE_DPAD_RIGHT;
            case 706:
                return KeyEvent.KEYCODE_DPAD_UP;
            case 707:
                return KeyEvent.KEYCODE_DPAD_DOWN;
            }
        }

        // Past here we can fixup the keycode and potentially trigger
        // another special case so we need to remember what keycode we're using
        int keyCode = event.getKeyCode();

        // This is a hack for (at least) the "Tablet Remote" app
        // which sends BACK with META_ALT_ON instead of KEYCODE_BUTTON_B
        if (keyCode == KeyEvent.KEYCODE_BACK &&
                !event.hasNoModifiers() &&
                (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0)
        {
            keyCode = KeyEvent.KEYCODE_BUTTON_B;
        }

        if (keyCode == KeyEvent.KEYCODE_BUTTON_START ||
                keyCode == KeyEvent.KEYCODE_MENU) {
            // Ensure that we never use back as start if we have a real start
            context.backIsStart = false;
        }
        else if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) {
            // Don't use mode as select if we have a select
            context.modeIsSelect = false;
        }
        else if (context.backIsStart && keyCode == KeyEvent.KEYCODE_BACK) {
            // Emulate the start button with back
            return KeyEvent.KEYCODE_BUTTON_START;
        }
        else if (context.modeIsSelect && keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            // Emulate the select button with mode
            return KeyEvent.KEYCODE_BUTTON_SELECT;
        }
        else if (context.searchIsMode && keyCode == KeyEvent.KEYCODE_SEARCH) {
            // Emulate the mode button with search
            return KeyEvent.KEYCODE_BUTTON_MODE;
        }

        return keyCode;
    }

    private int handleFlipFaceButtons(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A:
                return KeyEvent.KEYCODE_BUTTON_B;
            case KeyEvent.KEYCODE_BUTTON_B:
                return KeyEvent.KEYCODE_BUTTON_A;
            case KeyEvent.KEYCODE_BUTTON_X:
                return KeyEvent.KEYCODE_BUTTON_Y;
            case KeyEvent.KEYCODE_BUTTON_Y:
                return KeyEvent.KEYCODE_BUTTON_X;
            default:
                return keyCode;
        }
    }

    private Vector2d populateCachedVector(float x, float y) {
        // Reinitialize our cached Vector2d object
        inputVector.initialize(x, y);
        return inputVector;
    }

    private void handleDeadZone(Vector2d stickVector, float deadzoneRadius) {
        if (deadzoneRadius > 0) {
            // We're not normalizing here because we let the computer handle the deadzones.
            // Normalizing can make the deadzones larger than they should be after the computer also
            // evaluates the deadzone.
            if (stickVector.getMagnitude() <= deadzoneRadius) {
                // Deadzone
                stickVector.initialize(0, 0);
            }
        } else {
            double currentMagnitude = stickVector.getMagnitude();
            if (currentMagnitude < 0.01) {
                // Keep a 1% actual deadzone for actual centering
                stickVector.initialize(0, 0);
                return;
            }
            double remainingMagnitude = 1 + deadzoneRadius;
            double normalizedMagnitude = -deadzoneRadius + currentMagnitude * remainingMagnitude;
            if (normalizedMagnitude >= 1) {
                return;
            }
            double scaleFactor = normalizedMagnitude / currentMagnitude;
            stickVector.setX((float) (stickVector.getX() * scaleFactor));
            stickVector.setY((float) (stickVector.getY() * scaleFactor));
        }
    }

    private void handleAxisSet(InputDeviceContext context, float lsX, float lsY, float rsX,
                               float rsY, float lt, float rt, float hatX, float hatY) {

        if (context.leftStickXAxis != -1 && context.leftStickYAxis != -1) {
            Vector2d leftStickVector = populateCachedVector(lsX, lsY);

            handleDeadZone(leftStickVector, context.leftStickDeadzoneRadius);

            context.leftStickX = (short) (leftStickVector.getX() * 0x7FFE);
            context.leftStickY = (short) (-leftStickVector.getY() * 0x7FFE);
        }

        if (context.rightStickXAxis != -1 && context.rightStickYAxis != -1) {
            Vector2d rightStickVector = populateCachedVector(rsX, rsY);

            handleDeadZone(rightStickVector, context.rightStickDeadzoneRadius);

            context.rightStickX = (short) (rightStickVector.getX() * 0x7FFE);
            context.rightStickY = (short) (-rightStickVector.getY() * 0x7FFE);
        }

        if (context.leftTriggerAxis != -1 && context.rightTriggerAxis != -1) {
            // Android sends an initial 0 value for trigger axes even if the trigger
            // should be negative when idle. After the first touch, the axes will go back
            // to normal behavior, so ignore triggersIdleNegative for each trigger until
            // first touch.
            if (lt != 0) {
                context.leftTriggerAxisUsed = true;
            }
            if (rt != 0) {
                context.rightTriggerAxisUsed = true;
            }
            if (context.triggersIdleNegative) {
                if (context.leftTriggerAxisUsed) {
                    lt = (lt + 1) / 2;
                }
                if (context.rightTriggerAxisUsed) {
                    rt = (rt + 1) / 2;
                }
            }

            if (lt <= context.triggerDeadzone) {
                lt = 0;
            }
            if (rt <= context.triggerDeadzone) {
                rt = 0;
            }

            context.leftTrigger = (byte)(lt * 0xFF);
            context.rightTrigger = (byte)(rt * 0xFF);
            // Adaptive trigger effects depend on where the trigger is
            updateTriggerEffects(context);
        }

        if (context.hatXAxis != -1 && context.hatYAxis != -1) {
            context.inputMap &= ~(ControllerPacket.LEFT_FLAG | ControllerPacket.RIGHT_FLAG);
            if (hatX < -0.5) {
                context.inputMap |= ControllerPacket.LEFT_FLAG;
                context.hatXAxisUsed = true;
            }
            else if (hatX > 0.5) {
                context.inputMap |= ControllerPacket.RIGHT_FLAG;
                context.hatXAxisUsed = true;
            }

            context.inputMap &= ~(ControllerPacket.UP_FLAG | ControllerPacket.DOWN_FLAG);
            if (hatY < -0.5) {
                context.inputMap |= ControllerPacket.UP_FLAG;
                context.hatYAxisUsed = true;
            }
            else if (hatY > 0.5) {
                context.inputMap |= ControllerPacket.DOWN_FLAG;
                context.hatYAxisUsed = true;
            }
        }

        sendControllerInputPacket(context);
    }

    // Normalize the given raw float value into a 0.0-1.0f range
    private float normalizeRawValueWithRange(float value, InputDevice.MotionRange range) {
        value = Math.max(value, range.getMin());
        value = Math.min(value, range.getMax());

        value -= range.getMin();

        return value / range.getRange();
    }

    private boolean sendTouchpadEventForPointer(InputDeviceContext context, MotionEvent event, byte touchType, int pointerIndex) {
        float normalizedX = normalizeRawValueWithRange(event.getX(pointerIndex), context.touchpadXRange);
        float normalizedY = normalizeRawValueWithRange(event.getY(pointerIndex), context.touchpadYRange);
        float normalizedPressure = context.touchpadPressureRange != null ?
                normalizeRawValueWithRange(event.getPressure(pointerIndex), context.touchpadPressureRange)
                : 0;

        return conn.sendControllerTouchEvent((byte)context.controllerNumber, touchType,
                event.getPointerId(pointerIndex),
                normalizedX, normalizedY, normalizedPressure) != MoonBridge.LI_ERR_UNSUPPORTED;
    }

    public boolean tryHandleTouchpadEvent(MotionEvent event) {
        // Bail if this is not a touchpad or mouse event
        if (event.getSource() != InputDevice.SOURCE_TOUCHPAD &&
                event.getSource() != InputDevice.SOURCE_MOUSE) {
            return false;
        }

        // Only get a context if one already exists. We want to ensure we don't report non-gamepads.
        InputDeviceContext context = inputDeviceContexts.get(event.getDeviceId());
        if (context == null) {
            return false;
        }

        // When we're working with a mouse source instead of a touchpad, we're quite limited in
        // what useful input we can provide via the controller API. The ABS_X/ABS_Y values are
        // screen coordinates rather than touchpad coordinates. For now, we will just support
        // the clickpad button and nothing else.
        if (event.getSource() == InputDevice.SOURCE_MOUSE) {
            // Unlike the touchpad where down and up refer to individual touches on the touchpad,
            // down and up on a mouse indicates the state of the left mouse button.
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    break;
                default:
                    break;
            }

            return !prefConfig.gamepadTouchpadAsMouse;
        }

        byte touchType;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                touchType = MoonBridge.LI_TOUCH_EVENT_DOWN;
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if ((event.getFlags() & MotionEvent.FLAG_CANCELED) != 0) {
                    touchType = MoonBridge.LI_TOUCH_EVENT_CANCEL;
                }
                else {
                    touchType = MoonBridge.LI_TOUCH_EVENT_UP;
                }
                break;

            case MotionEvent.ACTION_MOVE:
                touchType = MoonBridge.LI_TOUCH_EVENT_MOVE;
                break;

            case MotionEvent.ACTION_CANCEL:
                // ACTION_CANCEL applies to *all* pointers in the gesture, so it maps to CANCEL_ALL
                // rather than CANCEL. For a single pointer cancellation, that's indicated via
                // FLAG_CANCELED on a ACTION_POINTER_UP.
                // https://developer.android.com/develop/ui/views/touch-and-input/gestures/multi
                touchType = MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL;
                break;

            case MotionEvent.ACTION_BUTTON_PRESS:
                if (event.getActionButton() == MotionEvent.BUTTON_PRIMARY) {
                    context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    return !prefConfig.gamepadTouchpadAsMouse; // Report as unhandled event to trigger mouse handling
                }
                return false;

            case MotionEvent.ACTION_BUTTON_RELEASE:
                if (event.getActionButton() == MotionEvent.BUTTON_PRIMARY) {
                    context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;
                    sendControllerInputPacket(context);
                    return !prefConfig.gamepadTouchpadAsMouse; // Report as unhandled event to trigger mouse handling
                }
                return false;

            default:
                return false;
        }

        // Bail if the user wants gamepad touchpads to control the mouse
        //
        // NB: We do this after processing ACTION_BUTTON_PRESS and ACTION_BUTTON_RELEASE
        // because we want to still send the touchpad button via the gamepad even when
        // configured to use the touchpad for mouse control.
        if (prefConfig.gamepadTouchpadAsMouse) {
            return false;
        }

        // If we don't have X and Y ranges, we can't process this event
        if (context.touchpadXRange == null || context.touchpadYRange == null) {
            return false;
        }

        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            // Move events may impact all active pointers
            for (int i = 0; i < event.getPointerCount(); i++) {
                if (!sendTouchpadEventForPointer(context, event, touchType, i)) {
                    // Controller touch events are not supported by the host
                    return false;
                }
            }
            return true;
        }
        else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            // Cancel impacts all active pointers
            return conn.sendControllerTouchEvent((byte)context.controllerNumber, MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL,
                    0, 0, 0, 0) != MoonBridge.LI_ERR_UNSUPPORTED;
        }
        else {
            // Down and Up events impact the action index pointer
            return sendTouchpadEventForPointer(context, event, touchType, event.getActionIndex());
        }
    }

    public boolean handleMotionEvent(MotionEvent event) {
        InputDeviceContext context = getContextForEvent(event);
        if (context == null) {
            return true;
        }

        float lsX = 0, lsY = 0, rsX = 0, rsY = 0, rt = 0, lt = 0, hatX = 0, hatY = 0;

        // We purposefully ignore the historical values in the motion event as it makes
        // the controller feel sluggish for some users.

        if (context.leftStickXAxis != -1 && context.leftStickYAxis != -1) {
            lsX = event.getAxisValue(context.leftStickXAxis);
            lsY = event.getAxisValue(context.leftStickYAxis);
        }

        if (context.rightStickXAxis != -1 && context.rightStickYAxis != -1) {
            rsX = event.getAxisValue(context.rightStickXAxis);
            rsY = event.getAxisValue(context.rightStickYAxis);
        }

        if (context.leftTriggerAxis != -1 && context.rightTriggerAxis != -1) {
            lt = event.getAxisValue(context.leftTriggerAxis);
            rt = event.getAxisValue(context.rightTriggerAxis);
        }

        if (context.hatXAxis != -1 && context.hatYAxis != -1) {
            hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
            hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        }

        handleAxisSet(context, lsX, lsY, rsX, rsY, lt, rt, hatX, hatY);

        return true;
    }

    private Vector2d convertRawStickAxisToPixelMovement(short stickX, short stickY) {
        Vector2d vector = new Vector2d();
        vector.initialize(stickX, stickY);
        vector.scalarMultiply(1 / 32766.0f);
        vector.scalarMultiply(4);
        if (vector.getMagnitude() > 0) {
            // Move faster as the stick is pressed further from center
            vector.scalarMultiply(Math.pow(vector.getMagnitude(), 2));
        }
        return vector;
    }

    // Splits a movement computed for the legacy 50 ms report period into 10 ms steps, carrying the
    // fractional remainder over so slow stick deflections keep their average speed instead of
    // rounding away to 0 or up to a whole pixel every report.
    private static final class MouseEmulationAccumulator {
        private final float[] remainder = new float[2];

        short step(int axis, float delta) {
            float scaled = delta * MOUSE_EMULATION_SPEED_SCALE + remainder[axis];
            int whole = (int) scaled;
            remainder[axis] = scaled - whole;
            return (short) whole;
        }

        void reset() {
            remainder[0] = 0;
            remainder[1] = 0;
        }
    }

    private void sendEmulatedMouseMove(GenericControllerContext ctx, short x, short y) {
        Vector2d vector = convertRawStickAxisToPixelMovement(x, y);
        if (vector.getMagnitude() < 1) {
            ctx.mouseEmulationMove.reset();
            return;
        }

        float dx, dy;
        if (ctx.mouseEmulationXDown) {
            // Fixed amount of movement per report while the X button is pressed: -1/0/+1 per axis
            // times the pixel multiplier
            dx = Integer.signum((int) vector.getX()) * ctx.mouseEmulationPixelMultiplier;
            dy = Integer.signum((int) -vector.getY()) * ctx.mouseEmulationPixelMultiplier;
        }
        else {
            // Otherwise base the movement on how far the stick is from the center
            dx = vector.getX();
            dy = -vector.getY();
        }

        short stepX = ctx.mouseEmulationMove.step(0, dx);
        short stepY = ctx.mouseEmulationMove.step(1, dy);
        if (stepX != 0 || stepY != 0) {
            conn.sendMouseMove(stepX, stepY);
        }
    }

    private void sendEmulatedMouseScroll(GenericControllerContext ctx, short x, short y, boolean fastScroll) {
        Vector2d vector = convertRawStickAxisToPixelMovement(x, y);
        if (vector.getMagnitude() < 1) {
            ctx.mouseEmulationScroll.reset();
            return;
        }

        int multiplier = fastScroll ? MOUSE_EMULATION_FAST_SCROLL_MULTIPLIER : 1;
        short stepY = ctx.mouseEmulationScroll.step(1, vector.getY() * multiplier);
        short stepX = ctx.mouseEmulationScroll.step(0, vector.getX() * multiplier);
        if (stepY != 0) {
            conn.sendMouseHighResScroll(stepY);
        }
        if (stepX != 0) {
            conn.sendMouseHighResHScroll(stepX);
        }
    }

    // Background thread only: sendData() is a blocking binder call into the Bluetooth process.
    private void deliverBtHidRumble(InputDeviceContext ctx, short lowFreqMotor, short highFreqMotor,
                                    short leftTriggerMotor, short rightTriggerMotor) {
        BluetoothHidRumble.ReportFormat format = ctx.btReport;
        BluetoothDevice device = ctx.btDevice;
        if (format == null || device == null || btHidRumble == null) {
            return;
        }
        if (!btHidRumble.isReady()) {
            if (btHidRumble.isUnavailable()) {
                dropBtHidRumble(ctx, "HID host proxy did not bind");
            }
            else if (!stopped) {
                // Still binding: nothing has reached the pad yet, retry shortly
                retryBtHidRumbleLater(ctx);
            }
            return;
        }
        // Any send, including a zero, supersedes a pending refresh of an older level
        final int generation = ++ctx.btSendGeneration;
        if (!ctx.btPreludeDone) {
            ctx.btPreludeDone = true;
            btHidRumble.runPrelude(device, format);
        }
        if (btHidRumble.send(device, format.build(lowFreqMotor, highFreqMotor, leftTriggerMotor, rightTriggerMotor))) {
            ctx.btFailures = 0;
            if (!ctx.btRumbleAnnounced) {
                ctx.btRumbleAnnounced = true;
                LimeLog.info("Bluetooth HID rumble active for " + ctx.name + " (" + device.getAddress() + ", " + format.name() + ")");
            }
            scheduleBtHidRefresh(ctx, format, generation, lowFreqMotor, highFreqMotor, leftTriggerMotor, rightTriggerMotor);
        }
        else if (++ctx.btFailures >= BT_HID_RUMBLE_MAX_FAILURES) {
            dropBtHidRumble(ctx, BT_HID_RUMBLE_MAX_FAILURES + " consecutive sendData() failures");
        }
        else if (!stopped) {
            retryBtHidRumbleLater(ctx);
        }
    }

    // Some pads (Switch) stop their motors unless a running level is repeated: re-send it while it stands.
    // Cancelled implicitly by the next send (generation bump) or by a newer pending level (rumbleDirty).
    private void scheduleBtHidRefresh(final InputDeviceContext ctx, final BluetoothHidRumble.ReportFormat format,
                                      final int generation, final short lowFreqMotor, final short highFreqMotor,
                                      final short leftTriggerMotor, final short rightTriggerMotor) {
        int refreshMs = format.refreshIntervalMs();
        if (refreshMs <= 0 || stopped ||
                (lowFreqMotor | highFreqMotor | leftTriggerMotor | rightTriggerMotor) == 0) {
            return;
        }
        backgroundThreadHandler.postDelayed(() -> {
            if (stopped || ctx.btSendGeneration != generation || ctx.btReport != format) {
                return;
            }
            synchronized (ctx.rumbleLock) {
                long now = SystemClock.uptimeMillis();
                if (ctx.rumbleDirty || now - ctx.rumbleSentAtMs < format.minIntervalMs()) {
                    return;
                }
                ctx.rumbleSentAtMs = now;
            }
            deliverBtHidRumble(ctx, lowFreqMotor, highFreqMotor, leftTriggerMotor, rightTriggerMotor);
        }, refreshMs);
    }

    // The pad has not received the last values: forget what we thought was sent and flush again soon
    private void retryBtHidRumbleLater(InputDeviceContext ctx) {
        synchronized (ctx.rumbleLock) {
            ctx.sentLowFreqMotor = ctx.sentHighFreqMotor = 0;
            ctx.sentLeftTriggerMotor = ctx.sentRightTriggerMotor = 0;
            ctx.rumbleDirty = true;
            armRumbleTimerLocked(ctx, BT_HID_RUMBLE_RETRY_MS);
        }
    }

    private void dropBtHidRumble(InputDeviceContext ctx, String reason) {
        ctx.btReport = null;
        LimeLog.warning("Bluetooth HID rumble disabled for " + ctx.name + ": " + reason + "; no rumble for this gamepad");
    }

    // ---- Coalesced rumble ----
    //
    // Host rumble updates arrive on a binder thread at whatever rate the game emits them. Only the latest
    // requested levels are kept; the rumble thread sends one HID output report per gamepad at most every
    // ReportFormat.minIntervalMs(), and every level change is delivered. Invariant: rumbleDirty => rumbleTimerArmed.

    private void requestDeferredRumble(InputDeviceContext ctx, short lowFreqMotor, short highFreqMotor) {
        synchronized (ctx.rumbleLock) {
            ctx.lowFreqMotor = lowFreqMotor;
            ctx.highFreqMotor = highFreqMotor;
            ctx.rumbleDirty = true;
            armRumbleTimerLocked(ctx, 0);
        }
    }

    private void requestDeferredRumbleTriggers(InputDeviceContext ctx, short leftTrigger, short rightTrigger) {
        synchronized (ctx.rumbleLock) {
            ctx.leftTriggerMotor = leftTrigger;
            ctx.rightTriggerMotor = rightTrigger;
            if (ctx.btHidHasTriggerMotors()) {
                ctx.rumbleDirty = true;
                armRumbleTimerLocked(ctx, 0);
            }
        }
    }

    // Must be called with ctx.rumbleLock held. Never re-posts an armed timer.
    private void armRumbleTimerLocked(InputDeviceContext ctx, long delayMs) {
        if (!ctx.rumbleTimerArmed) {
            ctx.rumbleTimerArmed = true;
            // sendData() blocks on a binder call into the Bluetooth process: keep it off the main thread
            backgroundThreadHandler.postDelayed(ctx.rumbleFlushRunnable, delayMs);
        }
    }

    // Rumble thread only
    private void flushPendingRumble(InputDeviceContext ctx) {
        short low, high, leftTrigger, rightTrigger;
        synchronized (ctx.rumbleLock) {
            if (!ctx.rumbleDirty) {
                return;
            }
            BluetoothHidRumble.ReportFormat format = ctx.btReport;
            if (format == null) {
                ctx.rumbleDirty = false;
                return;
            }
            long now = SystemClock.uptimeMillis();
            long sinceLastSend = now - ctx.rumbleSentAtMs;
            int minInterval = format.minIntervalMs();
            if (sinceLastSend < minInterval) {
                // Too soon for this pad: keep the request pending and come back for the remainder
                armRumbleTimerLocked(ctx, minInterval - sinceLastSend);
                return;
            }
            boolean triggersMatter = format.hasTriggerMotors();
            low = ctx.lowFreqMotor;
            high = ctx.highFreqMotor;
            leftTrigger = ctx.leftTriggerMotor;
            rightTrigger = ctx.rightTriggerMotor;
            if (triggersMatter) {
                // On top of the host's own trigger rumble: adaptive trigger effects played as vibration, and
                // the main rumble when the triggers are to follow it. The strongest of them is what the motor gets
                leftTrigger = strongerMotorLevel(leftTrigger, ctx.leftEffectMotor);
                rightTrigger = strongerMotorLevel(rightTrigger, ctx.rightEffectMotor);
                if (prefConfig.rumbleInTriggers) {
                    short mirrored = BluetoothHidRumble.triggerLevelFromMainRumble(low, high);
                    leftTrigger = strongerMotorLevel(leftTrigger, mirrored);
                    rightTrigger = strongerMotorLevel(rightTrigger, mirrored);
                }
            }
            if (low == ctx.sentLowFreqMotor && high == ctx.sentHighFreqMotor &&
                    (!triggersMatter || (leftTrigger == ctx.sentLeftTriggerMotor && rightTrigger == ctx.sentRightTriggerMotor))) {
                // The pad already has these levels
                ctx.rumbleDirty = false;
                return;
            }
            ctx.sentLowFreqMotor = low;
            ctx.sentHighFreqMotor = high;
            ctx.sentLeftTriggerMotor = leftTrigger;
            ctx.sentRightTriggerMotor = rightTrigger;
            ctx.rumbleSentAtMs = now;
            ctx.rumbleDirty = false;
        }
        deliverBtHidRumble(ctx, low, high, leftTrigger, rightTrigger);
    }

    // Motor levels are unsigned 16-bit values kept in shorts
    private static short strongerMotorLevel(short first, short second) {
        return (first & 0xFFFF) >= (second & 0xFFFF) ? first : second;
    }

    public void handleRumble(short controllerNumber, short lowFreqMotor, short highFreqMotor) {
        if (stopped) {
            return;
        }

        for (int i = 0; i < inputDeviceContexts.size(); i++) {
            InputDeviceContext deviceContext = inputDeviceContexts.valueAt(i);
            if (deviceContext.controllerNumber == controllerNumber && deviceContext.usesBtHid()) {
                requestDeferredRumble(deviceContext, lowFreqMotor, highFreqMotor);
            }
        }

        for (int i = 0; i < usbDeviceContexts.size(); i++) {
            UsbDeviceContext deviceContext = usbDeviceContexts.valueAt(i);
            if (deviceContext.controllerNumber == controllerNumber) {
                deviceContext.device.rumble(lowFreqMotor, highFreqMotor);
            }
        }
    }

    // DualSense adaptive trigger effects from the host (it emulates a DualSense), for pads that have plain
    // vibration motors in their triggers instead: see AdaptiveTriggerEffect. Any thread.
    public void handleAdaptiveTriggers(short controllerNumber, byte eventFlags, byte typeLeft, byte typeRight, byte[] left, byte[] right) {
        if (stopped) {
            return;
        }
        final AdaptiveTriggerEffect leftEffect = (eventFlags & MoonBridge.DS_EFFECT_LEFT_TRIGGER) != 0
                ? AdaptiveTriggerEffect.parse(typeLeft, left) : null;
        final AdaptiveTriggerEffect rightEffect = (eventFlags & MoonBridge.DS_EFFECT_RIGHT_TRIGGER) != 0
                ? AdaptiveTriggerEffect.parse(typeRight, right) : null;
        mainThreadHandler.post(() -> {
            for (int i = 0; i < inputDeviceContexts.size(); i++) {
                InputDeviceContext ctx = inputDeviceContexts.valueAt(i);
                if (ctx.controllerNumber != controllerNumber || !ctx.btHidHasTriggerMotors()) {
                    continue;
                }
                if (leftEffect != null) {
                    if (leftEffect.kind != ctx.leftTriggerEffect.kind || leftEffect.strength != ctx.leftTriggerEffect.strength) {
                        LimeLog.info("Adaptive trigger effect, left: mode 0x" + Integer.toHexString(typeLeft & 0xFF) + " kind " + leftEffect.kind
                                + " level " + (leftEffect.strength * 100 / 65535) + "%");
                    }
                    ctx.leftTriggerEffect = leftEffect;
                }
                if (rightEffect != null) {
                    if (rightEffect.kind != ctx.rightTriggerEffect.kind || rightEffect.strength != ctx.rightTriggerEffect.strength) {
                        LimeLog.info("Adaptive trigger effect, right: mode 0x" + Integer.toHexString(typeRight & 0xFF) + " kind " + rightEffect.kind
                                + " level " + (rightEffect.strength * 100 / 65535) + "%");
                    }
                    ctx.rightTriggerEffect = rightEffect;
                }
                updateTriggerEffects(ctx);
            }
        });
    }

    // Main thread: after a trigger moved, an effect changed or a tick ran out. Works out what the trigger motors
    // should play for the adaptive trigger effects and hands it to the rumble path.
    private void updateTriggerEffects(InputDeviceContext ctx) {
        if (stopped || (ctx.leftTriggerEffect.kind == AdaptiveTriggerEffect.NONE && ctx.rightTriggerEffect.kind == AdaptiveTriggerEffect.NONE
                && ctx.leftEffectMotor == 0 && ctx.rightEffectMotor == 0)) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        int leftPosition = ctx.leftTrigger & 0xFF;
        int rightPosition = ctx.rightTrigger & 0xFF;
        boolean tickStarted = false;
        if (ctx.leftTriggerEffect.ticksBetween(ctx.leftEffectPosition, leftPosition)) {
            ctx.leftTickUntilMs = now + AdaptiveTriggerEffect.TICK_MS;
            tickStarted = true;
        }
        if (ctx.rightTriggerEffect.ticksBetween(ctx.rightEffectPosition, rightPosition)) {
            ctx.rightTickUntilMs = now + AdaptiveTriggerEffect.TICK_MS;
            tickStarted = true;
        }
        ctx.leftEffectPosition = leftPosition;
        ctx.rightEffectPosition = rightPosition;
        short leftLevel = (short) (now < ctx.leftTickUntilMs && ctx.leftTriggerEffect.kind == AdaptiveTriggerEffect.RESISTANCE
                ? ctx.leftTriggerEffect.strength : ctx.leftTriggerEffect.vibrationAt(leftPosition));
        short rightLevel = (short) (now < ctx.rightTickUntilMs && ctx.rightTriggerEffect.kind == AdaptiveTriggerEffect.RESISTANCE
                ? ctx.rightTriggerEffect.strength : ctx.rightTriggerEffect.vibrationAt(rightPosition));
        if (tickStarted) {
            // Come back when the tick is over to take the motor down again
            mainThreadHandler.postDelayed(() -> updateTriggerEffects(ctx), AdaptiveTriggerEffect.TICK_MS + 5);
        }
        synchronized (ctx.rumbleLock) {
            if (leftLevel == ctx.leftEffectMotor && rightLevel == ctx.rightEffectMotor) {
                return;
            }
            ctx.leftEffectMotor = leftLevel;
            ctx.rightEffectMotor = rightLevel;
            ctx.rumbleDirty = true;
            armRumbleTimerLocked(ctx, 0);
        }
    }

    public void handleRumbleTriggers(short controllerNumber, short leftTrigger, short rightTrigger) {
        if (stopped) {
            return;
        }

        for (int i = 0; i < inputDeviceContexts.size(); i++) {
            InputDeviceContext deviceContext = inputDeviceContexts.valueAt(i);
            if (deviceContext.controllerNumber == controllerNumber && deviceContext.usesBtHid()) {
                requestDeferredRumbleTriggers(deviceContext, leftTrigger, rightTrigger);
            }
        }

        for (int i = 0; i < usbDeviceContexts.size(); i++) {
            UsbDeviceContext deviceContext = usbDeviceContexts.valueAt(i);
            if (deviceContext.controllerNumber == controllerNumber) {
                deviceContext.device.rumbleTriggers(leftTrigger, rightTrigger);
            }
        }
    }

    private SensorEventListener createSensorListener(final short controllerNumber, final byte motionType, final boolean needsDeviceOrientationCorrection) {
        return new SensorEventListener() {
            private float[] lastValues = new float[3];

            @Override
            public void onSensorChanged(SensorEvent sensorEvent) {
                // Android will invoke our callback any time we get a new reading,
                // even if the values are the same as last time. Don't report a
                // duplicate set of values to save bandwidth.
                if (sensorEvent.values[0] == lastValues[0] &&
                        sensorEvent.values[1] == lastValues[1] &&
                        sensorEvent.values[2] == lastValues[2]) {
                    return;
                }
                else {
                    lastValues[0] = sensorEvent.values[0];
                    lastValues[1] = sensorEvent.values[1];
                    lastValues[2] = sensorEvent.values[2];
                }

                int x = 0;
                int y = 1;
                int z = 2;
                int xFactor = 1;
                int yFactor = 1;
                int zFactor = 1;

                if (needsDeviceOrientationCorrection) {
                    int deviceRotation = activityContext.getWindowManager().getDefaultDisplay().getRotation();
                    switch (deviceRotation) {
                        case Surface.ROTATION_0:
                        case Surface.ROTATION_180:
                            x = 0;
                            y = 2;
                            z = 1;
                            break;

                        case Surface.ROTATION_90:
                        case Surface.ROTATION_270:
                            x = 1;
                            y = 2;
                            z = 0;
                            break;
                    }

                    switch (deviceRotation) {
                        case Surface.ROTATION_0:
                            zFactor = -1;
                            break;
                        case Surface.ROTATION_90:
                            xFactor = -1;
                            zFactor = -1;
                            break;
                        case Surface.ROTATION_180:
                            xFactor = -1;
                            break;
                        case Surface.ROTATION_270:
                            break;
                    }
                }

                if (motionType == MoonBridge.LI_MOTION_TYPE_GYRO) {
                    // Convert from rad/s to deg/s
                    conn.sendControllerMotionEvent((byte) controllerNumber,
                            motionType,
                            sensorEvent.values[x] * xFactor * 57.2957795f,
                            sensorEvent.values[y] * yFactor * 57.2957795f,
                            sensorEvent.values[z] * zFactor * 57.2957795f);
                }
                else {
                    // Pass m/s^2 directly without conversion
                    conn.sendControllerMotionEvent((byte) controllerNumber,
                            motionType,
                            sensorEvent.values[x] * xFactor,
                            sensorEvent.values[y] * yFactor,
                            sensorEvent.values[z] * zFactor);
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
    }

    public void handleSetMotionEventState(final short controllerNumber, final byte motionType, short reportRateHz) {
        if (stopped) {
            return;
        }

        LimeLog.debug("Host asks for " + (motionType == MoonBridge.LI_MOTION_TYPE_GYRO ? "gyro" : "accel") +
                " at " + reportRateHz + " Hz from controller " + controllerNumber);

        // Report rate is restricted to <= 200 Hz without the HIGH_SAMPLING_RATE_SENSORS permission
        reportRateHz = (short) Math.min(200, reportRateHz);

        for (int i = 0; i < inputDeviceContexts.size() + usbDeviceContexts.size(); i++) {
            InputDeviceContext deviceContext;
            if (i < inputDeviceContexts.size()) {
                deviceContext = inputDeviceContexts.valueAt(i);
            } else {
                deviceContext = usbDeviceContexts.valueAt(i - inputDeviceContexts.size());
            }

            if (deviceContext.controllerNumber == controllerNumber) {
                // Store the desired report rate even if we don't have sensors. In some cases,
                // input devices can be reconfigured at runtime which results in a change where
                // sensors disappear and reappear. By storing the desired report rate, we can
                // reapply the desired motion sensor configuration after they reappear.
                switch (motionType) {
                    case MoonBridge.LI_MOTION_TYPE_ACCEL:
                        deviceContext.accelReportRateHz = reportRateHz;
                        break;
                    case MoonBridge.LI_MOTION_TYPE_GYRO:
                        deviceContext.gyroReportRateHz = reportRateHz;
                        break;
                }

                backgroundThreadHandler.removeCallbacks(deviceContext.enableSensorRunnable);

                SensorManager sm = deviceContext.sensorManager;
                if (sm == null) {
                    continue;
                }

                switch (motionType) {
                    case MoonBridge.LI_MOTION_TYPE_ACCEL:
                        if (deviceContext.accelListener != null) {
                            sm.unregisterListener(deviceContext.accelListener);
                            deviceContext.accelListener = null;
                        }

                        // Enable the accelerometer if requested
                        Sensor accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                        if (reportRateHz != 0 && accelSensor != null) {
                            deviceContext.accelListener = createSensorListener(controllerNumber, motionType, false);
                            sm.registerListener(deviceContext.accelListener, accelSensor, 1000000 / reportRateHz);
                        }
                        break;
                    case MoonBridge.LI_MOTION_TYPE_GYRO:
                        if (deviceContext.gyroListener != null) {
                            sm.unregisterListener(deviceContext.gyroListener);
                            deviceContext.gyroListener = null;
                        }

                        // Enable the gyroscope if requested
                        Sensor gyroSensor = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
                        if (reportRateHz != 0 && gyroSensor != null) {
                            deviceContext.gyroListener = createSensorListener(controllerNumber, motionType, false);
                            sm.registerListener(deviceContext.gyroListener, gyroSensor, 1000000 / reportRateHz);
                        }
                        break;
                }
                break;
            }
        }
    }

    public void handleSetControllerLED(short controllerNumber, byte r, byte g, byte b) {
        if (stopped) {
            return;
        }

        for (int i = 0; i < inputDeviceContexts.size(); i++) {
            InputDeviceContext deviceContext = inputDeviceContexts.valueAt(i);

            // Ignore input devices without an RGB LED
            if (deviceContext.controllerNumber == controllerNumber && deviceContext.hasRgbLed) {
                // Convert the RGB components into the integer value that LightState uses
                deviceContext.ledArgbValue = 0xFF000000 | ((r << 16) & 0xFF0000) | ((g << 8) & 0xFF00) | (b & 0xFF);

                // LightsManager calls can block or throw; run them on the background thread
                // (upstream moonlight-android abde6021)
                backgroundThreadHandler.removeCallbacks(deviceContext.setLedStateRunnable);
                backgroundThreadHandler.post(deviceContext.setLedStateRunnable);
            }
        }
    }

    public boolean handleButtonUp(KeyEvent event) {
        InputDeviceContext context = getContextForEvent(event);
        if (context == null) {
            return true;
        }

        int keyCode = handleRemapping(context, event);
        if (keyCode < 0) {
            return (keyCode == REMAP_CONSUME);
        }

        if (prefConfig.flipFaceButtons) {
            keyCode = handleFlipFaceButtons(keyCode);
        }

        // If the button hasn't been down long enough, sleep for a bit before sending the up event
        // This allows "instant" button presses (like OUYA's virtual menu button) to work. This
        // path should not be triggered during normal usage.
        int buttonDownTime = (int)(event.getEventTime() - event.getDownTime());
        if (buttonDownTime < ControllerHandler.MINIMUM_BUTTON_DOWN_TIME_MS)
        {
            // Since our sleep time is so short (<= 25 ms), it shouldn't cause a problem doing this
            // in the UI thread.
            try {
                Thread.sleep(ControllerHandler.MINIMUM_BUTTON_DOWN_TIME_MS - buttonDownTime);
            } catch (InterruptedException e) {
                e.printStackTrace();

                // InterruptedException clears the thread's interrupt status. Since we can't
                // handle that here, we will re-interrupt the thread to set the interrupt
                // status back to true.
                Thread.currentThread().interrupt();
            }
        }

        switch (keyCode) {
        case KeyEvent.KEYCODE_BUTTON_MODE:
            context.inputMap &= ~ControllerPacket.SPECIAL_BUTTON_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_START:
        case KeyEvent.KEYCODE_MENU:
            context.startUpTime = event.getEventTime();
            // Sometimes we'll get a spurious key up event on controller disconnect.
            // Make sure it's real by checking that the key is actually down before taking
            // any action.
            if ((context.inputMap & ControllerPacket.PLAY_FLAG) != 0 &&
                    context.startUpTime - context.startDownTime > ControllerHandler.START_DOWN_TIME_MOUSE_MODE_MS) {
                if (prefConfig.enableBackMenu && context.backMenuPending){
                    //todo 展示快捷菜单
                    context.backMenuPending = false;
                    gestures.showGameMenu(context);
                } else if (prefConfig.mouseEmulation) {
                    context.toggleMouseEmulation();
                }
            }
            context.inputMap &= ~ControllerPacket.PLAY_FLAG;
            break;
        case KeyEvent.KEYCODE_BACK:
            if (prefConfig.backAsGuide) {
                context.inputMap &= ~ControllerPacket.SPECIAL_BUTTON_FLAG;
                break;
            }
        case KeyEvent.KEYCODE_BUTTON_SELECT:
            context.inputMap &= ~ControllerPacket.BACK_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_LEFT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_RIGHT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.UP_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~ControllerPacket.DOWN_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.UP_FLAG | ControllerPacket.LEFT_FLAG);
            break;
        case KeyEvent.KEYCODE_DPAD_UP_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.UP_FLAG | ControllerPacket.RIGHT_FLAG);
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG);
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap &= ~(ControllerPacket.DOWN_FLAG | ControllerPacket.RIGHT_FLAG);
            break;
        case KeyEvent.KEYCODE_BUTTON_B:
            context.inputMap &= ~ControllerPacket.B_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_CENTER:
        case KeyEvent.KEYCODE_BUTTON_A:
            context.inputMap &= ~ControllerPacket.A_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_X:
            context.inputMap &= ~ControllerPacket.X_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_Y:
            context.inputMap &= ~ControllerPacket.Y_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L1:
            context.inputMap &= ~ControllerPacket.LB_FLAG;
            context.lastLbUpTime = event.getEventTime();
            break;
        case KeyEvent.KEYCODE_BUTTON_R1:
            context.inputMap &= ~ControllerPacket.RB_FLAG;
            context.lastRbUpTime = event.getEventTime();
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBL:
            context.inputMap &= ~ControllerPacket.LS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBR:
            context.inputMap &= ~ControllerPacket.RS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_MEDIA_RECORD: // Xbox Series X Share button
            context.inputMap &= ~ControllerPacket.MISC_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_1: // PS4/PS5 touchpad button (prior to 4.10)
            context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L2:
            if (context.leftTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.leftTrigger = 0;
            break;
        case KeyEvent.KEYCODE_BUTTON_R2:
            if (context.rightTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.rightTrigger = 0;
            break;
        case KeyEvent.KEYCODE_UNKNOWN:
            // Paddles aren't mapped in any of the Android key layout files,
            // so we need to handle the evdev key codes directly.
            if (context.hasPaddles) {
                switch (event.getScanCode()) {
                    case 0x2c4: // BTN_TRIGGER_HAPPY5
                        context.inputMap &= ~ControllerPacket.PADDLE1_FLAG;
                        break;
                    case 0x2c5: // BTN_TRIGGER_HAPPY6
                        context.inputMap &= ~ControllerPacket.PADDLE2_FLAG;
                        break;
                    case 0x2c6: // BTN_TRIGGER_HAPPY7
                        context.inputMap &= ~ControllerPacket.PADDLE3_FLAG;
                        break;
                    case 0x2c7: // BTN_TRIGGER_HAPPY8
                        context.inputMap &= ~ControllerPacket.PADDLE4_FLAG;
                        break;
                    default:
                        return false;
                }
            }
            else {
                return false;
            }
            break;
        default:
            return false;
        }

        // Check if we're emulating the select button
        if ((context.emulatingButtonFlags & ControllerHandler.EMULATING_SELECT) != 0)
        {
            // If either start or LB is up, select comes up too
            if ((context.inputMap & ControllerPacket.PLAY_FLAG) == 0 ||
                (context.inputMap & ControllerPacket.LB_FLAG) == 0)
            {
                context.inputMap &= ~ControllerPacket.BACK_FLAG;

                context.emulatingButtonFlags &= ~ControllerHandler.EMULATING_SELECT;
            }
        }

        // Check if we're emulating the special button
        if ((context.emulatingButtonFlags & ControllerHandler.EMULATING_SPECIAL) != 0)
        {
            // If either start or select and RB is up, the special button comes up too
            if ((context.inputMap & ControllerPacket.PLAY_FLAG) == 0 ||
                ((context.inputMap & ControllerPacket.BACK_FLAG) == 0 &&
                 (context.inputMap & ControllerPacket.RB_FLAG) == 0))
            {
                context.inputMap &= ~ControllerPacket.SPECIAL_BUTTON_FLAG;

                context.emulatingButtonFlags &= ~ControllerHandler.EMULATING_SPECIAL;
            }
        }

        // Check if we're emulating the touchpad button
        if ((context.emulatingButtonFlags & ControllerHandler.EMULATING_TOUCHPAD) != 0)
        {
            // If either select or LB is up, touchpad comes up too
            if ((context.inputMap & ControllerPacket.BACK_FLAG) == 0 ||
                    (context.inputMap & ControllerPacket.LB_FLAG) == 0)
            {
                context.inputMap &= ~ControllerPacket.TOUCHPAD_FLAG;

                context.emulatingButtonFlags &= ~ControllerHandler.EMULATING_TOUCHPAD;
            }
        }

        sendControllerInputPacket(context);

        if (context.pendingExit && context.inputMap == 0) {
            // All buttons from the quit combo are lifted. Finish the activity now.
            activityContext.finish();
        }

        return true;
    }

    public boolean handleButtonDown(KeyEvent event) {
        InputDeviceContext context = getContextForEvent(event);
        if (context == null) {
            return true;
        }

        // Latency test mode: time face-button presses against the stream's reaction
        if (event.getRepeatCount() == 0 && com.limelight.utils.LatencyTester.isEnabled()) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_BUTTON_A:
                case KeyEvent.KEYCODE_BUTTON_B:
                case KeyEvent.KEYCODE_BUTTON_X:
                case KeyEvent.KEYCODE_BUTTON_Y:
                    com.limelight.utils.LatencyTester.onButtonDown(event.getEventTime());
                    break;
                default:
                    break;
            }
        }

        int keyCode = handleRemapping(context, event);
        if (keyCode < 0) {
            return (keyCode == REMAP_CONSUME);
        }

        if (prefConfig.flipFaceButtons) {
            keyCode = handleFlipFaceButtons(keyCode);
        }

        switch (keyCode) {
        case KeyEvent.KEYCODE_BUTTON_MODE:
            context.hasMode = true;
            context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_START:
        case KeyEvent.KEYCODE_MENU:
            if (event.getRepeatCount() == 0) {
                context.startDownTime = event.getEventTime();
                if (context.startDownTime - context.startUpTime <= ControllerHandler.QUICK_MENU_FIRST_STAGE_MS) {
                    context.backMenuPending = true;
                } else {
                    context.backMenuPending = false;
                }
            }
            context.inputMap |= ControllerPacket.PLAY_FLAG;
            break;
        case KeyEvent.KEYCODE_BACK:
            if (prefConfig.backAsGuide) {
                context.hasSelect = true;
                context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;
                break;
            }
        case KeyEvent.KEYCODE_BUTTON_SELECT:
            context.hasSelect = true;
            context.inputMap |= ControllerPacket.BACK_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_LEFT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_RIGHT:
            if (context.hatXAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.UP_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN:
            if (context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.DOWN_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.UP_FLAG | ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_UP_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.UP_FLAG | ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_LEFT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.DOWN_FLAG | ControllerPacket.LEFT_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_DOWN_RIGHT:
            if (context.hatXAxisUsed && context.hatYAxisUsed) {
                // Suppress this duplicate event if we have a hat
                return true;
            }
            context.inputMap |= ControllerPacket.DOWN_FLAG | ControllerPacket.RIGHT_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_B:
            context.inputMap |= ControllerPacket.B_FLAG;
            break;
        case KeyEvent.KEYCODE_DPAD_CENTER:
        case KeyEvent.KEYCODE_BUTTON_A:
            context.inputMap |= ControllerPacket.A_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_X:
            context.inputMap |= ControllerPacket.X_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_Y:
            context.inputMap |= ControllerPacket.Y_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L1:
            context.inputMap |= ControllerPacket.LB_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_R1:
            context.inputMap |= ControllerPacket.RB_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBL:
            context.inputMap |= ControllerPacket.LS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_THUMBR:
            context.inputMap |= ControllerPacket.RS_CLK_FLAG;
            break;
        case KeyEvent.KEYCODE_MEDIA_RECORD: // Xbox Series X Share button
            context.inputMap |= ControllerPacket.MISC_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_1: // PS4/PS5 touchpad button (prior to 4.10)
            context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;
            break;
        case KeyEvent.KEYCODE_BUTTON_L2:
            if (context.leftTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.leftTrigger = (byte)0xFF;
            break;
        case KeyEvent.KEYCODE_BUTTON_R2:
            if (context.rightTriggerAxisUsed) {
                // Suppress this digital event if an analog trigger is active
                return true;
            }
            context.rightTrigger = (byte)0xFF;
            break;
        case KeyEvent.KEYCODE_UNKNOWN:
            // Paddles aren't mapped in any of the Android key layout files,
            // so we need to handle the evdev key codes directly.
            if (context.hasPaddles) {
                switch (event.getScanCode()) {
                    case 0x2c4: // BTN_TRIGGER_HAPPY5
                        context.inputMap |= ControllerPacket.PADDLE1_FLAG;
                        break;
                    case 0x2c5: // BTN_TRIGGER_HAPPY6
                        context.inputMap |= ControllerPacket.PADDLE2_FLAG;
                        break;
                    case 0x2c6: // BTN_TRIGGER_HAPPY7
                        context.inputMap |= ControllerPacket.PADDLE3_FLAG;
                        break;
                    case 0x2c7: // BTN_TRIGGER_HAPPY8
                        context.inputMap |= ControllerPacket.PADDLE4_FLAG;
                        break;
                    default:
                        return false;
                }
            }
            else {
                return false;
            }
            break;
        default:
            return false;
        }

        // Start+Back+LB+RB is the quit combo
        if (context.inputMap == (ControllerPacket.BACK_FLAG | ControllerPacket.PLAY_FLAG |
                                 ControllerPacket.LB_FLAG | ControllerPacket.RB_FLAG)) {
            // Wait for the combo to lift and then finish the activity
            context.pendingExit = true;
        }

        // Start+LB acts like select for controllers with one button
        if (!context.hasSelect) {
            if (context.inputMap == (ControllerPacket.PLAY_FLAG | ControllerPacket.LB_FLAG) ||
                    (context.inputMap == ControllerPacket.PLAY_FLAG &&
                            event.getEventTime() - context.lastLbUpTime <= MAXIMUM_BUMPER_UP_DELAY_MS))
            {
                context.inputMap &= ~(ControllerPacket.PLAY_FLAG | ControllerPacket.LB_FLAG);
                context.inputMap |= ControllerPacket.BACK_FLAG;

                context.emulatingButtonFlags |= ControllerHandler.EMULATING_SELECT;
            }
        }
        else if (context.needsClickpadEmulation) {
            // Select+LB acts like the clickpad when we're faking a PS4 controller for motion support
            if (context.inputMap == (ControllerPacket.BACK_FLAG | ControllerPacket.LB_FLAG) ||
                    (context.inputMap == ControllerPacket.BACK_FLAG &&
                            event.getEventTime() - context.lastLbUpTime <= MAXIMUM_BUMPER_UP_DELAY_MS))
            {
                context.inputMap &= ~(ControllerPacket.BACK_FLAG | ControllerPacket.LB_FLAG);
                context.inputMap |= ControllerPacket.TOUCHPAD_FLAG;

                context.emulatingButtonFlags |= ControllerHandler.EMULATING_TOUCHPAD;
            }
        }

        // If there is a physical select button, we'll use Start+Select as the special button combo
        // otherwise we'll use Start+RB.
        if (!context.hasMode) {
            if (context.hasSelect) {
                if (context.inputMap == (ControllerPacket.PLAY_FLAG | ControllerPacket.BACK_FLAG)) {
                    context.inputMap &= ~(ControllerPacket.PLAY_FLAG | ControllerPacket.BACK_FLAG);
                    context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;

                    context.emulatingButtonFlags |= ControllerHandler.EMULATING_SPECIAL;
                }
            }
            else {
                if (context.inputMap == (ControllerPacket.PLAY_FLAG | ControllerPacket.RB_FLAG) ||
                        (context.inputMap == ControllerPacket.PLAY_FLAG &&
                                event.getEventTime() - context.lastRbUpTime <= MAXIMUM_BUMPER_UP_DELAY_MS))
                {
                    context.inputMap &= ~(ControllerPacket.PLAY_FLAG | ControllerPacket.RB_FLAG);
                    context.inputMap |= ControllerPacket.SPECIAL_BUTTON_FLAG;

                    context.emulatingButtonFlags |= ControllerHandler.EMULATING_SPECIAL;
                }
            }
        }

        // We don't need to send repeat key down events, but the platform
        // sends us events that claim to be repeats but they're from different
        // devices, so we just send them all and deal with some duplicates.
        sendControllerInputPacket(context);
        return true;
    }

    @Override
    public void reportControllerState(int controllerId, int buttonFlags,
                                      float leftStickX, float leftStickY,
                                      float rightStickX, float rightStickY,
                                      float leftTrigger, float rightTrigger) {
        UsbDeviceContext context = usbDeviceContexts.get(controllerId);
        if (context == null) {
            return;
        }

        // Start held and released: the game menu (second press of a double press) or the mouse mode,
        // as for a gamepad driven by the system
        boolean startDown = (buttonFlags & ControllerPacket.PLAY_FLAG) != 0;
        boolean startWasDown = (context.inputMap & ControllerPacket.PLAY_FLAG) != 0;
        if (startDown && !startWasDown) {
            context.startDownTime = SystemClock.uptimeMillis();
            context.backMenuPending = context.startDownTime - context.startUpTime <= QUICK_MENU_FIRST_STAGE_MS;
        }
        else if (!startDown && startWasDown) {
            context.startUpTime = SystemClock.uptimeMillis();
            if (context.startUpTime - context.startDownTime > START_DOWN_TIME_MOUSE_MODE_MS) {
                if (prefConfig.enableBackMenu && context.backMenuPending) {
                    context.backMenuPending = false;
                    mainThreadHandler.post(() -> gestures.showGameMenu(context));
                }
                else if (prefConfig.mouseEmulation) {
                    mainThreadHandler.post(context::toggleMouseEmulation);
                }
            }
        }

        Vector2d leftStickVector = populateCachedVector(leftStickX, leftStickY);

        handleDeadZone(leftStickVector, context.leftStickDeadzoneRadius);

        context.leftStickX = (short) (leftStickVector.getX() * 0x7FFE);
        context.leftStickY = (short) (-leftStickVector.getY() * 0x7FFE);

        Vector2d rightStickVector = populateCachedVector(rightStickX, rightStickY);

        handleDeadZone(rightStickVector, context.rightStickDeadzoneRadius);

        context.rightStickX = (short) (rightStickVector.getX() * 0x7FFE);
        context.rightStickY = (short) (-rightStickVector.getY() * 0x7FFE);

        if (leftTrigger <= context.triggerDeadzone) {
            leftTrigger = 0;
        }
        if (rightTrigger <= context.triggerDeadzone) {
            rightTrigger = 0;
        }

        context.leftTrigger = (byte)(leftTrigger * 0xFF);
        context.rightTrigger = (byte)(rightTrigger * 0xFF);

        context.inputMap = buttonFlags;

        sendControllerInputPacket(context);
    }

    @Override
    public void reportControllerMotion(int controllerId, byte motionType, float motionX, float motionY, float motionZ) {
        GenericControllerContext context = usbDeviceContexts.get(controllerId);
        if (context == null) {
            return;
        }

        conn.sendControllerMotionEvent((byte)context.controllerNumber, motionType, motionX, motionY, motionZ);
    }

    // USB driver thread. The first report brings the connect card, later ones refresh the level and warn when low.
    @Override
    public void reportControllerBattery(int controllerId, byte state, byte percentage) {
        UsbDeviceContext context = usbDeviceContexts.get(controllerId);
        if (context == null) {
            return;
        }
        if (!context.usbBatteryKnown) {
            context.noticePending = notices != null;
        }
        context.usbBatteryKnown = true;
        context.usbBatteryState = state;
        context.usbBatteryPercent = percentage;
        reportBtBattery(context, "USB " + (percentage & 0xFF) + "%", state, percentage, true);
    }

    @Override
    public void deviceRemoved(AbstractController controller) {
        UsbDeviceContext context = usbDeviceContexts.get(controller.getControllerId());
        if (context != null) {
            LimeLog.info("Removed controller: "+controller.getControllerId());
            if (notices != null) {
                int key = noticeKey(context);
                mainThreadHandler.post(() -> notices.dismiss(key));
            }
            releaseControllerNumber(context);
            context.destroy();
            usbDeviceContexts.remove(controller.getControllerId());
        }
    }

    @Override
    public void deviceAdded(AbstractController controller) {
        if (stopped) {
            return;
        }

        UsbDeviceContext context = createUsbDeviceContextForDevice(controller);
        usbDeviceContexts.put(controller.getControllerId(), context);
    }

    class GenericControllerContext implements GameInputDevice{
        public int id;
        public boolean external;

        public int vendorId;
        public int productId;

        public float leftStickDeadzoneRadius;
        public float rightStickDeadzoneRadius;
        public float triggerDeadzone;

        public boolean assignedControllerNumber;
        public boolean reservedControllerNumber;
        public short controllerNumber;

        public int inputMap = 0;
        public byte leftTrigger = 0x00;
        public byte rightTrigger = 0x00;
        public short rightStickX = 0x0000;
        public short rightStickY = 0x0000;
        public short leftStickX = 0x0000;
        public short leftStickY = 0x0000;

        public boolean mouseEmulationActive;
        public boolean mouseEmulationXDown = false;
        public int mouseEmulationPixelMultiplier = 1;

        public int mouseEmulationLastInputMap;
        // Fractional movement carried between reports, one accumulator per purpose
        final MouseEmulationAccumulator mouseEmulationMove = new MouseEmulationAccumulator();
        final MouseEmulationAccumulator mouseEmulationScroll = new MouseEmulationAccumulator();

        public final Runnable mouseEmulationRunnable = new Runnable() {
            @Override
            public void run() {
                if (!mouseEmulationActive) {
                    return;
                }

                GenericControllerContext ctx = GenericControllerContext.this;
                // Holding LT scrolls faster
                boolean fastScroll = (leftTrigger & 0xFF) > 0;

                // Send mouse events from analog sticks
                if (prefConfig.analogStickForScrolling == PreferenceConfiguration.AnalogStickForScrolling.RIGHT) {
                    sendEmulatedMouseMove(ctx, leftStickX, leftStickY);
                    sendEmulatedMouseScroll(ctx, rightStickX, rightStickY, fastScroll);
                }
                else if (prefConfig.analogStickForScrolling == PreferenceConfiguration.AnalogStickForScrolling.LEFT) {
                    sendEmulatedMouseMove(ctx, rightStickX, rightStickY);
                    sendEmulatedMouseScroll(ctx, leftStickX, leftStickY, fastScroll);
                }
                else {
                    sendEmulatedMouseMove(ctx, leftStickX, leftStickY);
                    sendEmulatedMouseMove(ctx, rightStickX, rightStickY);
                }

                // Requeue the callback
                mainThreadHandler.postDelayed(this, MOUSE_EMULATION_REPORT_PERIOD_MS);
            }
        };

        @Override
        public List<GameMenu.MenuOption> getGameMenuOptions() {
            List<GameMenu.MenuOption> options = new ArrayList<>();
            options.add(new GameMenu.MenuOption(activityContext.getString(mouseEmulationActive ?
                    R.string.game_menu_toggle_mouse_off : R.string.game_menu_toggle_mouse_on),
                    true, () -> toggleMouseEmulation()));

            return options;
        }

        public void toggleMouseEmulation() {
            mainThreadHandler.removeCallbacks(mouseEmulationRunnable);
            mouseEmulationActive = !mouseEmulationActive;
            mouseEmulationMove.reset();
            mouseEmulationScroll.reset();
            Toast.makeText(activityContext, "Mouse emulation is: " + (mouseEmulationActive ? "ON" : "OFF"), Toast.LENGTH_SHORT).show();

            if (mouseEmulationActive) {
                mainThreadHandler.postDelayed(mouseEmulationRunnable, MOUSE_EMULATION_REPORT_PERIOD_MS);
            }
        }

        public void destroy() {
            mouseEmulationActive = false;
            mainThreadHandler.removeCallbacks(mouseEmulationRunnable);
        }

        public void sendControllerArrival() {}

    }

    class InputDeviceContext extends GenericControllerContext {
        public String name;
        public short lowFreqMotor, highFreqMotor;
        public short leftTriggerMotor, rightTriggerMotor;
        // Adaptive trigger effects played on the trigger motors (updateTriggerEffects). Main thread: the effects, the
        // trigger positions they were last worked out for, when a running tick ends. The levels: guarded by rumbleLock
        AdaptiveTriggerEffect leftTriggerEffect = AdaptiveTriggerEffect.OFF, rightTriggerEffect = AdaptiveTriggerEffect.OFF;
        int leftEffectPosition, rightEffectPosition;
        long leftTickUntilMs, rightTickUntilMs;
        short leftEffectMotor, rightEffectMotor;

        // Coalesced rumble state, guarded by rumbleLock. Invariant: rumbleDirty => rumbleTimerArmed.
        final Object rumbleLock = new Object();
        boolean rumbleDirty, rumbleTimerArmed;
        short sentLowFreqMotor, sentHighFreqMotor, sentLeftTriggerMotor, sentRightTriggerMotor;
        long rumbleSentAtMs = -1000;
        // Rumble through the Bluetooth stack (BluetoothHidRumble); btReport == null means "not on that path"
        public volatile BluetoothDevice btDevice;
        public volatile BluetoothHidRumble.ReportFormat btReport;
        // Rumble thread only
        int btFailures;
        int btSendGeneration;
        boolean btRumbleAnnounced, btPreludeDone;
        final Runnable rumbleFlushRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (rumbleLock) {
                    rumbleTimerArmed = false;
                }
                flushPendingRumble(InputDeviceContext.this);
            }
        };

        public SensorManager sensorManager;
        public SensorEventListener gyroListener;
        public short gyroReportRateHz;
        public SensorEventListener accelListener;
        public short accelReportRateHz;

        public InputDevice inputDevice;

        public boolean hasRgbLed;
        public LightsManager.LightsSession lightsSession;
        public int ledArgbValue;

        // These are BatteryState values, not Moonlight values
        public int lastReportedBatteryStatus;
        public float lastReportedBatteryCapacity;
        public boolean btBatteryLogged;
        volatile boolean logNextBattery;
        public volatile BluetoothGattBattery btBattery;
        // Read through the Bluetooth packet log (rawReportPads); the charge byte of the last report, -1 before the first
        volatile boolean rawReports;
        volatile int rawBatteryStatus = -1;
        boolean rawBatteryDistrustLogged;
        // Reader thread: when the next motion events are due
        long rawAccelDueNs, rawGyroDueNs;

        // On-screen card (GamepadNoticeOverlay). noticePending: the connect card is waiting for a battery reading
        volatile boolean noticePending;
        boolean noticeShown;
        volatile int batteryPercent = BatteryDrawable.LEVEL_UNKNOWN;
        volatile boolean batteryCharging;
        // Background thread: 0 not warned, 1 warned at the low level, 2 at the critical level
        int lowBatteryWarnedStage;
        // Background thread, inferChargingState(): the lowest level seen while draining, the highest while
        // charging, whether the level says "charger", and a charger card not yet shown
        int chargeFloorPercent = -1, chargeCeilingPercent = -1;
        boolean chargingByLevel, chargerCardDue;
        // When the pad appeared (onInputDeviceAdded), 0 once its readings have settled; the placeholder seen meanwhile
        volatile long attachedAtMs;
        int provisionalPercent = -1;
        // Last value written to the log, so every change is logged once
        byte lastBtBatteryState = -1;
        float lastBtBatteryCapacity = Float.NaN;
        final Runnable noticeTimeoutRunnable = () -> showGamepadNotice(this, GamepadNoticeOverlay.REASON_CONNECTED);

        public int leftStickXAxis = -1;
        public int leftStickYAxis = -1;

        public int rightStickXAxis = -1;
        public int rightStickYAxis = -1;

        public int leftTriggerAxis = -1;
        public int rightTriggerAxis = -1;
        public boolean triggersIdleNegative;
        public boolean leftTriggerAxisUsed, rightTriggerAxisUsed;

        public int hatXAxis = -1;
        public int hatYAxis = -1;
        public boolean hatXAxisUsed, hatYAxisUsed;

        InputDevice.MotionRange touchpadXRange;
        InputDevice.MotionRange touchpadYRange;
        InputDevice.MotionRange touchpadPressureRange;

        public boolean isNonStandardDualShock4;
        public boolean usesLinuxGamepadStandardFaceButtons;
        public boolean isNonStandardXboxBtController;
        public boolean isServal;
        public boolean backIsStart;
        public boolean modeIsSelect;
        public boolean searchIsMode;
        public boolean ignoreBack;
        public boolean hasJoystickAxes;
        public boolean pendingExit;
        public boolean isDualShockStandaloneTouchpad;

        public int emulatingButtonFlags = 0;
        public boolean hasSelect;
        public boolean hasMode;
        public boolean hasPaddles;
        public boolean hasShare;
        public boolean needsClickpadEmulation;

        // Used for OUYA bumper state tracking since they force all buttons
        // up when the OUYA button goes down. We watch the last time we get
        // a bumper up and compare that to our maximum delay when we receive
        // a Start button press to see if we should activate one of our
        // emulated button combos.
        public long lastLbUpTime = 0;
        public long lastRbUpTime = 0;

        public long startDownTime = 0;
        public long startUpTime = 0;
        public boolean backMenuPending = false;

        public final Runnable batteryStateUpdateRunnable = new Runnable() {
            @Override
            public void run() {
                sendControllerBatteryPacket(InputDeviceContext.this);

                // Requeue the callback
                backgroundThreadHandler.postDelayed(this, BATTERY_RECHECK_INTERVAL_MS);
            }
        };

        public final Runnable enableSensorRunnable = new Runnable() {
            @Override
            public void run() {
                // Turn back on any sensors that should be reporting but are currently unregistered
                if (accelReportRateHz != 0 && accelListener == null) {
                    handleSetMotionEventState(controllerNumber, MoonBridge.LI_MOTION_TYPE_ACCEL, accelReportRateHz);
                }
                if (gyroReportRateHz != 0 && gyroListener == null) {
                    handleSetMotionEventState(controllerNumber, MoonBridge.LI_MOTION_TYPE_GYRO, gyroReportRateHz);
                }
            }
        };

        boolean usesBtHid() {
            return btReport != null;
        }

        boolean btHidHasTriggerMotors() {
            BluetoothHidRumble.ReportFormat format = btReport;
            return format != null && format.hasTriggerMotors();
        }

        @Override
        public void destroy() {
            super.destroy();

            BluetoothGattBattery battery = btBattery;
            btBattery = null;
            if (battery != null) {
                battery.close();
            }
            rawReports = false;
            rawReportPads.remove(this);

            mainThreadHandler.removeCallbacks(noticeTimeoutRunnable);
            noticePending = false;

            backgroundThreadHandler.removeCallbacks(rumbleFlushRunnable);
            synchronized (rumbleLock) {
                rumbleDirty = false;
                rumbleTimerArmed = false;
            }

            backgroundThreadHandler.removeCallbacks(enableSensorRunnable);

            if (gyroListener != null) {
                sensorManager.unregisterListener(gyroListener);
            }
            if (accelListener != null) {
                sensorManager.unregisterListener(accelListener);
            }

            if (lightsSession != null) {
                try {
                    lightsSession.close();
                } catch (RuntimeException e) {
                    LimeLog.warning("Error closing LightsSession: " + e.getMessage());
                }
            }

            backgroundThreadHandler.removeCallbacks(batteryStateUpdateRunnable);
            backgroundThreadHandler.removeCallbacks(setLedStateRunnable);
        }

        public final Runnable setLedStateRunnable = new Runnable() {
            @Override
            public void run() {
                LightState lightState = new LightState.Builder().setColor(ledArgbValue).build();

                // Set the RGB value for each RGB-controllable LED on the device
                boolean hasRgbLight = false;
                LightsRequest.Builder lightsRequestBuilder = new LightsRequest.Builder();
                for (Light light : inputDevice.getLightsManager().getLights()) {
                    if (light.hasRgbControl()) {
                        lightsRequestBuilder.addLight(light, lightState);
                        hasRgbLight = true;
                    }
                }

                if (hasRgbLight) {
                    // Create a new light session if one doesn't already exist
                    if (lightsSession == null) {
                        lightsSession = inputDevice.getLightsManager().openSession();
                    }

                    // Apply the LED changes
                    lightsSession.requestLights(lightsRequestBuilder.build());
                }
            }
        };

        @Override
        public void sendControllerArrival() {
            byte type;
            switch (inputDevice.getVendorId()) {
                case 0x045e: // Microsoft
                    type = MoonBridge.LI_CTYPE_XBOX;
                    break;
                case 0x054c: // Sony
                    type = MoonBridge.LI_CTYPE_PS;
                    break;
                case 0x057e: // Nintendo
                    type = MoonBridge.LI_CTYPE_NINTENDO;
                    break;
                default:
                    // Consult SDL's controller type list to see if it knows
                    type = MoonBridge.guessControllerType(inputDevice.getVendorId(), inputDevice.getProductId());
                    break;
            }

            int supportedButtonFlags = 0;
            for (Map.Entry<Integer, Integer> entry : ANDROID_TO_LI_BUTTON_MAP.entrySet()) {
                if (inputDevice.hasKeys(entry.getKey())[0]) {
                    supportedButtonFlags |= entry.getValue();
                }
            }

            // Add non-standard button flags that may not be mapped in the Android kl file
            if (hasPaddles) {
                supportedButtonFlags |=
                        ControllerPacket.PADDLE1_FLAG |
                        ControllerPacket.PADDLE2_FLAG |
                        ControllerPacket.PADDLE3_FLAG |
                        ControllerPacket.PADDLE4_FLAG;
            }
            if (hasShare) {
                supportedButtonFlags |= ControllerPacket.MISC_FLAG;
            }

            if (getMotionRangeForJoystickAxis(inputDevice, MotionEvent.AXIS_HAT_X) != null) {
                supportedButtonFlags |= ControllerPacket.LEFT_FLAG | ControllerPacket.RIGHT_FLAG;
            }
            if (getMotionRangeForJoystickAxis(inputDevice, MotionEvent.AXIS_HAT_Y) != null) {
                supportedButtonFlags |= ControllerPacket.UP_FLAG | ControllerPacket.DOWN_FLAG;
            }

            short capabilities = 0;

            if (usesBtHid()) {
                capabilities |= MoonBridge.LI_CCAP_RUMBLE;
                if (btHidHasTriggerMotors()) {
                    capabilities |= MoonBridge.LI_CCAP_TRIGGER_RUMBLE;
                }
            }

            // Calling InputDevice.getBatteryState() to see if a battery is present
            // performs a Binder transaction that can cause ANRs on some devices.
            // To avoid this, we will just claim we can report battery state for all
            // external gamepad devices on Android S. If it turns out that no battery
            // is actually present, we'll just report unknown battery state to the host.
            if (external) {
                capabilities |= MoonBridge.LI_CCAP_BATTERY_STATE;
            }

            if (hasRgbLed) {
                capabilities |= MoonBridge.LI_CCAP_RGB_LED;
            }

            // Report analog triggers if we have at least one trigger axis
            if (leftTriggerAxis != -1 || rightTriggerAxis != -1) {
                capabilities |= MoonBridge.LI_CCAP_ANALOG_TRIGGERS;
            }

            // Report sensors if the input device has them or we're using built-in sensors for a built-in controller
            if (sensorManager != null && sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) {
                capabilities |= MoonBridge.LI_CCAP_ACCEL;
            }
            if (sensorManager != null && sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) {
                capabilities |= MoonBridge.LI_CCAP_GYRO;
            }

            // ... or the pad's own reports are read from the Bluetooth packet log and carry them
            // A reader between two connections of a log that was served counts: the pad is announced only once
            boolean rawMotion = rawReports && prefConfig.gamepadMotionSensors && snoopReader != null
                    && (snoopReader.isConnected() || BluetoothSnoopReader.wasEverServed());
            if (rawMotion) {
                capabilities |= MoonBridge.LI_CCAP_ACCEL | MoonBridge.LI_CCAP_GYRO;
            }

            byte reportedType;
            if (type != MoonBridge.LI_CTYPE_PS && (sensorManager != null || rawMotion)) {
                // Override the detected controller type if we're emulating motion sensors on an Xbox controller
                Toast.makeText(activityContext, activityContext.getResources().getText(R.string.toast_controller_type_changed), Toast.LENGTH_LONG).show();
                reportedType = MoonBridge.LI_CTYPE_UNKNOWN;

                // Remember that we should enable the clickpad emulation combo (Select+LB) for this device
                needsClickpadEmulation = true;
            }
            else {
                // Report the true type to the host PC if we're not emulating motion sensors
                reportedType = type;
            }

            if ((inputDevice.getSources() & InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD) {
                capabilities |= MoonBridge.LI_CCAP_TOUCHPAD;

                // Use the platform API or internal heuristics to determine if this has a clickpad
                if (hasButtonUnderTouchpad(inputDevice, type)) {
                    supportedButtonFlags |= ControllerPacket.TOUCHPAD_FLAG;
                }
            }

            LimeLog.debug("Arrival of " + name + " as controller " + controllerNumber + ": type " + type + ", reported " + reportedType +
                    ", capabilities 0x" + Integer.toHexString(capabilities & 0xFFFF) + ", raw reports " + rawReports +
                    ", motion setting " + prefConfig.gamepadMotionSensors + ", packet log " +
                    (snoopReader == null ? "no reader" : snoopReader.isConnected() ? "connected" : BluetoothSnoopReader.wasEverServed() ? "reconnecting" : "never served"));
            conn.sendControllerArrivalEvent((byte)controllerNumber, getActiveControllerMask(),
                    reportedType, supportedButtonFlags, capabilities);

            // After reporting arrival to the host, send initial battery state and begin monitoring
            // Might result in stutter in pointer device input. The problem happens within Android framework,
            // Here we can only provide a workaround by disabling this option if user wishes.
            if (prefConfig.enableBatteryReport) {
                backgroundThreadHandler.post(batteryStateUpdateRunnable);
            }
        }

        public void migrateContext(InputDeviceContext oldContext) {
            // Take ownership of the sensor and light sessions
            this.lightsSession = oldContext.lightsSession;
            oldContext.lightsSession = null;
            this.ledArgbValue = oldContext.ledArgbValue;
            this.gyroReportRateHz = oldContext.gyroReportRateHz;
            this.accelReportRateHz = oldContext.accelReportRateHz;
            this.btRumbleAnnounced = oldContext.btRumbleAnnounced;
            this.btPreludeDone = oldContext.btPreludeDone;
            // The card state follows the pad
            this.noticeShown = oldContext.noticeShown;
            this.lowBatteryWarnedStage = oldContext.lowBatteryWarnedStage;
            this.batteryPercent = oldContext.batteryPercent;
            this.batteryCharging = oldContext.batteryCharging;
            this.chargeFloorPercent = oldContext.chargeFloorPercent;
            this.chargeCeilingPercent = oldContext.chargeCeilingPercent;
            this.chargingByLevel = oldContext.chargingByLevel;
            this.attachedAtMs = oldContext.attachedAtMs;
            this.provisionalPercent = oldContext.provisionalPercent;
            this.btBatteryLogged = oldContext.btBatteryLogged;
            this.lastBtBatteryState = oldContext.lastBtBatteryState;
            this.lastBtBatteryCapacity = oldContext.lastBtBatteryCapacity;
            boolean noticePending = oldContext.noticePending;

            // Don't release the controller number, because we will carry it over if it is present.
            // We also want to make sure the change is invisible to the host PC to avoid an add/remove
            // cycle for the gamepad which may break some games.
            // Carry the rumble state over: same physical gamepad, nothing to resend
            boolean pendingRumble;
            short mLow, mHigh, mLeft, mRight, sLow, sHigh, sLeft, sRight;
            long sentAt;
            synchronized (oldContext.rumbleLock) {
                pendingRumble = oldContext.rumbleDirty;
                mLow = oldContext.lowFreqMotor; mHigh = oldContext.highFreqMotor;
                mLeft = oldContext.leftTriggerMotor; mRight = oldContext.rightTriggerMotor;
                sLow = oldContext.sentLowFreqMotor; sHigh = oldContext.sentHighFreqMotor;
                sLeft = oldContext.sentLeftTriggerMotor; sRight = oldContext.sentRightTriggerMotor;
                sentAt = oldContext.rumbleSentAtMs;
            }
            synchronized (this.rumbleLock) {
                this.lowFreqMotor = mLow; this.highFreqMotor = mHigh;
                this.leftTriggerMotor = mLeft; this.rightTriggerMotor = mRight;
                this.sentLowFreqMotor = sLow; this.sentHighFreqMotor = sHigh;
                this.sentLeftTriggerMotor = sLeft; this.sentRightTriggerMotor = sRight;
                this.rumbleSentAtMs = sentAt;
                this.rumbleDirty = pendingRumble;
                if (pendingRumble) {
                    armRumbleTimerLocked(this, 0);
                }
            }

            oldContext.destroy();

            if (noticePending) {
                // The connect card was still waiting for a battery reading: keep waiting on this context
                this.noticePending = true;
                mainThreadHandler.postDelayed(noticeTimeoutRunnable, GAMEPAD_NOTICE_BATTERY_WAIT_MS);
            }

            // Copy over existing controller number state
            this.assignedControllerNumber = oldContext.assignedControllerNumber;
            this.reservedControllerNumber = oldContext.reservedControllerNumber;
            this.controllerNumber = oldContext.controllerNumber;

            // Copy state initialized in reportControllerArrival()
            this.needsClickpadEmulation = oldContext.needsClickpadEmulation;

            // Re-enable sensors on the new context
            enableSensors();

            // Refresh the LED state if it's set. We don't know if there was a pending LED state
            // callback when the context was migrated, so we'll reset it just to be safe.
            if (this.lightsSession != null) {
                backgroundThreadHandler.post(setLedStateRunnable);
            }

            // Refresh battery state and start the battery state polling again
            backgroundThreadHandler.post(batteryStateUpdateRunnable);
        }

        public void disableSensors() {
            // Stop any pending enablement
            backgroundThreadHandler.removeCallbacks(enableSensorRunnable);

            // Unregister all sensor listeners
            if (gyroListener != null) {
                sensorManager.unregisterListener(gyroListener);
                gyroListener = null;

                // Send a gyro event to ensure the virtual controller is stationary
                conn.sendControllerMotionEvent((byte) controllerNumber, MoonBridge.LI_MOTION_TYPE_GYRO, 0.f, 0.f, 0.f);
            }
            if (accelListener != null) {
                sensorManager.unregisterListener(accelListener);
                accelListener = null;

                // We leave the acceleration as-is to preserve the attitude of the controller
            }
        }

        public void enableSensors() {
            // We allow 1 second for the input device to settle before re-enabling sensors.
            // Pointer capture can cause the input device to change, which can cause
            // InputDeviceSensorManager to crash due to missing null checks on the InputDevice.
            backgroundThreadHandler.postDelayed(enableSensorRunnable, 1000);
        }
    }

    class UsbDeviceContext extends InputDeviceContext {
        public AbstractController device;
        public volatile boolean usbBatteryKnown;
        public volatile byte usbBatteryState, usbBatteryPercent;

//        @Override
//        public void destroy() {
//            super.destroy();
//
//            // Nothing for now
//        }

        @Override
        public void sendControllerArrival() {
            byte type = device.getType();
            short capabilities = device.getCapabilities();

            // Report sensors if the input device has them or we're using built-in sensors for a built-in controller
            if (type != MoonBridge.LI_CTYPE_PS && type != MoonBridge.LI_CTYPE_NINTENDO && sensorManager != null) {
                if (sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) {
                    capabilities |= MoonBridge.LI_CCAP_GYRO;
                }
                if (sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) {
                    capabilities |= MoonBridge.LI_CCAP_ACCEL;
                }

                type = MoonBridge.LI_CTYPE_UNKNOWN;
            }

            if (type != MoonBridge.LI_CTYPE_PS && (capabilities & (MoonBridge.LI_CCAP_GYRO | MoonBridge.LI_CCAP_ACCEL)) != 0) {
                activityContext.runOnUiThread(() -> {
                    Toast.makeText(activityContext, activityContext.getResources().getText(R.string.toast_controller_type_changed), Toast.LENGTH_LONG).show();
                });
            }

            conn.sendControllerArrivalEvent((byte)controllerNumber, getActiveControllerMask(),
                    type, device.getSupportedButtonFlags(), capabilities);

            // The pad reports its charge right after it connects, before the host knows it
            if (usbBatteryKnown) {
                conn.sendControllerBatteryEvent((byte) controllerNumber, usbBatteryState, usbBatteryPercent);
            }
        }
    }
}
