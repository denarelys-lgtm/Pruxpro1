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

    /** Margen para que system_server arranque el adbd TLS tras el putInt. */
    private static final long ENABLE_WAIT_MS = 400L;

    private AdbPortResolver() {}

    // ------------------------------------------------------------------ utils

    /** ¿La app ya tiene WRITE_SECURE_SETTINGS concedido? */
    public static boolean hasWriteSecureSettingsPermission(@NonNull Context ctx) {
        return ctx.checkSelfPermission(PERM_WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    // -------------------------------------------------------- enable wireless

    /**
     * Intenta habilitar la depuración inalámbrica en cascada:
     *   1. Settings.Global.putInt (requiere WRITE_SECURE_SETTINGS)
     *   2. root: su -c settings put global adb_wifi_enabled 1
     *   3. devuelve false (el usuario deberá activarla a mano desde Ajustes)
     */
    public static boolean enableWirelessDebugging(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "Wireless debugging requiere Android 11+");
            return false;
        }

        ContentResolver resolver = context.getContentResolver();

        // ¿Ya está activa?
        try {
            if (Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1) {
                Log.i(TAG, "Wireless Debugging ya activo");
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "No se pudo leer adb_wifi_enabled", t);
        }

        // ---- Intento 1: WRITE_SECURE_SETTINGS ----
        if (hasWriteSecureSettingsPermission(context)) {
            try {
                boolean ok = Settings.Global.putInt(resolver, SETTING_ADB_WIFI_ENABLED, 1);
                if (ok) {
                    Log.i(TAG, "Wireless Debugging habilitado (WRITE_SECURE_SETTINGS)");
                    sleepQuietly(ENABLE_WAIT_MS);
                    return true;
                }
            } catch (SecurityException e) {
                Log.e(TAG, "SecurityException en putInt", e);
            } catch (Throwable t) {
                Log.e(TAG, "Error en putInt", t);
            }
        }

        // ---- Intento 2: root ----
        if (tryRoot("settings put global " + SETTING_ADB_WIFI_ENABLED + " 1")) {
            sleepQuietly(ENABLE_WAIT_MS);
            try {
                if (Settings.Global.getInt(resolver, SETTING_ADB_WIFI_ENABLED, 0) == 1) {
                    Log.i(TAG, "Wireless Debugging habilitado (root)");
                    return true;
                }
            } catch (Throwable ignored) {}
        }

        Log.w(TAG, "No se pudo habilitar Wireless Debugging automáticamente. " +
                "Concede WRITE_SECURE_SETTINGS por ADB o actívala a mano.");
        return false;
    }

    /**
     * Devuelve el puerto TLS real (adb_wifi_port) si está disponible.
     * Si no, devuelve -1 → PruxAdbEngine usará autoConnect().
     */
    public static int enableAndGetWirelessPort(@NonNull Context context) {
        if (!enableWirelessDebugging(context)) return -1;

        try {
            int port = Settings.Global.getInt(
                    context.getContentResolver(), SETTING_ADB_WIFI_PORT, -1);
            if (port > 0 && port < 65536) {
                Log.i(TAG, "adb_wifi_port=" + port);
                return port;
            }
        } catch (Throwable t) {
            Log.d(TAG, "No se pudo leer adb_wifi_port", t);
        }
        return -1;
    }

    // ------------------------------------------------------------------- root

    private static boolean tryRoot(@NonNull String cmd) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            return p.waitFor() == 0;
        } catch (Throwable t) {
            Log.d(TAG, "root no disponible: " + t.getMessage());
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
