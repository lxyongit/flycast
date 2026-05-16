package com.flycast.emulator;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.preference.PreferenceManager;
import android.util.Log;

import com.flycast.emulator.config.Config;
import com.flycast.emulator.emu.VGamepad;
import com.flycast.emulator.periph.InputDeviceManager;

/**
 * Bridge class used when Flycast runs as a library inside a host app.
 * Provides the same SaveAndroidSettings / enableNetworkBroadcast interface
 * that the C++ JNI layer calls via reflection, without requiring the host
 * Application to extend Emulator.
 */
public class FlycastBridge {

    private static FlycastBridge instance;

    private final Context appContext;
    private WifiManager wifiManager;
    private WifiManager.MulticastLock multicastLock;

    private FlycastBridge(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static FlycastBridge init(Context context) {
        if (instance == null) {
            instance = new FlycastBridge(context);
        }
        return instance;
    }

    public static FlycastBridge getInstance() {
        return instance;
    }

    /** Called from JNI (via reflection) to persist settings */
    public void SaveAndroidSettings(String homeDirectory) {
        Log.i("flycast", "FlycastBridge.SaveAndroidSettings: " + homeDirectory);
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(appContext);
        Emulator.vibrationPower = VGamepad.getVibrationPower();
        prefs.edit().putString(Config.pref_home, homeDirectory).apply();

        BaseGLActivity activity = Emulator.getCurrentActivity();
        if (InputDeviceManager.isMicPluggedIn() && activity != null) {
            Log.i("flycast", "FlycastBridge.SaveAndroidSettings: MIC PLUGGED IN");
            activity.requestRecordAudioPermission();
        }
    }

    /** Called from JNI (via reflection) to enable/disable WiFi multicast */
    public void enableNetworkBroadcast(boolean enable) {
        if (enable) {
            if (wifiManager == null)
                wifiManager = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (multicastLock == null && wifiManager != null)
                multicastLock = wifiManager.createMulticastLock("Flycast");
            if (multicastLock != null && !multicastLock.isHeld())
                multicastLock.acquire();
        } else {
            if (multicastLock != null && multicastLock.isHeld())
                multicastLock.release();
        }
    }
}
