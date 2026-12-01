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
import com.example.detectcamera.core.PruxPrefs;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

public class AudioStreamManager {

    private static final String TAG = "AudioStreamManager";
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int MAX_ERRORES_CONSECUTIVOS = 5;

    private AudioRecord audioRecord;
    private volatile boolean isRecording = false;
    private Thread recordingThread;
    private PipedOutputStream pipedOutputStream;

    private volatile int ultimoModo = 0;
    private volatile MediaProjection ultimaProjection;

    private final ScheduledExecutorService recoveryExec =
            Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AudioRecovery");
                    t.setDaemon(true);
                    return t;
                }
            });

    public synchronized InputStream iniciarCaptura(int modo, MediaProjection mediaProjection) {
        PruxPrefs.init(null == null ? null : null); // no-op safe placeholder avoided
        if (modo == 0) {
            detenerCaptura();
            PruxPrefs.setAudioMode(0);
            return null;
        }

        detenerCaptura();

        ultimoModo = modo;
        ultimaProjection = mediaProjection;
        PruxPrefs.setAudioMode(modo);

        return abrirCaptura(modo, mediaProjection, true);
    }

    private InputStream abrirCaptura(int modo, MediaProjection mp, boolean escribirCabecera) {
        int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        int bufferSize = Math.max(minBufferSize * 4, 8192);

        try {
            audioRecord = crearAudioRecord(modo, mp, bufferSize);
            if (audioRecord == null || audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord no inicializado (modo=" + modo + ")");
                limpiarAudioRecord();
                reportarError("AUDIO_INIT_FAILED");
                return null;
            }

            audioRecord.startRecording();
            isRecording = true;

            pipedOutputStream = new PipedOutputStream();
            PipedInputStream pipedInputStream =
                    new PipedInputStream(pipedOutputStream, bufferSize * 2);

            final int finalBufferSize = bufferSize;
            recordingThread = new Thread(
                    () -> runAudioLoop(finalBufferSize, escribirCabecera),
                    "AudioStreamThread");
            recordingThread.start();

            return pipedInputStream;

        } catch (Exception e) {
            Log.e(TAG, "Error iniciando AudioRecord", e);
            limpiarAudioRecord();
            reportarError("AUDIO_OPEN_EXCEPTION");
            return null;
        }
    }

    private AudioRecord crearAudioRecord(int modo, MediaProjection mp, int bufferSize) {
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

            return new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(config)
                    .build();
        }

        return new AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize);
    }

    private void runAudioLoop(int bufferSize, boolean escribirCabecera) {
        byte[] buffer = new byte[bufferSize];
        int erroresConsecutivos = 0;
        boolean fueErrorAudio = false;

        try {
            if (escribirCabecera) {
                escribirCabeceraWav(pipedOutputStream, SAMPLE_RATE, 1, 16);
            }

            while (isRecording && !Thread.currentThread().isInterrupted()) {
                int bytesRead = audioRecord.read(buffer, 0, buffer.length);

                if (bytesRead > 0) {
                    erroresConsecutivos = 0;
                    pipedOutputStream.write(buffer, 0, bytesRead);
                    pipedOutputStream.flush();
                } else if (bytesRead < 0) {
                    Log.e(TAG, "AudioRecord.read()=" + bytesRead);
                    erroresConsecutivos++;
                    if (erroresConsecutivos >= MAX_ERRORES_CONSECUTIVOS) {
                        fueErrorAudio = true;
                        break;
                    }
                    Thread.sleep(200);
                } else {
                    Thread.sleep(20);
                }
            }
        } catch (IOException io) {
            Log.d(TAG, "Cliente cerró el stream de audio");
            PruxPrefs.setAudioMode(0);
            ultimoModo = 0;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.e(TAG, "Hilo de audio caído", e);
            fueErrorAudio = true;
        } finally {
            limpiarAudioRecord();
            if (fueErrorAudio && ultimoModo != 0 && pipedOutputStream != null) {
                programarReintento();
            }
        }
    }

    private void limpiarAudioRecord() {
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) {}
            try { audioRecord.release(); } catch (Exception ignored) {}
            audioRecord = null;
        }
    }

    private void programarReintento() {
        reportarError("AUDIO_DEAD_OBJECT");
        recoveryExec.schedule(() -> {
            synchronized (AudioStreamManager.this) {
                if (ultimoModo == 0 || pipedOutputStream == null) return;
                if (audioRecord != null) return;
                Log.w(TAG, "Rearmando AudioRecord (modo=" + ultimoModo + ")");
                reabrirAudioInterno();
            }
        }, 1, TimeUnit.SECONDS);
    }

    private void reabrirAudioInterno() {
        int modo = ultimoModo;
        MediaProjection mp = ultimaProjection;
        int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        int bufferSize = Math.max(minBufferSize * 4, 8192);
        try {
            audioRecord = crearAudioRecord(modo, mp, bufferSize);
            if (audioRecord == null || audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "Rearme falló, AudioRecord no inicializado");
                limpiarAudioRecord();
                return;
            }
            audioRecord.startRecording();
            isRecording = true;
            final int finalBufferSize = bufferSize;
            recordingThread = new Thread(
                    () -> runAudioLoop(finalBufferSize, false),
                    "AudioStreamThread");
            recordingThread.start();
        } catch (Exception e) {
            Log.e(TAG, "reabrirAudioInterno falló", e);
            limpiarAudioRecord();
        }
    }

    private void reportarError(String event) {
        PruxCore core = PruxCore.get();
        if (core != null) core.reportComponent("audio", "ERROR", event, null);
    }

    public synchronized void detenerCaptura() {
        isRecording = false;
        ultimoModo = 0;
        ultimaProjection = null;
        if (recordingThread != null) {
            recordingThread.interrupt();
            recordingThread = null;
        }
        limpiarAudioRecord();
        if (pipedOutputStream != null) {
            try { pipedOutputStream.close(); } catch (Exception ignored) {}
            pipedOutputStream = null;
        }
    }

    public synchronized boolean isActivo() {
        return isRecording && audioRecord != null
                && audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING;
    }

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
    }
}
