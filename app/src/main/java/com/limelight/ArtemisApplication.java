package com.limelight;

import android.app.Application;
import android.widget.Toast;

import com.limelight.binding.input.driver.UsbKeyboardManager;
import com.limelight.profiles.ProfilesManager;

public class ArtemisApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Chatty diagnostics (device dumps, polling, periodic counters) only in debug builds
        LimeLog.setVerbose(BuildConfig.DEBUG);
        com.limelight.preferences.PreferenceConfiguration.migrateLegacyPrefs(this);
        ProfilesManager profilesManager = ProfilesManager.getInstance();
        if (!profilesManager.load(this)) {
            Toast.makeText(this, R.string.profile_manager_failed_to_load, Toast.LENGTH_LONG).show();
        }
        // A USB keyboard or gamepad left without its system driver by a killed stream works again
        UsbKeyboardManager.restoreKernelDrivers(this);
        // Moonlight's USB gamepad driver also on the app's own screens, not only in a stream
        com.limelight.binding.input.driver.MenuUsbGamepads.install(this);
        // The reconnect helper for gamepads lives outside the app and dies with a reboot
        com.limelight.shell.PadReconnectStarter.startInBackgroundIfEnabled(this);
    }
}