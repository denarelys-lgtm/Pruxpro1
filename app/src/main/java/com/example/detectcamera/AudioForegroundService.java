package com.example.detectcamera;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcelable;
import android.os.PowerManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.example.detectcamera.core.PruxPrefs;

public class AudioForegroundService extends Service {

    private static final String TAG = "AudioFGS";
    private static final String CH_ID = "audio_capture";
    private static final int NOTIF_ID = 0xA0D10;

    public static final String ACTION_START = "com.example.detectcamera.AUDIO_START";
    public static final String ACTION_STOP  = "com.example.detectcamera.AUDIO_STOP";
    public static final String EXTRA_MODE   = "mode";
    public static final String EXTRA_PROJ_DATA = "proj_data";
    public static final String EXTRA_PROJ_CODE = "proj_code";

    private static final String KEY_RESULT_CODE = "EXTRA_RESULT_CODE";
    private static final String KEY_DATA        = "EXTRA_DATA";

    private static volatile boolean running = false;
    public static boolean isRunning() { return running; }

    private AudioStreamManager manager;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private int mode;
    private MediaProjection projection;

    public static void start(Context ctx, int mode, Intent projResult) {
        Intent i = new Intent(ctx, AudioForegroundService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_MODE, mode);

        if (projResult != null) {
            int resultCode = projResult.getIntExtra(KEY_RESULT_CODE, 0);
            i.putExtra(EXTRA_PROJ_CODE, resultCode);

            Parcelable data;
            if (Build.VERSION.SDK_INT >= 33) {
                data = projResult.getParcelableExtra(KEY_DATA, Intent.class);
            } else {
                @SuppressWarnings("deprecation")
                Parcelable tmp = projResult.getParcelableExtra(KEY_DATA);
                data = tmp;
            }
            if (data != null) {
                i.putExtra(EXTRA_PROJ_DATA, data);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, AudioForegroundService.class)
                .setAction(ACTION_STOP));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        manager = new AudioStreamManager();
        crearCanal();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;

        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            detenerTodo();
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) return START_STICKY;

        mode = intent.getIntExtra(EXTRA_MODE, 1);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mode == 2) {
            int code = intent.getIntExtra(EXTRA_PROJ_CODE, 0);
            Intent data;
            if (Build.VERSION.SDK_INT >= 33) {
                data = intent.getParcelableExtra(EXTRA_PROJ_DATA, Intent.class);
            } else {
                @SuppressWarnings("deprecation")
                Intent tmp = intent.getParcelableExtra(EXTRA_PROJ_DATA);
                data = tmp;
            }

            if (data != null && code != 0) {
                MediaProjectionManager mpm =
                        (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mpm != null) {
                    try {
                        projection = mpm.getMediaProjection(code, data);
                    } catch (Throwable t) {
                        Log.e(TAG, "getMediaProjection falló", t);
                        projection = null;
                    }
                }
            }
        }

        int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        if (mode == 1) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        if (mode == 2 && Build.VERSION.SDK_INT >= 34) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotif(), types);
            } else {
                startForeground(NOTIF_ID, buildNotif());
            }
        } catch (Throwable t) {
            Log.e(TAG, "startForeground con tipos falló, reintentando SPECIAL_USE", t);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, buildNotif(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIF_ID, buildNotif());
                }
            } catch (Throwable t2) {
                Log.e(TAG, "startForeground fallback falló", t2);
            }
        }

        adquirirLocks();

        try {
            manager.iniciarCaptura(mode, projection);
            running = true;
        } catch (Throwable t) {
            Log.e(TAG, "iniciarCaptura falló", t);
            running = false;
        }

        WatchdogAlarmReceiver.schedule(this);

        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.w(TAG, "onTaskRemoved: manteniendo servicio vivo");
        try {
            WatchdogAlarmReceiver.scheduleImmediate(this);
        } catch (Throwable ignored) {}
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        detenerTodo();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}

        if (manager != null && manager.isActivo()) {
            try {
                WatchdogAlarmReceiver.scheduleImmediate(this);
            } catch (Throwable ignored) {}
        }

        super.onDestroy();
    }

    private void detenerTodo() {
        try { manager.detenerCaptura(); } catch (Throwable ignored) {}
        try { WatchdogAlarmReceiver.cancel(this); } catch (Throwable ignored) {}
        liberarLocks();
        if (projection != null) {
            try { projection.stop(); } catch (Throwable ignored) {}
            projection = null;
        }
        running = false;
    }

    private void adquirirLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "detectcamera:audio");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(30 * 60 * 1000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo adquirir WakeLock", t);
        }

        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF, "detectcamera:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo adquirir WifiLock", t);
        }
    }

    private void liberarLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {}
        wakeLock = null;
        wifiLock = null;
    }

    private void crearCanal() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationChannel ch = new NotificationChannel(
                    CH_ID, "Captura de audio", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    private Notification buildNotif() {
        return new NotificationCompat.Builder(this, CH_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Captura de audio activa")
                .setContentText(mode == 2 ? "Audio interno" : "Micrófono")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
