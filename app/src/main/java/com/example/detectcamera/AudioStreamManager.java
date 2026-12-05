package com.example.detectcamera;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.util.Log;

import com.example.detectcamera.core.PruxCore;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;

public class AudioStreamManager {

    private static final String TAG = "AudioStreamManager";
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;

    // === Política de reintentos / errores ===
    private static final int MAX_ERRORES_LECTURA_CONSECUTIVOS = 20;
    private static final int MAX_REINTENTOS_RAPIDOS = 5;
    private static final long DELAY_RAPIDO_BASE_MS = 1_000;
    private static final long DELAY_RAPIDO_MAX_MS = 30_000;
    private static final int MAX_REINTENTOS_LENTOS = 15;
    private static final long DELAY_LENTO_MS = 30_000;
    private static final long PAUSA_SIN_DATOS_MS = 20;
    private static final long PAUSA_ERROR_LECTURA_MS = 20;

    private static final long JOIN_TIMEOUT_MS = 2_000;
    private static final long JOIN_FORCE_TIMEOUT_MS = 1_000;

    /** Callback opcional para el servicio/UI. */
    public interface AudioStateListener {
        void onAudioStreamError(String reason);
        void onAudioStreamRecovered();
        void onAudioStreamStopped();
    }

    private volatile AudioRecord audioRecord;
    private volatile boolean isRecording = false;
    private volatile boolean detencionSolicitada = false;
    private Thread recordingThread;
    private PipedOutputStream pipedOutputStream;
    private PipedInputStream pipedInputStream;

    private volatile AudioStateListener listener;
    private int modoActual = 0;
    private MediaProjection mediaProjectionActual;

    public void setListener(AudioStateListener l) {
        this.listener = l;
    }

    public boolean isRecording() {
        return isRecording;
    }

    // ============================================================
    //  INICIO
    // ============================================================

    public synchronized InputStream iniciarCaptura(int modo, MediaProjection mediaProjection) {
        detenerCaptura();

        this.modoActual = modo;
        this.mediaProjectionActual = mediaProjection;
        this.detencionSolicitada = false;

        int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        final int bufferSize = Math.max(minBufferSize > 0 ? minBufferSize * 4 : 8192, 8192);

        try {
            pipedOutputStream = new PipedOutputStream();
            pipedInputStream = new PipedInputStream(pipedOutputStream, bufferSize * 2);
        } catch (Exception e) {
            Log.e(TAG, "Error creando pipes: " + e.getMessage(), e);
            pipedOutputStream = null;
            pipedInputStream = null;
            notificarError("pipe_creation_failed");
            return null;
        }

        AudioRecord ar = crearAudioRecord(modo, mediaProjection, bufferSize);
        if (ar == null) {
            Log.e(TAG, "AudioRecord no se pudo inicializar inicialmente");
            descartarPipes();
            notificarError("init_failed");
            return null;
        }
        this.audioRecord = ar;

        isRecording = true;
        recordingThread = new Thread(() -> loopCaptura(bufferSize), "AudioStreamThread");
        recordingThread.start();

        notificarIniciado();
        Log.i(TAG, "Captura de audio iniciada (modo=" + modo + ")");
        return pipedInputStream;
    }

    // ============================================================
    //  HILO DE LECTURA (único dueño del ciclo de vida de AudioRecord)
    // ============================================================

    private void loopCaptura(int bufferSize) {
        byte[] buffer = new byte[bufferSize];
        int erroresLectura = 0;
        int reintentosRapidos = 0;
        int reintentosLentos = 0;

        try {
            // 1) Cabecera WAV (una sola vez por sesión de stream)
            try {
                escribirCabeceraWav(pipedOutputStream, SAMPLE_RATE, 1, 16);
            } catch (Exception e) {
                Log.e(TAG, "No se pudo escribir cabecera WAV: " + e.getMessage(), e);
                notificarError("header_failed");
                return; // finally cerrará todo
            }

            // 2) Bucle principal
            while (!detencionSolicitada) {
                // -- Asegurar AudioRecord válido (reabrir si murió) --
                if (audioRecord == null) {
                    AudioRecord nuevo = crearAudioRecord(modoActual, mediaProjectionActual, bufferSize);
                    if (nuevo == null) {
                        long delay;
                        if (reintentosRapidos < MAX_REINTENTOS_RAPIDOS) {
                            reintentosRapidos++;
                            delay = Math.min(
                                    DELAY_RAPIDO_BASE_MS * (1L << (reintentosRapidos - 1)),
                                    DELAY_RAPIDO_MAX_MS);
                            Log.w(TAG, "Reintento rápido reapertura #" + reintentosRapidos
                                    + " en " + delay + "ms");
                        } else if (reintentosLentos < MAX_REINTENTOS_LENTOS) {
                            reintentosLentos++;
                            delay = DELAY_LENTO_MS;
                            Log.w(TAG, "Reintento lento reapertura #" + reintentosLentos
                                    + " en " + delay + "ms");
                        } else {
                            Log.e(TAG, "Reapertura de AudioRecord agotada ("
                                    + reintentosRapidos + " rápidos + "
                                    + reintentosLentos + " lentos)");
                            notificarError("reopen_exhausted");
                            return; // finally cerrará todo
                        }
                        dormirInterrumpible(delay);
                        continue;
                    }
                    audioRecord = nuevo;
                    erroresLectura = 0;
                    Log.i(TAG, "AudioRecord recuperado");
                    notificarRecuperado();
                    reintentosRapidos = 0;
                    reintentosLentos = 0;
                }

                // -- Leer y clasificar resultado --
                int bytesRead;
                try {
                    bytesRead = audioRecord.read(buffer, 0, buffer.length);
                } catch (Exception e) {
                    Log.e(TAG, "Excepción en read(): " + e.getMessage(), e);
                    bytesRead = AudioRecord.ERROR_DEAD_OBJECT;
                }

                if (bytesRead > 0) {
                    // Datos válidos
                    erroresLectura = 0;
                    try {
                        pipedOutputStream.write(buffer, 0, bytesRead);
                        pipedOutputStream.flush();
                    } catch (Exception e) {
                        // El consumidor cerró el stream: terminamos limpiamente
                        Log.w(TAG, "Stream cerrado por consumidor: " + e.getMessage());
                        return;
                    }
                } else if (bytesRead == 0) {
                    // Sin datos: pausa breve, NO es error
                    dormirInterrumpible(PAUSA_SIN_DATOS_MS);
                } else {
                    // Error de lectura: distinguir tipo
                    erroresLectura++;
                    Log.w(TAG, "read() error: " + describirErrorRead(bytesRead)
                            + " (consecutivos=" + erroresLectura + ")");

                    if (bytesRead == AudioRecord.ERROR_DEAD_OBJECT) {
                        // Objeto muerto: reabrir inmediatamente
                        Log.e(TAG, "AudioRecord DEAD_OBJECT, reabriendo de inmediato");
                        AudioRecord viejo = audioRecord;
                        audioRecord = null;
                        liberarAudioRecord(viejo);
                        erroresLectura = 0;
                        continue;
                    }

                    if (erroresLectura >= MAX_ERRORES_LECTURA_CONSECUTIVOS) {
                        Log.e(TAG, "Demasiados errores consecutivos, reabriendo AudioRecord");
                        AudioRecord viejo = audioRecord;
                        audioRecord = null;
                        liberarAudioRecord(viejo);
                        erroresLectura = 0;
                    } else {
                        dormirInterrumpible(PAUSA_ERROR_LECTURA_MS);
                    }
                }
            }
        } finally {
            cerrarTodo();
        }
    }

    // ============================================================
    //  LIMPIEZA (siempre desde el hilo dueño)
    // ============================================================

    private void cerrarTodo() {
        // Cierra el pipe de escritura: el consumidor recibe EOF limpio
        cerrarPipeEscritura();
        // Solo ahora el AudioRecord puede liberarse con seguridad
        AudioRecord ar = audioRecord;
        audioRecord = null;
        liberarAudioRecord(ar);
        isRecording = false;
        notificarDetenido();
        Log.i(TAG, "Captura de audio finalizada y recursos liberados");
    }

    private void cerrarPipeEscritura() {
        if (pipedOutputStream != null) {
            try { pipedOutputStream.close(); } catch (Exception ignored) {}
            pipedOutputStream = null;
        }
    }

    /** Cierra ambos extremos (solo en rutas de error donde el consumidor nunca recibió el stream). */
    private void descartarPipes() {
        cerrarPipeEscritura();
        if (pipedInputStream != null) {
            try { pipedInputStream.close(); } catch (Exception ignored) {}
            pipedInputStream = null;
        }
    }

    private void liberarAudioRecord(AudioRecord ar) {
        if (ar == null) return;
        try {
            if (ar.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                ar.stop();
            }
        } catch (Exception ignored) {}
        try {
            ar.release();
        } catch (Exception ignored) {}
    }

    // ============================================================
    //  DETENCIÓN
    // ============================================================

    public synchronized void detenerCaptura() {
        detencionSolicitada = true;

        // 1) Desbloquear un read() en curso (stop es seguro desde otro hilo; release NO)
        AudioRecord ar = audioRecord;
        if (ar != null) {
            try {
                if (ar.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    ar.stop();
                }
            } catch (Exception ignored) {}
        }

        // 2) Desbloquear un write() bloqueado cerrando el pipe
        cerrarPipeEscritura();

        // 3) Esperar a que el hilo termine (él libera el AudioRecord)
        Thread t = recordingThread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(JOIN_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                Log.w(TAG, "Hilo de audio no terminó en " + JOIN_TIMEOUT_MS + "ms, interrumpiendo");
                t.interrupt();
                try {
                    t.join(JOIN_FORCE_TIMEOUT_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (t.isAlive()) {
                Log.e(TAG, "Hilo de audio sigue vivo; se deja terminar por sí solo (no se libera AudioRecord aquí)");
            } else {
                recordingThread = null;
            }
        } else {
            recordingThread = null;
        }

        isRecording = false;
    }

    // ============================================================
    //  HELPERS
    // ============================================================

    private AudioRecord crearAudioRecord(int modo, MediaProjection mp, int bufferSize) {
        AudioRecord ar = null;
        try {
            if (modo == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mp != null) {
                AudioPlaybackCaptureConfiguration config =
                        new AudioPlaybackCaptureConfiguration.Builder(mp)
                                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                                .build();

                AudioFormat format = new AudioFormat.Builder()
                        .setEncoding(AUDIO_FORMAT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG)
                        .build();

                ar = new AudioRecord.Builder()
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufferSize)
                        .setAudioPlaybackCaptureConfig(config)
                        .build();
            } else {
                ar = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        CHANNEL_CONFIG,
                        AUDIO_FORMAT,
                        bufferSize);
            }

            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord no inicializado");
                liberarAudioRecord(ar);
                return null;
            }

            try {
                ar.startRecording();
            } catch (Exception e) {
                Log.e(TAG, "startRecording falló: " + e.getMessage(), e);
                liberarAudioRecord(ar);
                return null;
            }

            if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.e(TAG, "AudioRecord no está grabando tras startRecording");
                liberarAudioRecord(ar);
                return null;
            }

            return ar;
        } catch (Exception e) {
            Log.e(TAG, "Excepción creando AudioRecord: " + e.getMessage(), e);
            liberarAudioRecord(ar);
            return null;
        }
    }

    private String describirErrorRead(int code) {
        switch (code) {
            case AudioRecord.ERROR_INVALID_OPERATION:
                return "ERROR_INVALID_OPERATION";
            case AudioRecord.ERROR_BAD_VALUE:
                return "ERROR_BAD_VALUE";
            case AudioRecord.ERROR_DEAD_OBJECT:
                return "ERROR_DEAD_OBJECT";
            case AudioRecord.ERROR:
                return "ERROR";
            default:
                return "ERROR_DESCONOCIDO(" + code + ")";
        }
    }

    private void dormirInterrumpible(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ============================================================
    //  NOTIFICACIONES (listener + PruxCore)
    // ============================================================

    private void notificarIniciado() {
        try {
            PruxCore core = PruxCore.get();
            if (core != null) {
                core.setState("audio", "RUNNING");
                core.publish("AUDIO_STREAM_STARTED", "AudioStreamManager", null);
            }
        } catch (Throwable ignored) {}
    }

    private void notificarError(String reason) {
    AudioStateListener l = listener;
    if (l != null) {
        try { l.onAudioStreamError(reason); } catch (Exception ignored) {}
    }
    try {
        PruxCore core = PruxCore.get();
        if (core != null) {
            core.setState("audio", "ERROR");
            java.util.Map<String, String> payload = new java.util.HashMap<>();
            payload.put("reason", reason != null ? reason : "unknown");
            core.publish("AUDIO_STREAM_ERROR", "AudioStreamManager", payload);
        }
    } catch (Throwable ignored) {}
}

    private void notificarRecuperado() {
        AudioStateListener l = listener;
        if (l != null) {
            try { l.onAudioStreamRecovered(); } catch (Exception ignored) {}
        }
        try {
            PruxCore core = PruxCore.get();
            if (core != null) {
                core.setState("audio", "RUNNING");
                core.publish("AUDIO_STREAM_RECOVERED", "AudioStreamManager", null);
            }
        } catch (Throwable ignored) {}
    }

    private void notificarDetenido() {
        AudioStateListener l = listener;
        if (l != null) {
            try { l.onAudioStreamStopped(); } catch (Exception ignored) {}
        }
        try {
            PruxCore core = PruxCore.get();
            if (core != null) {
                core.setState("audio", "STOPPED");
                core.publish("AUDIO_STREAM_STOPPED", "AudioStreamManager", null);
            }
        } catch (Throwable ignored) {}
    }

    // ============================================================
    //  CABECERA WAV
    // ============================================================

    private void escribirCabeceraWav(OutputStream out, int sampleRate, int channels, int bitsPerSample) throws Exception {
        byte[] header = new byte[44];
        long totalDataLen = 0x7fffffffL;
        long longSampleRate = sampleRate;
        long byteRate = sampleRate * channels * (bitsPerSample / 8);

        header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
        header[4] = (byte) (totalDataLen & 0xff);
        header[5] = (byte) ((totalDataLen >> 8) & 0xff);
        header[6] = (byte) ((totalDataLen >> 16) & 0xff);
        header[7] = (byte) ((totalDataLen >> 24) & 0xff);
        header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
        header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0;
        header[20] = 1; header[21] = 0;
        header[22] = (byte) channels; header[23] = 0;
        header[24] = (byte) (longSampleRate & 0xff);
        header[25] = (byte) ((longSampleRate >> 8) & 0xff);
        header[26] = (byte) ((longSampleRate >> 16) & 0xff);
        header[27] = (byte) ((longSampleRate >> 24) & 0xff);
        header[28] = (byte) (byteRate & 0xff);
        header[29] = (byte) ((byteRate >> 8) & 0xff);
        header[30] = (byte) ((byteRate >> 16) & 0xff);
        header[31] = (byte) ((byteRate >> 24) & 0xff);
        header[32] = (byte) (channels * (bitsPerSample / 8)); header[33] = 0;
        header[34] = (byte) bitsPerSample; header[35] = 0;
        header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
        header[40] = (byte) (totalDataLen & 0xff);
        header[41] = (byte) ((totalDataLen >> 8) & 0xff);
        header[42] = (byte) ((totalDataLen >> 16) & 0xff);
        header[43] = (byte) ((totalDataLen >> 24) & 0xff);

        out.write(header, 0, 44);
        out.flush();
    }
}
