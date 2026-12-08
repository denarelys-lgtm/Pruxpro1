package com.example.detectcamera;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;

public final class AdbPortResolver {

    private static final String TAG = "AdbPortResolver";

    private static final String SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled";
    private static final String SETTING_ADB_WIFI_PORT    = "adb_wifi_port";

    private static final String PERM_WRITE_SECURE_SETTINGS =
            "android.permission.WRITE_SECURE_SETTINGS";

    private static final long ENABLE_WAIT_MS = 400L;

    private AdbPortResolver() {}

    public static boolean hasWriteSecureSettingsPermission(@NonNull Context ctx) {
        return ctx.checkSelfPermission(PERM_WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean enableWirelessDebugging(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "Wireless debugging requiere Android 11+");
            return false;
        }

        ContentResolver resolver = context.getContentResolver();

        try {
            if (Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1) {
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "No se pudo leer adb_wifi_enabled", t);
        }

        if (hasWriteSecureSettingsPermission(context)) {
            try {
                boolean ok = Settings.Global.putInt(resolver, SETTING_ADB_WIFI_ENABLED, 1);
                if (ok) {
                    sleepQuietly(ENABLE_WAIT_MS);
                    return true;
                }
            } catch (SecurityException e) {
                Log.e(TAG, "SecurityException en putInt", e);
            } catch (Throwable t) {
                Log.e(TAG, "Error en putInt", t);
            }
        }

        if (tryRoot("settings put global " + SETTING_ADB_WIFI_ENABLED + " 1")) {
            sleepQuietly(ENABLE_WAIT_MS);
            try {
                if (Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public static int enableAndGetWirelessPort(@NonNull Context context) {
        if (!enableWirelessDebugging(context)) return -1;
        try {
            int port = Settings.Global.getInt(
                    context.getContentResolver(), SETTING_ADB_WIFI_PORT, -1);
            if (port > 0 && port < 65536) return port;
        } catch (Throwable ignored) {}
        return -1;
    }

    /** Alias de compatibilidad para PruxAdbEngine. */
    public static int enableAndGetWirelessDebugging(@NonNull Context context) {
        return enableAndGetWirelessPort(context);
    }

    private static boolean tryRoot(@NonNull String cmd) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            return p.waitFor() == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
