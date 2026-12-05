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
        ProfilesManager profilesManager = ProfilesManager.getInstance();
        if (!profilesManager.load(this)) {
            Toast.makeText(this, R.string.profile_manager_failed_to_load, Toast.LENGTH_LONG).show();
        }
        // A keyboard left without its system driver by a crashed stream works again
        UsbKeyboardManager.restoreKernelDrivers(this);
    }
}