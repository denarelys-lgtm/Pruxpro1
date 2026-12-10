package com.example.detectcamera;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

/**
 * Control del icono del launcher con refuerzo ADB CONDICIONAL.
 *
 * Estrategia:
 *  - SIEMPRE: setComponentEnabledSetting(DISABLED/ENABLED) — deja el
 *    componente en DISABLED (2) o ENABLED (0). SideApps y launchers
 *    secundarios que consultan con MATCH_DISABLED_COMPONENTS pueden
 *    seguir viendo el componente.
 *
 *  - CONDICIONAL: pm disable-user / pm enable vía ADB — deja el
 *    componente en DISABLED_USER (3) o ENABLED (0). Esto lo oculta
 *    de TODOS los launchers (incluido SideApps), pero es necesario
 *    solo en dispositivos/versiones con el bug de caché de One UI Home
 *    (Samsung Android 12 y anteriores, típicamente el A02s).
 *
 *  - En Android 13+ el launcher maneja correctamente el broadcast
 *    estándar, así que el refuerzo NO se aplica y SideApps puede
 *    seguir viendo y lanzando el componente.
 */
public final class LauncherVisibility {

    private static final String TAG = "KOPLANZA";
    private static final String LAUNCHER_ALIAS =
            "com.example.detectcamera.PruxLauncher";

    private LauncherVisibility() {
        // Utility class
    }

    // ================================================================
    // DETECTOR: ¿este dispositivo necesita el refuerzo ADB?
    //
    // Cambia esta lógica según lo que necesites. Opciones:
    //
    //   A) Refuerzo solo en Android <= 12 (recomendado)
    //      → cubre el bug de caché de One UI Home sin romper SideApps
    //        en Android 13+
    //
    //   B) Refuerzo solo en Samsung + Android <= 12 (más conservador)
    //      → evita aplicar refuerzo a otros fabricantes en Android 12
    //        (Pixel, Xiaomi, etc. no tienen el bug)
    //
    //   C) Refuerzo solo en el A02s (SM-A025*)
    //      → máximo control, solo el dispositivo que reportaste
    // ================================================================
    private static boolean needsAdbRefuerzo() {
        final boolean oldAndroid =
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2;   // <= Android 12L

        final boolean isSamsung =
                "samsung".equalsIgnoreCase(Build.MANUFACTURER);

        final String model = Build.MODEL == null
                ? "" : Build.MODEL.toUpperCase();
        final boolean isA02s = model.startsWith("SM-A025");

        // ---- OPCIÓN A (por defecto) -----------------------------------
        boolean needs = oldAndroid;

        // ---- OPCIÓN B: solo Samsung en Android viejo ------------------
        // boolean needs = isSamsung && oldAndroid;

        // ---- OPCIÓN C: solo el A02s -----------------------------------
        // boolean needs = isA02s;

        // ---- OPCIÓN D: siempre (comportamiento anterior) --------------
        // boolean needs = true;

        Log.d(TAG, "needsAdbRefuerzo=" + needs
                + " [SDK=" + Build.VERSION.SDK_INT
                + ", MANUFACTURER=" + Build.MANUFACTURER
                + ", MODEL=" + Build.MODEL + "]");

        return needs;
    }

    // ================================================================
    // API pública
    // ================================================================

    public static void hide(Context context) {
        setVisible(context, false);
    }

    public static void show(Context context) {
        setVisible(context, true);
    }

    public static void setVisible(Context context, boolean visible) {
        ComponentName componentName = alias(context);
        String flat = componentName.flattenToString();

        final int newState = visible
                ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;

        // ---- (1) API estándar (siempre) -------------------------------
        try {
            context.getPackageManager().setComponentEnabledSetting(
                    componentName,
                    newState,
                    PackageManager.DONT_KILL_APP
            );
            Log.d(TAG, "Alias " + (visible ? "habilitado" : "deshabilitado")
                    + " vía PackageManager (estado "
                    + (visible ? "ENABLED" : "DISABLED") + ")");
        } catch (Exception e) {
            Log.e(TAG, "setComponentEnabledSetting falló", e);
        }

        // ---- (2) Refuerzo ADB CONDICIONAL -----------------------------
        if (needsAdbRefuerzo()) {
            try {
                if (visible) {
                    PruxPrivilegedBridge.enableLauncherComponent(context, flat);
                } else {
                    PruxPrivilegedBridge.disableLauncherComponent(context, flat);
                }
                Log.d(TAG, "Refuerzo ADB aplicado (estado final: "
                        + (visible ? "ENABLED" : "DISABLED_USER") + ")");
            } catch (Throwable t) {
                Log.e(TAG, "Refuerzo ADB falló", t);
            }
        } else {
            Log.d(TAG, "Refuerzo ADB OMITIDO — SideApps podrá ver el componente");
        }

        // ---- (3) Segundo set para forzar reemisión --------------------
        try {
            context.getPackageManager().setComponentEnabledSetting(
                    componentName,
                    newState,
                    PackageManager.DONT_KILL_APP
            );
        } catch (Exception ignored) {
        }
    }

    /**
     * Indica si el alias está habilitado.
     *
     * Comprueba los tres estados "disabled" porque pm disable-user
     * deja el componente en DISABLED_USER (3), no en DISABLED (2).
     */
    public static boolean isVisible(Context context) {
        int state = context.getPackageManager()
                .getComponentEnabledSetting(alias(context));

        return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
    }

    private static ComponentName alias(Context context) {
        return new ComponentName(context, LAUNCHER_ALIAS);
    }
}
