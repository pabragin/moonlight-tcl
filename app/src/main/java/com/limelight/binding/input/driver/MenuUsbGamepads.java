package com.limelight.binding.input.driver;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inspector.WindowInspector;

import com.limelight.Game;
import com.limelight.LimeLog;
import com.limelight.nvstream.input.ControllerPacket;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;

import java.util.ArrayList;
import java.util.List;

/**
 * Moonlight's own USB gamepad driver on the app's own screens, not only in a stream: the pad keeps working when a
 * stream starts (no hand-over from the system driver), and its charge shows in the gamepad strip of the main
 * screen (a 2.4G dongle reports it only to the driver that holds it).
 *
 * The driver service stays bound while any screen of the app is in front and for a moment after the last one
 * goes, so that moving between the app's screens (the stream included, which binds the same service) never
 * hands the pad back to the system. Out of the app the service is unbound and the pad returns to the system
 * driver, the TV's menus need it.
 *
 * In the stream the stream activity is the service's listener; on the other screens this class is, and turns the
 * pad into keys: D-pad and left stick move the focus (with key repeat), A selects, B goes back, the other buttons
 * arrive as gamepad keys (Y and Start open the action panel on the main screen), Guide opens the TV's home screen.
 * The keys go to the focused window (the activity in front or its dialog), the focus moved by hand: Android 14 refuses key injection even into the
 * app's own window without INJECT_EVENTS (seen on the TV), so the system keyboard never sees them.
 *
 * The gamepad test screen takes the raw state instead of keys (setRawListener) and drives the motors.
 */
public final class MenuUsbGamepads implements Application.ActivityLifecycleCallbacks, UsbDriverListener {

    /** A USB pad held by the driver while the app's screens are up, for the gamepad strip. */
    public static final class Pad {
        public final int controllerId;
        public final String name;
        public final int vendorId, productId;
        /** ControllerPacket flags of the buttons the pad has */
        public final int supportedButtons;
        /** BatteryDrawable.LEVEL_UNKNOWN (-1) until the pad has reported */
        public int percent = -1;
        public boolean charging;

        Pad(int controllerId, String name, int vendorId, int productId, int supportedButtons) {
            this.supportedButtons = supportedButtons;
            this.controllerId = controllerId;
            this.name = name;
            this.vendorId = vendorId;
            this.productId = productId;
        }
    }

    private static final long UNBIND_DELAY_MS = 1500;
    private static final long REPEAT_FIRST_MS = 400;
    private static final long REPEAT_NEXT_MS = 90;
    private static final float STICK_ON = 0.6f;
    private static final float STICK_OFF = 0.4f;
    private static final float TRIGGER_ON = 0.5f;
    private static final float TRIGGER_OFF = 0.3f;

    // Gamepad button → key on the app's screens
    private static final int[][] BUTTON_KEYS = {
            {ControllerPacket.A_FLAG, KeyEvent.KEYCODE_DPAD_CENTER},
            {ControllerPacket.B_FLAG, KeyEvent.KEYCODE_BACK},
            {ControllerPacket.X_FLAG, KeyEvent.KEYCODE_BUTTON_X},
            {ControllerPacket.Y_FLAG, KeyEvent.KEYCODE_BUTTON_Y},
            {ControllerPacket.PLAY_FLAG, KeyEvent.KEYCODE_BUTTON_START},
            {ControllerPacket.BACK_FLAG, KeyEvent.KEYCODE_BUTTON_SELECT},
            {ControllerPacket.LB_FLAG, KeyEvent.KEYCODE_BUTTON_L1},
            {ControllerPacket.RB_FLAG, KeyEvent.KEYCODE_BUTTON_R1},
            {ControllerPacket.LS_CLK_FLAG, KeyEvent.KEYCODE_BUTTON_THUMBL},
            {ControllerPacket.RS_CLK_FLAG, KeyEvent.KEYCODE_BUTTON_THUMBR},
    };

    /** The gamepad test screen: raw state instead of keys. Main thread. */
    public interface RawListener {
        void onUsbPadState(int controllerId, int buttonFlags, float leftStickX, float leftStickY,
                           float rightStickX, float rightStickY, float leftTrigger, float rightTrigger);

        void onUsbPadMotion(int controllerId, byte motionType, float x, float y, float z);
    }

    private static MenuUsbGamepads instance;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private RawListener rawListener;
    private final SparseArray<AbstractController> controllers = new SparseArray<>();

    private UsbDriverService.UsbDriverBinder binder;
    private boolean bound;
    // The app's screen in front that this class drives; null in a stream or out of the app
    private Activity current;
    private int resumedCount;

    private final SparseArray<PadInput> inputs = new SparseArray<>();
    private final List<Pad> pads = new ArrayList<>();
    private final List<Runnable> observers = new ArrayList<>();

    private final Runnable unbindRunnable = () -> {
        if (resumedCount == 0) {
            unbind();
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            binder = (UsbDriverService.UsbDriverBinder) service;
            if (current != null) {
                takeOver();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            binder = null;
            clearPads();
        }
    };

    private MenuUsbGamepads(Application app) {
        appContext = app.getApplicationContext();
    }

    public static void install(Application app) {
        if (instance == null) {
            instance = new MenuUsbGamepads(app);
            app.registerActivityLifecycleCallbacks(instance);
        }
    }

    /** Main thread. The USB pads the driver holds on the app's screens, in order of appearance. */
    public static List<Pad> getPads() {
        return instance == null ? new ArrayList<>() : new ArrayList<>(instance.pads);
    }

    /** Main thread. Called when the list or a charge changes. */
    public static void addObserver(Runnable observer) {
        if (instance != null) {
            instance.observers.add(observer);
        }
    }

    public static void removeObserver(Runnable observer) {
        if (instance != null) {
            instance.observers.remove(observer);
        }
    }

    /** Main thread. The pads' state goes to this listener instead of becoming keys; null to go back to keys. */
    public static void setRawListener(RawListener listener) {
        if (instance != null) {
            instance.releaseKeys();
            instance.rawListener = listener;
        }
    }

    /**
     * Any thread but the main one (a USB transfer). Drives the motors of a USB pad the driver holds; false when
     * there is no such pad.
     */
    public static boolean rumble(int controllerId, short lowFreqMotor, short highFreqMotor, short leftTrigger, short rightTrigger) {
        AbstractController controller;
        synchronized (MenuUsbGamepads.class) {
            controller = instance != null ? instance.controllers.get(controllerId) : null;
        }
        if (controller == null) {
            return false;
        }
        controller.rumble(lowFreqMotor, highFreqMotor);
        controller.rumbleTriggers(leftTrigger, rightTrigger);
        return true;
    }

    // ---- Which screen is in front ----

    @Override
    public void onActivityResumed(Activity activity) {
        resumedCount++;
        main.removeCallbacks(unbindRunnable);
        if (activity instanceof Game) {
            // The stream takes the service over with its own listener
            current = null;
            releaseKeys();
            return;
        }
        current = activity;
        if (!PreferenceConfiguration.readPreferences(activity).usbDriver) {
            unbind();
            return;
        }
        if (!bound) {
            bound = appContext.bindService(new Intent(appContext, UsbDriverService.class), connection, Context.BIND_AUTO_CREATE);
        }
        else if (binder != null) {
            takeOver();
        }
    }

    @Override
    public void onActivityPaused(Activity activity) {
        resumedCount = Math.max(0, resumedCount - 1);
        if (activity == current) {
            current = null;
            releaseKeys();
        }
        // Out of the app: the pad goes back to the system driver once no screen of the app is in front
        main.postDelayed(unbindRunnable, UNBIND_DELAY_MS);
    }

    // The pads the stream saw come and go are unknown here: start from the service's own list, which
    // setListener() replays with their last charge
    private void takeOver() {
        clearPads();
        binder.setStateListener(null);
        binder.setListener(this);
        binder.start();
    }

    // A stream still bound (in the background) keeps the service and stays its listener
    private void unbind() {
        main.removeCallbacks(unbindRunnable);
        if (bound) {
            bound = false;
            binder = null;
            appContext.unbindService(connection);
            clearPads();
        }
    }

    private void clearPads() {
        releaseKeys();
        inputs.clear();
        synchronized (MenuUsbGamepads.class) {
            controllers.clear();
        }
        if (!pads.isEmpty()) {
            pads.clear();
            notifyObservers();
        }
    }

    private void notifyObservers() {
        for (Runnable observer : new ArrayList<>(observers)) {
            observer.run();
        }
    }

    // ---- Driver callbacks (any thread) ----

    @Override
    public void deviceAdded(AbstractController controller) {
        main.post(() -> {
            if (inputs.get(controller.getControllerId()) != null) {
                return;
            }
            inputs.put(controller.getControllerId(), new PadInput());
            synchronized (MenuUsbGamepads.class) {
                controllers.put(controller.getControllerId(), controller);
            }
            String name = controller.getName() != null ? controller.getName() : "USB gamepad";
            pads.add(new Pad(controller.getControllerId(), name, controller.getVendorId(), controller.getProductId(),
                    controller.getSupportedButtonFlags()));
            LimeLog.info("USB gamepad on the app's screens: " + name);
            notifyObservers();
        });
    }

    @Override
    public void deviceRemoved(AbstractController controller) {
        main.post(() -> {
            PadInput input = inputs.get(controller.getControllerId());
            if (input != null) {
                input.release();
                inputs.remove(controller.getControllerId());
            }
            synchronized (MenuUsbGamepads.class) {
                controllers.remove(controller.getControllerId());
            }
            for (int i = 0; i < pads.size(); i++) {
                if (pads.get(i).controllerId == controller.getControllerId()) {
                    pads.remove(i);
                    notifyObservers();
                    break;
                }
            }
        });
    }

    @Override
    public void reportControllerBattery(int controllerId, byte state, byte percentage) {
        main.post(() -> {
            for (Pad pad : pads) {
                if (pad.controllerId == controllerId) {
                    pad.percent = percentage;
                    pad.charging = state == MoonBridge.LI_BATTERY_STATE_CHARGING;
                    notifyObservers();
                    break;
                }
            }
        });
    }

    @Override
    public void reportControllerMotion(int controllerId, byte motionType, float motionX, float motionY, float motionZ) {
        main.post(() -> {
            if (rawListener != null && inputs.get(controllerId) != null) {
                rawListener.onUsbPadMotion(controllerId, motionType, motionX, motionY, motionZ);
            }
        });
    }

    @Override
    public void reportControllerState(int controllerId, int buttonFlags, float leftStickX, float leftStickY,
                                      float rightStickX, float rightStickY, float leftTrigger, float rightTrigger) {
        main.post(() -> {
            PadInput input = inputs.get(controllerId);
            if (input == null) {
                return;
            }
            if (rawListener != null) {
                rawListener.onUsbPadState(controllerId, buttonFlags, leftStickX, leftStickY, rightStickX, rightStickY, leftTrigger, rightTrigger);
            }
            else if (current != null) {
                input.update(buttonFlags, leftStickX, leftStickY, leftTrigger, rightTrigger);
            }
        });
    }

    private void releaseKeys() {
        for (int i = 0; i < inputs.size(); i++) {
            inputs.valueAt(i).release();
        }
    }

    // ---- Pad state → keys (main thread) ----

    private final class PadInput {
        private int buttons;
        private boolean leftTriggerDown, rightTriggerDown;
        private int direction; // 0 or a DPAD key code
        private long directionDownTime;
        private int repeatCount;
        private final Runnable repeat = new Runnable() {
            @Override
            public void run() {
                if (direction == 0 || current == null) {
                    return;
                }
                repeatCount++;
                key(direction, KeyEvent.ACTION_DOWN, repeatCount, directionDownTime, InputDevice.SOURCE_DPAD);
                main.postDelayed(this, REPEAT_NEXT_MS);
            }
        };

        void update(int flags, float lsx, float lsy, float lt, float rt) {
            int changed = flags ^ buttons;
            if ((changed & ControllerPacket.SPECIAL_BUTTON_FLAG) != 0 && (flags & ControllerPacket.SPECIAL_BUTTON_FLAG) != 0) {
                goHome();
            }
            for (int[] map : BUTTON_KEYS) {
                if ((changed & map[0]) != 0) {
                    boolean down = (flags & map[0]) != 0;
                    key(map[1], down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis(), InputDevice.SOURCE_GAMEPAD);
                }
            }
            buttons = flags;

            leftTriggerDown = trigger(leftTriggerDown, lt, KeyEvent.KEYCODE_BUTTON_L2);
            rightTriggerDown = trigger(rightTriggerDown, rt, KeyEvent.KEYCODE_BUTTON_R2);

            setDirection(directionOf(flags, lsx, lsy));
        }

        private boolean trigger(boolean wasDown, float value, int keyCode) {
            boolean down = wasDown ? value > TRIGGER_OFF : value > TRIGGER_ON;
            if (down != wasDown) {
                key(keyCode, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis(), InputDevice.SOURCE_GAMEPAD);
            }
            return down;
        }

        // D-pad first; the left stick by its larger axis, with a band so that a stick held near the edge does not flicker
        private int directionOf(int flags, float x, float y) {
            if ((flags & ControllerPacket.UP_FLAG) != 0) return KeyEvent.KEYCODE_DPAD_UP;
            if ((flags & ControllerPacket.DOWN_FLAG) != 0) return KeyEvent.KEYCODE_DPAD_DOWN;
            if ((flags & ControllerPacket.LEFT_FLAG) != 0) return KeyEvent.KEYCODE_DPAD_LEFT;
            if ((flags & ControllerPacket.RIGHT_FLAG) != 0) return KeyEvent.KEYCODE_DPAD_RIGHT;
            float threshold = direction != 0 ? STICK_OFF : STICK_ON;
            if (Math.abs(x) >= Math.abs(y)) {
                if (x > threshold) return KeyEvent.KEYCODE_DPAD_RIGHT;
                if (x < -threshold) return KeyEvent.KEYCODE_DPAD_LEFT;
            }
            else {
                // Android's convention: positive Y is down
                if (y > threshold) return KeyEvent.KEYCODE_DPAD_DOWN;
                if (y < -threshold) return KeyEvent.KEYCODE_DPAD_UP;
            }
            return 0;
        }

        private void setDirection(int newDirection) {
            if (newDirection == direction) {
                return;
            }
            main.removeCallbacks(repeat);
            if (direction != 0) {
                key(direction, KeyEvent.ACTION_UP, 0, directionDownTime, InputDevice.SOURCE_DPAD);
            }
            direction = newDirection;
            if (direction != 0) {
                directionDownTime = SystemClock.uptimeMillis();
                repeatCount = 0;
                key(direction, KeyEvent.ACTION_DOWN, 0, directionDownTime, InputDevice.SOURCE_DPAD);
                main.postDelayed(repeat, REPEAT_FIRST_MS);
            }
        }

        /** Lifts everything held, so that no key stays down on a screen that goes away. */
        void release() {
            main.removeCallbacks(repeat);
            if (direction != 0) {
                key(direction, KeyEvent.ACTION_UP, 0, directionDownTime, InputDevice.SOURCE_DPAD);
                direction = 0;
            }
            for (int[] map : BUTTON_KEYS) {
                if ((buttons & map[0]) != 0) {
                    key(map[1], KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis(), InputDevice.SOURCE_GAMEPAD);
                }
            }
            buttons = 0;
            if (leftTriggerDown) {
                key(KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis(), InputDevice.SOURCE_GAMEPAD);
                leftTriggerDown = false;
            }
            if (rightTriggerDown) {
                key(KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.ACTION_UP, 0, SystemClock.uptimeMillis(), InputDevice.SOURCE_GAMEPAD);
                rightTriggerDown = false;
            }
        }
    }

    private void goHome() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            appContext.startActivity(home);
        } catch (RuntimeException e) {
            LimeLog.warning("Unable to open the home screen: " + e.getMessage());
        }
    }

    // ---- Key delivery ----

    // Main thread
    private void key(int keyCode, int action, int repeat, long downTime, int source) {
        if (current == null && action == KeyEvent.ACTION_DOWN) {
            return;
        }
        dispatchToActivity(new KeyEvent(downTime, SystemClock.uptimeMillis(), action, keyCode, repeat, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, source));
    }

    private void dispatchToActivity(KeyEvent event) {
        Activity target = current;
        if (target == null || target.isFinishing()) {
            return;
        }
        // A menu or dialog is a window of its own on top of the activity: the key goes to whichever window has the
        // focus, so that the pad works there too and not the screen underneath
        View window = focusedWindow(target);
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && window != target.getWindow().getDecorView()) {
            // With predictive Back on, a dialog ignores a Back key that the system did not handle itself. A touch
            // outside of it closes it instead (one that cannot be cancelled stays, as with the remote)
            if (event.getAction() == KeyEvent.ACTION_UP) {
                touchOutside(window);
            }
            return;
        }
        boolean handled = window.dispatchKeyEvent(event);
        if (!handled && event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP
                && !event.isCanceled()) {
            // A screen with predictive Back on leaves Back to the system, which never sees this key
            target.onBackPressed();
            return;
        }
        if (handled || event.getAction() != KeyEvent.ACTION_DOWN) {
            return;
        }
        int direction;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: direction = View.FOCUS_UP; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: direction = View.FOCUS_DOWN; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: direction = View.FOCUS_LEFT; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: direction = View.FOCUS_RIGHT; break;
            default: return;
        }
        View focused = window.findFocus();
        if (focused != null) {
            View next = focused.focusSearch(direction);
            if (next != null) {
                next.requestFocus(direction);
            }
        }
    }

    private static void touchOutside(View window) {
        long now = SystemClock.uptimeMillis();
        MotionEvent outside = MotionEvent.obtain(now, now, MotionEvent.ACTION_OUTSIDE, 0, 0, 0);
        window.dispatchTouchEvent(outside);
        outside.recycle();
    }

    /** The root view of the app's window that has the focus: a dialog's if one is open, else the activity's. */
    private static View focusedWindow(Activity activity) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.hasWindowFocus()) {
                return root;
            }
        }
        return activity.getWindow().getDecorView();
    }

    // ---- Unused lifecycle callbacks ----

    @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}
    @Override public void onActivityStarted(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
