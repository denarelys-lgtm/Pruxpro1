package com.example.detectcamera;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.util.Locale;

public final class LauncherVisibility {

    private static final String TAG = "LauncherVisibility";
    private static final String LAUNCHER_ALIAS =
            "com.example.detectcamera.PruxLauncher";

    // Agrega aquí prefijos de modelo (en mayúsculas) que tengan caché rebelde en el launcher
    private static final String[] MODELS_WITH_LAUNCHER_BUG = {
            "SM-A025"
    };

    private LauncherVisibility() {
        // Utility class
    }

    private static boolean needsAdbRefuerzo() {
        String model = Build.MODEL == null
                ? "" : Build.MODEL.toUpperCase(Locale.ROOT);

        for (String prefix : MODELS_WITH_LAUNCHER_BUG) {
            if (model.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Cambia el estado de PruxLauncher en PackageManager y, si el dispositivo está
     * en MODELS_WITH_LAUNCHER_BUG, aplica el refuerzo mediante PruxPrivilegedBridge.
     */
    public static void setVisible(Context context, boolean visible) {
        ComponentName componentName = new ComponentName(
                context,
                LAUNCHER_ALIAS
        );

        try {
            context.getPackageManager().setComponentEnabledSetting(
                    componentName,
                    visible
                            ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
            );
        } catch (Exception e) {
            Log.e(TAG, "setComponentEnabledSetting falló", e);
        }

        if (needsAdbRefuerzo()) {
            String flat = componentName.flattenToString();
            try {
                if (visible) {
                    PruxPrivilegedBridge.enableLauncherComponent(context, flat);
                } else {
                    PruxPrivilegedBridge.disableLauncherComponent(context, flat);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Refuerzo ADB falló", t);
            }
        }
    }

    /**
     * Oculta únicamente el icono.
     */
    public static void hide(Context context) {
        setVisible(context, false);
    }

    /**
     * Muestra nuevamente el icono.
     */
    public static void show(Context context) {
        setVisible(context, true);
    }

    /**
     * Indica si el alias del launcher está habilitado.
     */
    public static boolean isVisible(Context context) {
        ComponentName componentName = new ComponentName(
                context,
                LAUNCHER_ALIAS
        );

        int state = context.getPackageManager()
                .getComponentEnabledSetting(componentName);

        return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
    }
}
