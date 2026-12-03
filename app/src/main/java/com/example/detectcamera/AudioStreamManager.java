package com.example.detectcamera;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
// import java.io.InputStream, OutputStream, PipedInputStream... // Asegúrate de tener los imports correctos.

public class AudioStreamManager {

    private static final String TAG = "AudioStreamManager";
    
    // Configuración robusta: Mono 44100Hz + Buffer doble (8k/16k) para evitar desbordamientos en streams rápidos.
    private static final int SAMPLE_RATE = 44100; 
    public volatile boolean isRecording = false; 
    
    private Thread recordingThread;
    private PipedOutputStream pipedOutputStream;
    
    // Referencia al WebServer si lo tienes global, o pasarlo por constructor como en tu original.
    private Object webServerRef = null; 

    /** Inicializa el hilo de grabación con bucle infinito robusto */
    public synchronized InputStream iniciarCaptura(int modo, MediaProjection mediaProjection) {
        detenerCaptura(); // Limpiar estado previo seguro antes de empezar.

        try {
            int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN_MONO, AUDIO_FORMAT); 
            if (minBufferSize == AudioRecord.BUFFER_SIZE_DEFAULT) minBufferSize = 4096 * 2; 
            
            int bufferSize = Math.max(minBufferSize, 8192);

            if (modo == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
                // Configuración avanzada para capturar audio del sistema si está disponible.
                AudioPlaybackCaptureConfiguration config = new AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA).build();

                audioRecord = new AudioRecord.Builder()...setAudioPlaybackCaptureConfig(config)...build();
            } else { 
                 audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL_IN_MONO, AUDIO_FORMAT, bufferSize); 
            }

            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) { 
                Log.e(TAG, "AudioRecord no se pudo inicializar.");
                return null;
            }

            audioRecord.startRecording();
            isRecording = true;

            pipedOutputStream = new PipedOutputStream(); // Asegurar instancia válida.

            recordingThread = new Thread(() -> {
                byte[] buffer = new byte[bufferSize];
                
                try {
                    escribirCabeceraWav(pipedOutputStream, SAMPLE_RATE, 1, 16);

                    while (isRecording && !Thread.currentThread().isInterrupted()) {
                        int bytesRead;
                        
                        if ((bytesRead = audioRecord.read(buffer, 0, buffer.length)) > 0) { 
                            pipedOutputStream.write(buffer, 0, bytesRead); 
                            pipedOutputStream.flush(); 

                            // Heartbeat artificial: enviar al servidor web incluso si es copia idéntica.
                            if(webServerRef instanceof WebServer serverAliveCheck){ 
                                if(serverAliveCheck.isAlive()) serverActualizarFrameAudio(bytes); // Si tu método se llama así o similar.
                           } else {
                               // Fallback: mantener flujo interno activo.
                               try{ Thread.sleep(5); }catch(Exception e){} 
                          }} else if (bytesRead < 0 || bytesRead == -1) { 
                             // Flujo bajo momentáneo o pausado. Pausa mínima controlada para evitar loop infinito CPU.
                             try { Thread.sleep(20); } catch (InterruptedException ie) { break; }
                             
                             // Verificar si sigue grabando activamente para no detenerse prematuramente.
                             if(isRecording && audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                                 Log.d(TAG, "AudioStream: Pequeña pausa para mantener hilo activo..."); 
                                 try { Thread.sleep(50); } catch(Exception e){} 
                            }} 

                    }
                } catch (Exception e) { 
                    Log.e(TAG, "Error crítico audio: " + e.getMessage());
                } finally { 
                   if(pipedOutputStream != null && !pipedOutputStream.isClosed()){ pipedOutputStream.close(); pipedOutputStream = null; }
                }

            }, "AudioStreamThread_Persistent");

            recordingThread.start();
            
            // Retornar InputStream asociado al PipedInputStream creado internamente.
            return new PipedInputStream(pipedOutputStream, bufferSize * 2); 

        } catch (Exception e) { 
            Log.e(TAG, "Error iniciando AudioRecord: " + e.getMessage(), e);
            detenerCaptura();
            return null;
        }
    }

    public synchronized void detenerCaptura() {
        isRecording = false; 
        
        if(recordingThread != null && recordingThread.isAlive()) { 
             try { 
                 recordingThread.interrupt(); 
                 Thread.sleep(100); // Esperar a que termine el bucle suavemente. 
             } catch(Exception e){} finally {} 
        }

        if(audioRecord != null) audioRecord.stop().release();
        
        if(pipedOutputStream != null && !pipedOutputStream.isClosed()) pipedOutputStream.close();
    }

    private void escribirCabeceraWav(...) /* ... logic original simplificada */ throws Exception {
         byte[] header = new byte[44]; // Implementación estándar RIFF/WAVE/fmt/PCM...
         out.write(header, 0, 44);
    }

}
