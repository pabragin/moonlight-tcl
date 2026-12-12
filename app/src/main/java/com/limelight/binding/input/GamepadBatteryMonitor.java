package com.limelight.binding.input;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.InputDevice;

import com.limelight.LimeLog;
import com.limelight.ui.BatteryDrawable;

import java.util.ArrayList;
import java.util.List;

/**
 * The gamepads attached while the app's own screens are up (before a stream), with their charge, for the
 * status strip at the top of those screens. Same sources as ControllerHandler in a stream: the pad's GATT
 * Battery Service for the level, the Xbox plug-in counter for the cable, the first seconds after a pad
 * appears treated as provisional (the Xbox pad answers 50 % until it has measured). Pads whose charge
 * is only in their own input report (8BitDo) are read from the Bluetooth packet log whenever the TV keeps
 * one (BluetoothSnoopReader).
 *
 * Main thread only; start() in onResume, stop() in onPause so the GATT clients are gone before a stream
 * opens its own.
 */
public final class GamepadBatteryMonitor implements InputManager.InputDeviceListener {
    public static final class Entry {
        /** Negative for a USB pad held by the app's own driver (MenuUsbGamepads) */
        public final int deviceId;
        public int percent = BatteryDrawable.LEVEL_UNKNOWN;
        public boolean charging;
        BluetoothDevice btDevice;
        BluetoothGattBattery battery;
        /** The charge comes from the pad's raw reports; the charge byte last seen there, -1 before the first */
        boolean rawReports;
        volatile int rawStatus = -1;
        long attachedAtMs;
        int provisionalPercent = -1;
        int chargeCeilingPercent = -1;

        Entry(int deviceId) {
            this.deviceId = deviceId;
        }
    }

    public interface Listener {
        /** Main thread; the list is in order of appearance. */
        void onGamepadsChanged(List<Entry> gamepads);
    }

    /** The gamepad test screen: every raw report of a pad read from the packet log, on the reader thread. */
    public interface RawReportTap {
        void onRawReport(int deviceId, byte[] buffer, int offset, int length);
    }

    private volatile RawReportTap rawReportTap;

    public void setRawReportTap(RawReportTap tap) {
        rawReportTap = tap;
    }

    private static final long BATTERY_SETTLE_MS = 6000;
    private static final long REFRESH_MS = 120_000;
    private static final int CHARGE_DROP_PERCENT = 2;

    private final Context context;
    private final Listener listener;
    private final InputManager inputManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SparseArray<Entry> entries = new SparseArray<>();
    private final List<Entry> order = new ArrayList<>();
    private BluetoothHidRumble bluetooth;
    private boolean running;

    // Raw reports from the Bluetooth packet log; null when turned off in the settings
    private BluetoothSnoopReader snoop;
    // The pads read that way: written on the main thread, read on the reader thread
    private final java.util.concurrent.CopyOnWriteArrayList<Entry> rawEntries = new java.util.concurrent.CopyOnWriteArrayList<>();
    // Reader thread only: the pad behind each Bluetooth link, and when the last attempt to tell was made
    private final SparseArray<Entry> rawLinks = new SparseArray<>();
    private long rawBindTriedAtMs;

    private final BluetoothSnoopReader.Listener snoopListener = new BluetoothSnoopReader.Listener() {
        @Override
        public void onHidInputReport(int aclHandle, byte[] buffer, int offset, int length) {
            if (!EightBitDoReport.matches(buffer, offset, length)) {
                return;
            }
            Entry entry = rawLinks.get(aclHandle);
            if (entry == null || !rawEntries.contains(entry)) {
                entry = bindRawLink(aclHandle);
                if (entry == null) {
                    return;
                }
            }
            RawReportTap tap = rawReportTap;
            if (tap != null) {
                tap.onRawReport(entry.deviceId, buffer, offset, length);
            }
            final int status = EightBitDoReport.batteryStatus(buffer, offset);
            if (status != entry.rawStatus) {
                entry.rawStatus = status;
                final Entry target = entry;
                handler.post(() -> onRawStatus(target, status));
            }
        }

        @Override
        public void onLinkDown(int aclHandle) {
            rawLinks.remove(aclHandle);
        }
    };

    // USB pads held by the app's own driver are no InputDevice: their charge comes from the driver
    private final Runnable usbPadsChanged = this::publish;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            for (Entry entry : order) {
                if (entry.battery != null) {
                    entry.battery.refresh();
                }
            }
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    private final BluetoothGattBattery.Listener batteryListener = new BluetoothGattBattery.Listener() {
        @Override
        public void onBatteryLevel(BluetoothDevice device, int percent) {
            handler.post(() -> onLevel(device, percent));
        }

        @Override
        public void onChargerConnected(BluetoothDevice device) {
            handler.post(() -> onCharger(device));
        }
    };

    public GamepadBatteryMonitor(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.inputManager = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        bluetooth = BluetoothHidRumble.openIfAvailable(context);
        // Idle while the TV keeps no Bluetooth packet log
        snoop = new BluetoothSnoopReader(snoopListener);
        snoop.start();
        for (int id : inputManager.getInputDeviceIds()) {
            InputDevice dev = inputManager.getInputDevice(id);
            if (dev != null && ControllerHandler.isAnnouncedGamepad(dev)) {
                add(dev, false);
            }
        }
        inputManager.registerInputDeviceListener(this, handler);
        com.limelight.binding.input.driver.MenuUsbGamepads.addObserver(usbPadsChanged);
        handler.postDelayed(refreshRunnable, REFRESH_MS);
        publish();
    }

    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        inputManager.unregisterInputDeviceListener(this);
        com.limelight.binding.input.driver.MenuUsbGamepads.removeObserver(usbPadsChanged);
        handler.removeCallbacksAndMessages(null);
        if (snoop != null) {
            snoop.close();
            snoop = null;
        }
        rawEntries.clear();
        for (Entry entry : order) {
            if (entry.battery != null) {
                entry.battery.close();
            }
        }
        entries.clear();
        order.clear();
        if (bluetooth != null) {
            bluetooth.close();
            bluetooth = null;
        }
    }

    private void add(InputDevice dev, boolean justAttached) {
        Entry entry = new Entry(dev.getId());
        entry.attachedAtMs = justAttached ? SystemClock.uptimeMillis() : 0;
        entry.btDevice = bluetooth != null ? bluetooth.resolve(dev) : null;
        if (entry.btDevice != null && entry.btDevice.getType() != BluetoothDevice.DEVICE_TYPE_CLASSIC) {
            entry.battery = new BluetoothGattBattery(context, entry.btDevice, batteryListener);
            entry.battery.refresh();
            if (justAttached) {
                // The real level replaces the pad's placeholder a few seconds after it connects
                handler.postDelayed(entry.battery::refresh, BATTERY_SETTLE_MS);
            }
        }
        else if (snoop != null && entry.btDevice != null
                && EightBitDoReport.isSupportedPad(dev.getVendorId(), dev.getProductId())) {
            entry.rawReports = true;
            rawEntries.add(entry);
        }
        entries.put(dev.getId(), entry);
        order.add(entry);
        LimeLog.info("Gamepad strip: " + dev.getName() + " (" + dev.getId() + ")"
                + (entry.battery != null ? ", battery over GATT"
                : entry.rawReports ? ", battery from its own reports" : ", no battery source"));
    }

    // Reader thread. Which pad sends over this link: by address when the link came up while the reader listened,
    // otherwise the one pad of that kind that has no link yet.
    private Entry bindRawLink(int aclHandle) {
        long now = SystemClock.uptimeMillis();
        BluetoothSnoopReader reader = snoop;
        if (reader == null || now - rawBindTriedAtMs < 500) {
            return null;
        }
        rawBindTriedAtMs = now;
        rawLinks.remove(aclHandle);
        String address = reader.addressOf(aclHandle);
        Entry match = null;
        int candidates = 0;
        for (Entry entry : rawEntries) {
            BluetoothDevice device = entry.btDevice;
            if (address != null && device != null) {
                if (address.equalsIgnoreCase(device.getAddress())) {
                    match = entry;
                    candidates = 1;
                    break;
                }
            }
            else if (rawLinks.indexOfValue(entry) < 0) {
                match = entry;
                candidates++;
            }
        }
        if (candidates != 1) {
            return null;
        }
        rawLinks.put(aclHandle, match);
        return match;
    }

    // The pad says itself whether it is on the charger: nothing to settle or to infer
    private void onRawStatus(Entry entry, int status) {
        int percent = EightBitDoReport.batteryPercent(status);
        if (!running || percent < 0 || entries.get(entry.deviceId) != entry) {
            return;
        }
        if (!EightBitDoReport.batteryTrusted(android.preference.PreferenceManager.getDefaultSharedPreferences(context), status)) {
            return;
        }
        boolean charging = (status & 0x80) != 0;
        if (entry.percent != percent || entry.charging != charging) {
            entry.percent = percent;
            entry.charging = charging;
            publish();
        }
    }

    private Entry entryFor(BluetoothDevice device) {
        for (Entry entry : order) {
            if (entry.btDevice != null && device.getAddress().equals(entry.btDevice.getAddress())) {
                return entry;
            }
        }
        return null;
    }

    private void onLevel(BluetoothDevice device, int percent) {
        Entry entry = running ? entryFor(device) : null;
        if (entry == null) {
            return;
        }
        if (entry.attachedAtMs != 0) {
            boolean settled = SystemClock.uptimeMillis() - entry.attachedAtMs >= BATTERY_SETTLE_MS
                    || (entry.provisionalPercent >= 0 && percent != entry.provisionalPercent);
            if (!settled) {
                entry.provisionalPercent = percent;
                return;
            }
            entry.attachedAtMs = 0;
        }
        if (entry.charging) {
            if (percent > entry.chargeCeilingPercent) {
                entry.chargeCeilingPercent = percent;
            }
            else if (percent <= entry.chargeCeilingPercent - CHARGE_DROP_PERCENT) {
                // Draining again: the cable is gone (the pad never says so itself)
                entry.charging = false;
            }
        }
        if (entry.percent != percent) {
            entry.percent = percent;
            publish();
        }
    }

    private void onCharger(BluetoothDevice device) {
        Entry entry = running ? entryFor(device) : null;
        if (entry == null) {
            return;
        }
        entry.charging = true;
        entry.chargeCeilingPercent = Math.max(entry.chargeCeilingPercent, entry.percent);
        publish();
    }

    private void publish() {
        if (!running) {
            return;
        }
        List<Entry> all = new ArrayList<>(order);
        for (com.limelight.binding.input.driver.MenuUsbGamepads.Pad pad : com.limelight.binding.input.driver.MenuUsbGamepads.getPads()) {
            Entry entry = new Entry(-1 - pad.controllerId);
            entry.percent = pad.percent;
            entry.charging = pad.charging;
            all.add(entry);
        }
        listener.onGamepadsChanged(all);
    }

    @Override
    public void onInputDeviceAdded(int deviceId) {
        InputDevice dev = running ? inputManager.getInputDevice(deviceId) : null;
        if (dev == null || entries.get(deviceId) != null || !ControllerHandler.isAnnouncedGamepad(dev)) {
            return;
        }
        add(dev, true);
        publish();
    }

    @Override
    public void onInputDeviceRemoved(int deviceId) {
        Entry entry = entries.get(deviceId);
        if (entry == null) {
            return;
        }
        if (entry.battery != null) {
            entry.battery.close();
        }
        rawEntries.remove(entry);
        entries.remove(deviceId);
        order.remove(entry);
        publish();
    }

    @Override
    public void onInputDeviceChanged(int deviceId) {
        // Same pad, same battery client: nothing to redo
    }
}
