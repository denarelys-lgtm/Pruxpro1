package com.example.detectcamera;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.util.Locale;

/**
 * Control del icono del launcher con refuerzo ADB CONDICIONAL.
 *
 * - Android 13+ (incluidos 14, 15 y 16): usa solo setComponentEnabledSetting
 *   (COMPONENT_ENABLED_STATE_DISABLED / ENABLED) sin ejecutar pm disable-user.
 * - Samsung Galaxy A02s (SM-A025*) o Android <= 12L según la opción elegida:
 *   aplica refuerzo ADB para evitar problemas de caché del launcher.
 */
public final class LauncherVisibility {

    private static final String TAG = "KOPLANZA";
    private static final String LAUNCHER_ALIAS =
            "com.example.detectcamera.PruxLauncher";

    private LauncherVisibility() {
        // Utility class
    }

    private static boolean needsAdbRefuerzo() {
        final boolean oldAndroid =
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2; // <= Android 12L

        final boolean isSamsung =
                "samsung".equalsIgnoreCase(Build.MANUFACTURER);

        final String model = Build.MODEL == null
                ? "" : Build.MODEL.toUpperCase(Locale.ROOT);
        final boolean isA02s = model.startsWith("SM-A025");

        // Solo el Galaxy A02s (SM-A025*) o Samsung en Android <= 12L:
        // En Android 13, 14, 15 y 16 queda en false para no usar pm disable-user.
        boolean needs = isA02s || (isSamsung && oldAndroid);

        Log.d(TAG, "needsAdbRefuerzo=" + needs
                + " [SDK=" + Build.VERSION.SDK_INT
                + ", MANUFACTURER=" + Build.MANUFACTURER
                + ", MODEL=" + Build.MODEL + "]");

        return needs;
    }

    public static void hide(Context context) {
        setVisible(context, false);
    }

    public static void show(Context context) {
        setVisible(context, true);
    }

    public static void setVisible(Context context, boolean visible) {
        ComponentName componentName = alias(context);
        String flat = componentName.flattenToString();
        boolean useAdb = needsAdbRefuerzo();

        if (!visible) {
            setPmState(context, componentName, PackageManager.COMPONENT_ENABLED_STATE_DISABLED);
            if (useAdb) {
                try {
                    PruxPrivilegedBridge.disableLauncherComponent(context, flat);
                } catch (Throwable t) {
                    Log.e(TAG, "Refuerzo ADB al ocultar falló", t);
                }
            }
        } else {
            if (useAdb) {
                try {
                    PruxPrivilegedBridge.enableLauncherComponent(context, flat);
                } catch (Throwable t) {
                    Log.e(TAG, "Refuerzo ADB al mostrar falló", t);
                }
            }
            setPmState(context, componentName, PackageManager.COMPONENT_ENABLED_STATE_ENABLED);
        }
    }

    private static void setPmState(Context context, ComponentName componentName, int state) {
        try {
            context.getPackageManager().setComponentEnabledSetting(
                    componentName,
                    state,
                    PackageManager.DONT_KILL_APP
            );
            Log.d(TAG, "Estado PM actualizado a " + state + " para " + componentName.flattenToString());
        } catch (Exception e) {
            Log.e(TAG, "setComponentEnabledSetting falló", e);
        }
    }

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
