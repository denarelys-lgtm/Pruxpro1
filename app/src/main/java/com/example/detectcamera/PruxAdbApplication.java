package com.example.detectcamera;

import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

/**
 * Punto de arranque de la autonomía ADB.
 *
 * <ol>
 *   <li>Intenta cargar/crear la identidad RSA.</li>
 *   <li>Si falla → pide al usuario re-emparejar (forceResetIdentity).</li>
 *   <li>Si funciona → arranca el auto-conector. La app se conecta sola.</li>
 * </ol>
 */
public final class PruxAdbApplication extends Application {

    private static final String TAG = "PruxApp";

    private static PruxAdbApplication instance;
    private AdbAutoConnector connector;

    public static PruxAdbApplication get() { return instance; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
    }

    /**
     * Llamar desde la Activity principal (o desde un foreground service).
     * {@code host} y {@code port} pueden venir de ajustes persistidos.
     */
    public void ensureAdbAutonomy(@NonNull String host, int port) {
        if (connector != null) return;

        try {
            PruxAdbConnectionManager mgr = PruxAdbConnectionManager.getInstance(this);
            connector = new AdbAutoConnector(this, mgr, host, port, new AdbAutoConnector.Listener() {
                @Override public void onConnected() {
                    Log.i(TAG, "ADB listo. Autonomía activa.");
                }
                @Override public void onDisconnected(Throwable cause) {
                    Log.w(TAG, "ADB caído, reconectando…", cause);
                }
            });
            connector.start();

        } catch (PruxAdbConnectionManager.AdbIdentityException e) {
            Log.e(TAG, "Identidad ADB no disponible.", e);
            askUserToRepair(e);
        }
    }

    private void askUserToRepair(@NonNull Throwable cause) {
        // Importante: aquí ya estamos fuera del lifecycle de una Activity.
        // En producción real, propaga esto a tu UI (LiveData, StateFlow, etc.).
        // Ejemplo mínimo con un diálogo global (requiere overlay o Activity activa):
        new AlertDialog.Builder(this)
                .setTitle("Reconectar ADB")
                .setMessage("Para volver a conectar el dispositivo hay que emparejarlo una vez más. ¿Continuar?")
                .setPositiveButton("Re-emparejar", (d, w) -> {
                    PruxAdbConnectionManager.forceResetIdentity(this);
                    // El usuario ahora debe emparejar por código en el dispositivo.
                    // Tu pantalla de pairing debe lanzarse aquí.
                })
                .setNegativeButton("Cancelar", null)
                .setCancelable(false)
                .show();
    }

    public void shutdownAdb() {
        if (connector != null) {
            connector.stop();
            connector = null;
        }
        PruxAdbConnectionManager.resetInstance();
    }
}
