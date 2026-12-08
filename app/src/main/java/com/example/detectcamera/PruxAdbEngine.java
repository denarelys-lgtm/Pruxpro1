package com.example.detectcamera;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.example.detectcamera.core.PruxCore;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbPairingService;
import io.github.muntashirakon.adb.AdbStream;

/** Motor de conexión ADB inalámbrica para Prux. */
public final class PruxAdbEngine {
    private static final String TAG = "PruxAdbEngine";
    private static final long AUTOCONNECT_TIMEOUT_MS = 60_000L;
    private static final long MONITOR_INTERVAL_MS = 30_000L;

    private static volatile PruxAdbEngine instance;

    private final Context appContext;
    private final Object connectionLock = new Object();

    private volatile boolean connected = false;
    private volatile boolean monitoring = false;
    private volatile Thread monitorThread;

    /** Callback único usado por MainActivity, BootReceiver y PruxPrivilegedBridge. */
    public interface Callback { void onResult(boolean ok, String message); }

    private PruxAdbEngine(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static PruxAdbEngine get(@NonNull Context context) {
        if (instance == null) {
            synchronized (PruxAdbEngine.class) {
                if (instance == null) {
                    instance = new PruxAdbEngine(context);
                }
            }
        }
        return instance;
    }

    public boolean isConnected() { return connected; }

    // ------------------------------------------------------------------ pair

    public void pair(@NonNull String host, int port, @NonNull String code,
                     @Nullable Callback callback) {
        new Thread(() -> {
            boolean ok = false;
            String message = "Fallo desconocido";
            try {
                AbsAdbConnectionManager manager =
                        PruxAdbConnectionManager.getInstance(appContext);
                AdbPairingService service = new AdbPairingService(host, port);
                ok = manager.pair(service, code);
                if (ok) {
                    try { manager.autoConnect(appContext, 15_000L); }
                    catch (Throwable ignored) {}
                    markConnected();
                    message = "Pareado correctamente";
                } else {
                    message = "Pareado rechazado";
                }
            } catch (Throwable e) {
                message = "Error: " + e.getMessage();
                Log.e(TAG, "pair() falló", e);
            }
            if (callback != null) callback.onResult(ok, message);
        }, "prux-adb-pair").start();
    }

    // -------------------------------------------------------------- reconnect

    public void reconnect(@Nullable Callback callback) {
        new Thread(() -> {
            boolean ok;
            String message;
            try {
                AbsAdbConnectionManager manager =
                        PruxAdbConnectionManager.getInstance(appContext);
                ok = ensureConnected(manager);
                message = ok ? "Conectado" : "No se pudo conectar";
                if (ok) markConnected(); else markDisconnected();
            } catch (Throwable e) {
                ok = false;
                message = "Error: " + e.getMessage();
                Log.e(TAG, "reconnect() falló", e);
                markDisconnected();
            }
            if (callback != null) callback.onResult(ok, message);
        }, "prux-adb-reconnect").start();
    }

    public boolean connect() {
        synchronized (connectionLock) {
            try {
                AbsAdbConnectionManager manager =
                        PruxAdbConnectionManager.getInstance(appContext);
                if (ensureConnected(manager)) {
                    markConnected();
                    return true;
                }
            } catch (Throwable e) {
                Log.e(TAG, "connect() falló", e);
            }
            markDisconnected();
            return false;
        }
    }

    // -------------------------------------------------------- executeAllowed

    public void executeAllowed(@NonNull String command, @Nullable Callback callback) {
        new Thread(() -> {
            boolean ok = false;
            String response = "";
            AdbStream stream = null;
            try {
                AbsAdbConnectionManager manager =
                        PruxAdbConnectionManager.getInstance(appContext);
                if (!connected && !ensureConnected(manager)) {
                    throw new IllegalStateException("ADB no conectado");
                }
                stream = manager.openStream("shell:" + command);
                if (stream != null) {
                    try (InputStream is = stream.openInputStream()) {
                        byte[] buf = new byte[4096];
                        int n;
                        StringBuilder sb = new StringBuilder();
                        while ((n = is.read(buf)) > 0) {
                            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                        response = sb.toString();
                    }
                    ok = true;
                }
            } catch (Throwable e) {
                response = e.getMessage() == null ? "error" : e.getMessage();
                Log.e(TAG, "executeAllowed falló: " + command, e);
            } finally {
                if (stream != null) {
                    try { stream.close(); } catch (Throwable ignored) {}
                }
            }
            if (callback != null) callback.onResult(ok, response);
        }, "prux-adb-exec").start();
    }

    // -------------------------------------------------- monitoring persistente

    public void startPersistentMonitoring() {
        if (monitoring) return;
        monitoring = true;
        monitorThread = new Thread(() -> {
            while (monitoring) {
                try {
                    Thread.sleep(MONITOR_INTERVAL_MS);
                    if (!connected) {
                        try {
                            AbsAdbConnectionManager manager =
                                    PruxAdbConnectionManager.getInstance(appContext);
                            if (ensureConnected(manager)) markConnected();
                        } catch (Throwable ignored) {}
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "prux-adb-monitor");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    public void stopPersistentMonitoring() {
        monitoring = false;
        if (monitorThread != null) monitorThread.interrupt();
    }

    // --------------------------------------------------------------- internos

    private boolean ensureConnected(AbsAdbConnectionManager manager) {
        try { AdbPortResolver.enableWirelessDebugging(appContext); }
        catch (Throwable ignored) {}

        try {
            if (manager.autoConnect(appContext, AUTOCONNECT_TIMEOUT_MS)) {
                threadSleep(500L);
                return true;
            }
        } catch (Throwable e) {
            Log.d(TAG, "autoConnect falló: " + e.getMessage());
        }
        return false;
    }

    private void markConnected() {
        connected = true;
        broadcastState(true);
        PruxCore core = PruxCore.get();
        if (core != null) core.setState("adb", "RUNNING");
    }

    private void markDisconnected() {
        connected = false;
        broadcastState(false);
        PruxCore core = PruxCore.get();
        if (core != null) core.setState("adb", "DISCONNECTED");
    }

    private void broadcastState(boolean available) {
        try {
            Intent event = new Intent("com.example.detectcamera.PRUX_ADB_STATE");
            event.putExtra("available", available);
            appContext.sendBroadcast(event);
        } catch (Throwable ignored) {}
    }

    private static void threadSleep(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
