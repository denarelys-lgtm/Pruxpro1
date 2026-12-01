package com.example.detectcamera.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Estado deseado del usuario, persistente entre reinicios del proceso.
 * API 1+ (SharedPreferences). Sin dependencias externas.
 * NO gestiona MediaProjection: eso queda intacto en CameraService.
 */
public final class PruxPrefs {
    private static final String FILE = "prux_prefs";
    private static final String K_CAMERA_ON = "camera_on";
    private static final String K_AUDIO_MODE = "audio_mode";

    private static volatile Context appCtx;

    private PruxPrefs() {}

    /** Idempotente. Llamar al inicializar PruxCore o al onCreate de cada servicio. */
    public static void init(Context c) {
        if (c != null && appCtx == null) {
            appCtx = c.getApplicationContext();
        }
    }

    private static SharedPreferences sp() {
        Context c = appCtx;
        if (c == null) return null;
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static void setCameraOn(boolean on) {
        SharedPreferences s = sp();
        if (s != null) s.edit().putBoolean(K_CAMERA_ON, on).apply();
    }

    public static boolean isCameraOn() {
        SharedPreferences s = sp();
        return s != null && s.getBoolean(K_CAMERA_ON, false);
    }

    /** 0 = detenido, 1 = micrófono, 2 = audio interno (MediaProjection). */
    public static void setAudioMode(int mode) {
        SharedPreferences s = sp();
        if (s != null) s.edit().putInt(K_AUDIO_MODE, mode).apply();
    }

    public static int getAudioMode() {
        SharedPreferences s = sp();
        return s == null ? 0 : s.getInt(K_AUDIO_MODE, 0);
    }
}
