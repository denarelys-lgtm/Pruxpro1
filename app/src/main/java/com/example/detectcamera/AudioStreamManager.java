package com.example.detectcamera;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.example.detectcamera.core.PruxCore;
import com.example.detectcamera.core.PruxPrefs;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class AudioStreamManager {

    private static final String TAG = "AudioStreamManager";
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int MAX_ERRORES_CONSECUTIVOS = 5;
    private static final long RETRY_INITIAL_MS = 1000L;
    private static final long RETRY_MAX_MS = 30000L;
    private static final long STALL_MS = 3000L;
    private static final int QUEUE_CAP = 32;

    private static final class CaptureSession {
        final int mode;
        final MediaProjection projection;
        final ArrayBlockingQueue<byte[]> queue;
        final AudioQueueInputStream input;
        final AtomicLong ultimoByte = new AtomicLong(System.currentTimeMillis());

        volatile boolean running = true;
        volatile AudioRecord recorder;
        volatile Thread thread;
        volatile ScheduledFuture<?> retryFuture;
        volatile ScheduledFuture<?> watchdogFuture;
        volatile int retryCount = 0;

        AcousticEchoCanceler aec;
        NoiseSuppressor ns;
        AutomaticGainControl agc;

        CaptureSession(int mode, MediaProjection projection, AudioQueueInputStream input) {
            this.mode = mode;
            this.projection = projection;
            this.input = input;
            this.queue = new ArrayBlockingQueue<>(QUEUE_CAP);
        }
    }

    private final ScheduledExecutorService recoveryExec =
            Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AudioRecovery");
                    t.setDaemon(true);
                    return t;
                }
            });

    private volatile CaptureSession currentSession;

    public synchronized InputStream iniciarCaptura(int modo, MediaProjection mediaProjection) {
        detenerCapturaInterno(false);

        if (modo == 0) {
            PruxPrefs.setAudioMode(0);
            return null;
        }

        if (modo != 1 && modo != 2) {
            Log.e(TAG, "Modo de audio no válido: " + modo);
            PruxPrefs.setAudioMode(0);
            return null;
        }

        if (modo == 2 && (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || mediaProjection == null)) {
            Log.e(TAG, "Audio interno requiere Android 10+ y MediaProjection activo");
            reportarError("AUDIO_INTERNAL_PROJECTION_REQUIRED");
            PruxPrefs.setAudioMode(0);
            return null;
        }

        AudioQueueInputStream input = new AudioQueueInputStream(QUEUE_CAP);
        CaptureSession session = new CaptureSession(modo, mediaProjection, input);

        currentSession = session;
        PruxPrefs.setAudioMode(modo);

        if (modo == 2 && mediaProjection != null) {
            try {
                mediaProjection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        reportarError("PROJECTION_REVOKED");
                        detenerPorRevocacion(session);
                    }
                }, new Handler(Looper.getMainLooper()));
            } catch (Throwable t) {
                Log.w(TAG, "No se pudo registrar callback de MediaProjection", t);
            }
        }

        iniciarAudioRecord(session, true);
        return input;
    }

    private void iniciarAudioRecord(CaptureSession session, boolean primerInicio) {
        if (session == null || !session.running || currentSession != session) {
            return;
        }

        AudioRecord nuevoRecord = null;

        try {
            int minBufferSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
            if (minBufferSize <= 0) minBufferSize = 8192;
            int bufferSize = Math.max(minBufferSize * 4, 8192);

            nuevoRecord = crearAudioRecord(session.mode, session.projection, bufferSize);

            if (nuevoRecord == null
                    || nuevoRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                if (nuevoRecord != null) {
                    try { nuevoRecord.release(); } catch (Exception ignored) {}
                }
                Log.e(TAG, "AudioRecord no inicializado (modo=" + session.mode + ")");
                reportarError("AUDIO_INIT_FAILED");
                programarReintento(session);
                return;
            }

            nuevoRecord.startRecording();

            if (nuevoRecord.getRecordingState()
                    != AudioRecord.RECORDSTATE_RECORDING) {
                try { nuevoRecord.stop(); } catch (Exception ignored) {}
                try { nuevoRecord.release(); } catch (Exception ignored) {}
                reportarError("AUDIO_START_FAILED");
                programarReintento(session);
                return;
            }

            if (session.mode == 1) {
                int sid = nuevoRecord.getAudioSessionId();
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        session.aec = AcousticEchoCanceler.create(sid);
                        if (session.aec != null) session.aec.setEnabled(true);
                    }
                } catch (Throwable ignored) {}
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        session.ns = NoiseSuppressor.create(sid);
                        if (session.ns != null) session.ns.setEnabled(true);
                    }
                } catch (Throwable ignored) {}
                try {
                    if (AutomaticGainControl.isAvailable()) {
                        session.agc = AutomaticGainControl.create(sid);
                        if (session.agc != null) session.agc.setEnabled(true);
                    }
                } catch (Throwable ignored) {}
            }

            session.recorder = nuevoRecord;
            session.retryCount = 0;
            session.ultimoByte.set(System.currentTimeMillis());

            final AudioRecord recordParaHilo = nuevoRecord;
            Thread thread = new Thread(
                    () -> ejecutarBucleAudio(session, recordParaHilo, bufferSize),
                    "AudioStreamThread");
            session.thread = thread;
            thread.start();

            session.watchdogFuture = recoveryExec.scheduleWithFixedDelay(() -> {
                if (!session.running || currentSession != session) return;
                long ahora = System.currentTimeMillis();
                if (ahora - session.ultimoByte.get() > STALL_MS) {
                    Log.w(TAG, "Audio estancado " + STALL_MS + "ms, reiniciando");
                    reportarError("AUDIO_STALLED");
                    try {
                        if (session.recorder != null) session.recorder.stop();
                    } catch (Throwable ignored) {}
                }
            }, 2, 2, TimeUnit.SECONDS);

            Log.i(TAG, "AudioRecord activo, modo=" + session.mode);

        } catch (SecurityException e) {
            if (nuevoRecord != null) {
                try { nuevoRecord.release(); } catch (Exception ignored) {}
            }
            Log.e(TAG, "Permiso de micrófono no disponible", e);
            reportarError("AUDIO_PERMISSION_DENIED");
            programarReintento(session);

        } catch (Exception e) {
            if (nuevoRecord != null) {
                try { nuevoRecord.release(); } catch (Exception ignored) {}
            }
            Log.e(TAG, "Error creando/iniciando AudioRecord", e);
            reportarError("AUDIO_OPEN_EXCEPTION");
            programarReintento(session);
        }
    }

    private AudioRecord crearAudioRecord(int modo, MediaProjection projection, int bufferSize) {
        if (modo == 2) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || projection == null) {
                return null;
            }

            AudioPlaybackCaptureConfiguration config =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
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

    private void ejecutarBucleAudio(CaptureSession session, AudioRecord record, int bufferSize) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        final int FRAME = Math.max(bufferSize / 4, 2048);
        byte[] scratch = new byte[FRAME];
        int erroresConsecutivos = 0;
        boolean recuperar = false;

        try {
            while (session.running
                    && currentSession == session
                    && !Thread.currentThread().isInterrupted()) {

                int bytesRead = record.read(scratch, 0, scratch.length, AudioRecord.READ_BLOCKING);

                if (bytesRead > 0) {
                    erroresConsecutivos = 0;
                    session.ultimoByte.set(System.currentTimeMillis());

                    byte[] frame = new byte[bytesRead];
                    System.arraycopy(scratch, 0, frame, 0, bytesRead);

                    if (!session.queue.offer(frame)) {
                        session.queue.poll();
                        session.queue.offer(frame);
                    }

                } else if (bytesRead == 0) {
                    if (++erroresConsecutivos >= MAX_ERRORES_CONSECUTIVOS) {
                        recuperar = true;
                        break;
                    }
                    Thread.sleep(50L);
                } else {
                    if (++erroresConsecutivos >= MAX_ERRORES_CONSECUTIVOS) {
                        recuperar = true;
                        break;
                    }
                    Thread.sleep(200L);
                }
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

        } catch (Exception e) {
            Log.e(TAG, "Error en hilo de captura", e);
            reportarError("AUDIO_CAPTURE_LOOP_FAILED");
            recuperar = true;

        } finally {
            liberarAudioRecord(session, record);
            if (recuperar && session.running && currentSession == session) {
                programarReintento(session);
            }
        }
    }

    private void liberarAudioRecord(CaptureSession session, AudioRecord record) {
        if (record == null) return;
        if (session.recorder == record) session.recorder = null;
        try {
            if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop();
            }
        } catch (Throwable ignored) {}
        try { record.release(); } catch (Throwable ignored) {}
    }

    private synchronized void programarReintento(CaptureSession session) {
        if (session == null || !session.running || currentSession != session) return;
        if (session.retryFuture != null && !session.retryFuture.isDone()) return;

        int exponent = Math.min(session.retryCount, 5);
        long delay = Math.min(RETRY_INITIAL_MS * (1L << exponent), RETRY_MAX_MS);
        if (session.retryCount > 8) delay = 60_000L;
        session.retryCount++;

        Log.w(TAG, "Reintentando AudioRecord en " + delay + "ms (intento " + session.retryCount + ")");
        reportarError("AUDIO_RECOVERY_SCHEDULED");

        session.retryFuture = recoveryExec.schedule(() -> {
            synchronized (AudioStreamManager.this) {
                session.retryFuture = null;
                if (!session.running || currentSession != session) return;
                if (session.recorder != null
                        && session.recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    return;
                }
                iniciarAudioRecord(session, false);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private synchronized void detenerPorRevocacion(CaptureSession session) {
        if (session == null || currentSession != session) return;
        detenerSesion(session);
        currentSession = null;
        PruxPrefs.setAudioMode(0);
    }

    private void detenerSesion(CaptureSession session) {
        if (session == null) return;
        session.running = false;

        if (session.retryFuture != null) {
            session.retryFuture.cancel(false);
            session.retryFuture = null;
        }
        if (session.watchdogFuture != null) {
            session.watchdogFuture.cancel(false);
            session.watchdogFuture = null;
        }

        Thread thread = session.thread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }

        AudioRecord record = session.recorder;
        session.recorder = null;

        if (record != null) {
            try {
                if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            } catch (Throwable ignored) {}
            try { record.release(); } catch (Throwable ignored) {}
        }

        try { if (session.aec != null) session.aec.release(); } catch (Throwable ignored) {}
        try { if (session.ns != null) session.ns.release(); } catch (Throwable ignored) {}
        try { if (session.agc != null) session.agc.release(); } catch (Throwable ignored) {}
        session.aec = null;
        session.ns = null;
        session.agc = null;

        session.input.closeSilently();
    }

    private synchronized void detenerCapturaInterno(boolean actualizarPreferencia) {
        CaptureSession old = currentSession;
        currentSession = null;
        if (old != null) detenerSesion(old);
        if (actualizarPreferencia) PruxPrefs.setAudioMode(0);
    }

    public synchronized void detenerCaptura() {
        detenerCapturaInterno(true);
    }

    public synchronized boolean isActivo() {
        CaptureSession session = currentSession;
        if (session == null || !session.running || session.recorder == null) return false;
        try {
            return session.recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING;
        } catch (Exception e) {
            return false;
        }
    }

    private void reportarError(String event) {
        try {
            PruxCore core = PruxCore.get();
            if (core != null) core.reportComponent("audio", "ERROR", event, null);
        } catch (Throwable ignored) {}
    }

    public static final class AudioQueueInputStream extends InputStream {
        private final ArrayBlockingQueue<byte[]> q;
        private byte[] actual;
        private int pos;
        private volatile boolean cerrado;

        AudioQueueInputStream(int cap) {
            this.q = new ArrayBlockingQueue<>(cap);
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xff);
        }

        @Override
        public int read(byte[] dst, int off, int len) throws IOException {
            if (cerrado) return -1;
            try {
                while (actual == null || pos >= actual.length) {
                    actual = q.poll(1, TimeUnit.SECONDS);
                    pos = 0;
                    if (actual == null) {
                        if (cerrado) return -1;
                        continue;
                    }
                }
                int n = Math.min(len, actual.length - pos);
                System.arraycopy(actual, pos, dst, off, n);
                pos += n;
                return n;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }

        @Override
        public void close() {
            cerrado = true;
        }

        void closeSilently() {
            cerrado = true;
            q.clear();
        }
    }
}
