package com.example.detectcamera;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.*;
import android.util.Log;

import androidx.core.app.NotificationCompat;

public class AudioForegroundService extends Service {

    private static final String TAG = "AudioFGS";
    private static final String CH_ID = "audio_capture";
    private static final int NOTIF_ID = 0xA0D10;

    public static final String ACTION_START = "com.example.detectcamera.AUDIO_START";
    public static final String ACTION_STOP  = "com.example.detectcamera.AUDIO_STOP";
    public static final String EXTRA_MODE   = "mode";
    public static final String EXTRA_PROJ_DATA = "proj_data";
    public static final String EXTRA_PROJ_CODE = "proj_code";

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
            i.putExtra(EXTRA_PROJ_CODE, projResult.getIntExtra(
                    MediaProjectionManager.EXTRA_RESULT_CODE, 0));
            i.putExtra(EXTRA_PROJ_DATA, projResult.getParcelableExtra(
                    MediaProjectionManager.EXTRA_DATA));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, AudioForegroundService.class).setAction(ACTION_STOP));
    }

    @Override public void onCreate() {
        super.onCreate();
        manager = new AudioStreamManager();
        crearCanal();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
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
            Intent data = intent.getParcelableExtra(EXTRA_PROJ_DATA);
            if (data != null && code != 0) {
                MediaProjectionManager mpm =
                        (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                projection = mpm.getMediaProjection(code, data);
            }
        }

        // FGS types (Android 14+)
        int types = (mode == 1 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0)
                  | (mode == 2 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotif(), types);
        } else {
            startForeground(NOTIF_ID, buildNotif());
        }

        adquirirLocks();

        manager.iniciarCaptura(mode, projection);
        running = true;

        // Watchdog externo: si nadie lo paró, se reprograma solo
        WatchdogAlarmReceiver.schedule(this);

        return START_STICKY; // si LMK nos mata, Android nos recrea
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // El usuario deslizó la app de recientes. NO morimos.
        Log.w(TAG, "onTaskRemoved: manteniendo servicio vivo");
        WatchdogAlarmReceiver.scheduleImmediate(this);
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        running = false;
        detenerTodo();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        // Auto-relanzar si fue kill inesperado
        if (manager.isActivo()) {
            WatchdogAlarmReceiver.scheduleImmediate(this);
        }
        super.onDestroy();
    }

    private void detenerTodo() {
        manager.detenerCaptura();
        WatchdogAlarmReceiver.cancel(this);
        liberarLocks();
        running = false;
    }

    private void adquirirLocks() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "detectcamera:audio");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();  // sin timeout: el FGS lo libera al morir

        WifiManager wm = (WifiManager) getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "detectcamera:wifi");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
    }

    private void liberarLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
    }

    private void crearCanal() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel ch = new NotificationChannel(
                CH_ID, "Captura de audio", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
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

    @Override public IBinder onBind(Intent intent) { return null; }
}
