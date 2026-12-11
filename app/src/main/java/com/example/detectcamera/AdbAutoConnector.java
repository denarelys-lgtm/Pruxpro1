package com.example.detectcamera;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Mantiene viva la conexión ADB y la restablece automáticamente.
 *
 * <p>La identidad RSA no cambia entre reconexiones → el pairing sobrevive a
 * cualquier caída de red, reinicio de la app o reboot del dispositivo. El
 * usuario nunca vuelve a ver la pantalla de emparejamiento.
 *
 * <p>Estrategia:
 * <ul>
 *   <li>Bucle en thread daemon con backoff exponencial (1s → 60s).</li>
 *   <li>Keep-alive cada 15s mientras está conectado.</li>
 *   <li>{@link ConnectivityManager.NetworkCallback} para reintentar de inmediato
 *       cuando vuelve la red (sin esperar al backoff).</li>
 *   <li>Notificación a {@link Listener} para que la UI refleje el estado.</li>
 * </ul>
 */
public final class AdbAutoConnector {

    private static final String TAG = "PruxAdbConnector";

    private static final long BACKOFF_MIN_MS  = 1_000L;
    private static final long BACKOFF_MAX_MS  = 60_000L;
    private static final long KEEPALIVE_MS    = 15_000L;
    private static final long NETWORK_POLL_MS = 2_000L;

    public interface Listener {
        default void onConnecting() {}
        default void onConnected() {}
        default void onDisconnected(@Nullable Throwable cause) {}
        default void onReconnecting(int attempt, long delayMs) {}
    }

    private final Context appContext;
    private final PruxAdbConnectionManager manager;
    private final String host;
    private final int port;
    private final Listener listener;

    private final Object lock = new Object();
    private volatile boolean running;
    private volatile boolean networkAvailable = true;
    private Thread worker;
    private ConnectivityManager.NetworkCallback networkCallback;

    public AdbAutoConnector(@NonNull Context context,
                            @NonNull PruxAdbConnectionManager manager,
                            @NonNull String host,
                            int port,
                            @Nullable Listener listener) {
        this.appContext = context.getApplicationContext();
        this.manager    = manager;
        this.host       = host;
        this.port       = port;
        this.listener   = listener;
    }

    public void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
            registerNetworkCallback();
            worker = new Thread(this::loop, "PruxAdbAutoConnector");
            worker.setDaemon(true);
            worker.start();
            Log.i(TAG, "Auto-conector iniciado → " + host + ":" + port);
        }
    }

    public void stop() {
        synchronized (lock) {
            running = false;
            unregisterNetworkCallback();
            if (worker != null) {
                worker.interrupt();
                worker = null;
            }
            Log.i(TAG, "Auto-conector detenido.");
        }
    }

    private void loop() {
        long backoff = BACKOFF_MIN_MS;
        int  attempt = 0;
        boolean wasConnected = false;

        while (running) {
            try {
                if (!networkAvailable) {
                    Thread.sleep(NETWORK_POLL_MS);
                    continue;
                }

                if (!manager.isConnected()) {
                    if (listener != null) listener.onConnecting();
                    manager.connect(host, port);
                }

                if (!wasConnected) {
                    wasConnected = true;
                    attempt = 0;
                    backoff = BACKOFF_MIN_MS;
                    Log.i(TAG, "ADB conectado.");
                    if (listener != null) listener.onConnected();
                }

                Thread.sleep(KEEPALIVE_MS);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (wasConnected) {
                    wasConnected = false;
                    Log.w(TAG, "Conexión ADB perdida.", e);
                    if (listener != null) listener.onDisconnected(e);
                }
                attempt++;
                Log.w(TAG, "Reintento #" + attempt + " en " + backoff + "ms", e);
                if (listener != null) listener.onReconnecting(attempt, backoff);

                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                backoff = Math.min(backoff * 2, BACKOFF_MAX_MS);
            }
        }

        if (wasConnected) {
            try { manager.disconnect(); } catch (Exception ignored) {}
        }
    }

    private void registerNetworkCallback() {
        ConnectivityManager cm = (ConnectivityManager)
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;

        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build();

        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(@NonNull Network network) {
                Log.i(TAG, "Red disponible.");
                networkAvailable = true;
            }
            @Override public void onLost(@NonNull Network network) {
                Log.w(TAG, "Red perdida.");
                networkAvailable = false;
            }
        };

        try {
            cm.registerNetworkCallback(req, networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "No se pudo registrar NetworkCallback", e);
        }
    }

    private void unregisterNetworkCallback() {
        ConnectivityManager cm = (ConnectivityManager)
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null && networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) {}
        }
        networkCallback = null;
    }
}
