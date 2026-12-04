
package com.example.detectcamera;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;

public final class AdbPortResolver {

    private static final String TAG = "AdbPortResolver";

    private static final String SETTING_ADB_WIFI_ENABLED =
            "adb_wifi_enabled";

    private AdbPortResolver() {}

    /**
     * Comprueba si Android tiene habilitada
     * la depuración inalámbrica.
     *
     * No intenta modificar Settings.Global,
     * porque una aplicación normal no tiene
     * garantizado WRITE_SECURE_SETTINGS.
     */
    public static boolean enableWirelessDebugging(
            @NonNull Context context) {

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "Wireless debugging requiere Android 11+");
            return false;
        }

        try {
            int enabled = Settings.Global.getInt(
                    context.getContentResolver(),
                    SETTING_ADB_WIFI_ENABLED,
                    0
            );

            if (enabled == 1) {
                Log.i(TAG, "Wireless Debugging está habilitado");
                return true;
            }

            Log.w(TAG,
                    "Wireless Debugging está deshabilitado. " +
                    "Debe activarse desde Ajustes de Android.");

            return false;

        } catch (Throwable t) {
            Log.e(TAG,
                    "No se pudo comprobar Wireless Debugging", t);
            return false;
        }
    }

    /**
     * No utiliza el puerto legacy 5555.
     *
     * Devuelve -1 para que PruxAdbEngine
     * utilice manager.autoConnect().
     */
    public static int enableAndGetWirelessPort(
            @NonNull Context context) {

        if (!enableWirelessDebugging(context)) {
            return -1;
        }

        Log.i(TAG,
                "Se utilizará autoConnect para descubrir " +
                "el endpoint ADB Wireless TLS.");

        return -1;
    }
}
