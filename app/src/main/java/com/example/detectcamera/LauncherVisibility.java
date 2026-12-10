package com.example.detectcamera;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

/**
 * Control híbrido del icono del launcher.
 *
 * Combina tres capas para cubrir launchers con caché terca
 * (One UI Home en Galaxy A02s, MIUI, ColorOS…):
 *
 *   1) setComponentEnabledSetting (API oficial)
 *   2) pm disable-user / pm enable vía ADB (broadcast desde UID shell)
 *   3) segundo setComponentEnabledSetting (reemite el broadcast)
 */
public final class LauncherVisibility {

    private static final String TAG = "KOPLANZA";
    private static final String LAUNCHER_ALIAS =
            "com.example.detectcamera.PruxLauncher";

    private LauncherVisibility() {
        // Utility class
    }

    private static ComponentName alias(Context context) {
        return new ComponentName(context, LAUNCHER_ALIAS);
    }

    /** Oculta únicamente el icono. */
    public static void hide(Context context) {
        setVisible(context, false);
    }

    /** Muestra nuevamente el icono. */
    public static void show(Context context) {
        setVisible(context, true);
    }

    /** Aplica el híbrido de 3 capas para mostrar u ocultar el icono. */
    public static void setVisible(Context context, boolean visible) {
        ComponentName componentName = alias(context);
        String flat = componentName.flattenToString();

        final int newState = visible
                ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;

        // ---- (1) API oficial ------------------------------------------
        try {
            context.getPackageManager().setComponentEnabledSetting(
                    componentName,
                    newState,
                    PackageManager.DONT_KILL_APP
            );
            Log.d(TAG, "Alias " + (visible ? "habilitado" : "deshabilitado")
                    + " vía PackageManager");
        } catch (Exception e) {
            Log.e(TAG, "setComponentEnabledSetting falló", e);
        }

        // ---- (2) Refuerzo vía ADB -------------------------------------
        try {
            if (visible) {
                PruxPrivilegedBridge.enableLauncherComponent(context, flat);
            } else {
                PruxPrivilegedBridge.disableLauncherComponent(context, flat);
            }
        } catch (Throwable t) {
            Log.e(TAG, "No se pudo ejecutar el refuerzo ADB", t);
        }

        // ---- (3) Segundo set para forzar reemisión del broadcast ------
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
     * Indica si el alias del launcher está habilitado.
     *
     * pm disable-user deja el estado en DISABLED_USER (3), no en
     * DISABLED (2). Hay que comprobar los tres estados "disabled"
     * para que el Switch de la UI no mienta.
     */
    public static boolean isVisible(Context context) {
        int state = context.getPackageManager()
                .getComponentEnabledSetting(alias(context));

        return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
    }
}
