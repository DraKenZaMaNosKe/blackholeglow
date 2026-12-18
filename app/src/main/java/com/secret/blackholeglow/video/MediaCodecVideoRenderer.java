package com.secret.blackholeglow.video;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Log;
import android.view.Surface;
import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * MediaCodecVideoRenderer - Reproducción de video usando MediaCodec directamente
 *
 * Ventajas sobre ExoPlayer/MediaPlayer:
 * - Control TOTAL del lifecycle
 * - Podemos reiniciar el decoder cuando queramos
 * - No dependemos de abstracciones que pueden fallar
 *
 * Basado en: https://bigflake.com/mediacodec/
 * y https://github.com/PhilLab/Android-MediaCodec-Examples
 */
public class MediaCodecVideoRenderer {
    private static final String TAG = "MediaCodecVideo";

    private final Context context;
    private final String videoFileName;
    private String localFilePath = null;  // Path a archivo local (cache)

    // MediaCodec components
    private MediaExtractor extractor;
    private MediaCodec decoder;
    private int videoTrackIndex = -1;

    // Surface para recibir frames decodificados
    private SurfaceTexture surfaceTexture;
    private Surface surface;
    private int videoTextureId = -1;

    // Estado (volatile para thread-safety)
    private volatile boolean isInitialized = false;
    private volatile boolean isRunning = false;
    private Thread decoderThread;

    // OpenGL
    private int shaderProgram;
    private int aPositionLoc, aTexCoordLoc, uMVPLoc, uSTLoc;
    private FloatBuffer vertexBuffer, texCoordBuffer;
    private final float[] mvpMatrix = new float[16];
    private final float[] stMatrix = new float[16];

    private static final float[] VERTICES = {-1,-1, 1,-1, -1,1, 1,1};
    private static final float[] TEX_COORDS = {0,0, 1,0, 0,1, 1,1};

    private static final String VERTEX_SHADER =
        "attribute vec4 aPosition;\n" +
        "attribute vec2 aTexCoord;\n" +
        "uniform mat4 uMVP;\n" +
        "uniform mat4 uST;\n" +
        "varying vec2 vTexCoord;\n" +
        "void main() {\n" +
        "    gl_Position = uMVP * aPosition;\n" +
        "    vTexCoord = (uST * vec4(aTexCoord, 0.0, 1.0)).xy;\n" +
        "}\n";

    private static final String FRAGMENT_SHADER =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "uniform samplerExternalOES uTexture;\n" +
        "varying vec2 vTexCoord;\n" +
        "void main() {\n" +
        "    gl_FragColor = texture2D(uTexture, vTexCoord);\n" +
        "}\n";

    public MediaCodecVideoRenderer(Context context, String videoFileName) {
        this.context = context;
        this.videoFileName = videoFileName;
        Matrix.setIdentityM(mvpMatrix, 0);
        Matrix.setIdentityM(stMatrix, 0);
    }

    /**
     * Constructor con path a archivo local (para videos descargados de Supabase)
     */
    public MediaCodecVideoRenderer(Context context, String videoFileName, String localFilePath) {
        this.context = context;
        this.videoFileName = videoFileName;
        this.localFilePath = localFilePath;
        Matrix.setIdentityM(mvpMatrix, 0);
        Matrix.setIdentityM(stMatrix, 0);
    }

    /**
     * Establece el path del archivo local (para usar despues de descargar)
     */
    public void setLocalFilePath(String path) {
        this.localFilePath = path;
    }

    public void initialize() {
        if (isInitialized) return;

        Log.d(TAG, "🎬 Inicializando MediaCodec para: " + videoFileName);

        // Buffers OpenGL
        ByteBuffer bb = ByteBuffer.allocateDirect(VERTICES.length * 4);
        bb.order(ByteOrder.nativeOrder());
        vertexBuffer = bb.asFloatBuffer();
        vertexBuffer.put(VERTICES).position(0);

        bb = ByteBuffer.allocateDirect(TEX_COORDS.length * 4);
        bb.order(ByteOrder.nativeOrder());
        texCoordBuffer = bb.asFloatBuffer();
        texCoordBuffer.put(TEX_COORDS).position(0);

        // Shader
        shaderProgram = createProgram();
        if (shaderProgram == 0) {
            Log.e(TAG, "Error creando shader program");
            return;
        }

        aPositionLoc = GLES20.glGetAttribLocation(shaderProgram, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(shaderProgram, "aTexCoord");
        uMVPLoc = GLES20.glGetUniformLocation(shaderProgram, "uMVP");
        uSTLoc = GLES20.glGetUniformLocation(shaderProgram, "uST");

        // Textura OES para video
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        videoTextureId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);

        // SurfaceTexture + Surface con listener de frame
        surfaceTexture = new SurfaceTexture(videoTextureId);
        surfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                frameAvailable = true;
                // 🔧 FIX FREEZE: Marcar que ya tenemos al menos un frame
                if (!hasReceivedFirstFrame) {
                    hasReceivedFirstFrame = true;
                    Log.d(TAG, "🎬 ¡Primer frame recibido! Video listo para mostrar");
                }
            }
        });
        surface = new Surface(surfaceTexture);

        // Iniciar decoder
        startDecoder();

        isInitialized = true;
        Log.d(TAG, "✅ MediaCodec inicializado");
    }

    private void startDecoder() {
        // 🔧 FIX THREAD LEAK: Ensure previous thread is fully stopped before starting new one.
        // Without this, pause() → resume() could leave an orphan thread that sees isRunning=true
        // and races on the MediaCodec decoder with the new thread.
        if (decoderThread != null && decoderThread.isAlive()) {
            Log.w(TAG, "⚠️ Previous decoder thread still alive, waiting...");
            isRunning = false;
            decoderThread.interrupt();
            try { decoderThread.join(5000); } catch (InterruptedException ignored) {}
            if (decoderThread.isAlive()) {
                Log.e(TAG, "❌ Decoder thread orphaned after 5s timeout");
            }
        }
        isRunning = true;
        decoderThread = new Thread(this::decoderLoop, "MediaCodecDecoder");
        decoderThread.start();
    }

    /**
     * Thread principal de decodificación
     * Ahora decodeLoop() maneja el looping interno con seekTo(0)
     * Este método solo inicializa una vez y maneja errores
     */
    private void decoderLoop() {
        Log.d(TAG, "🔄 Iniciando loop de decodificación");

        // 🚀 Prioridad alta para playback suave (menos stuttering)
        Process.setThreadPriority(Process.THREAD_PRIORITY_VIDEO);

        while (isRunning) {
            try {
                // Inicializar extractor y decoder (solo una vez por sesión)
                if (!initializeMediaCodec()) {
                    Log.e(TAG, "Error inicializando MediaCodec, reintentando en 1s...");
                    Thread.sleep(1000);
                    continue;
                }

                // Loop de decodificación con seamless looping interno
                // Solo sale cuando isRunning = false (pause/stop)
                decodeLoop();

                // Si llegamos aquí, fue pause/stop, no loop
                break;

            } catch (InterruptedException e) {
                Log.d(TAG, "Decoder thread interrumpido");
                break;
            } catch (Exception e) {
                Log.e(TAG, "Error en decoder loop: " + e.getMessage());
                releaseDecoder();
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }

        releaseDecoder();
        Log.d(TAG, "🛑 Decoder loop terminado");
    }

    private boolean initializeMediaCodec() {
        try {
            extractor = new MediaExtractor();

            // Intentar archivo local primero (cache de Supabase)
            if (localFilePath != null && new File(localFilePath).exists()) {
                Log.d(TAG, "Abriendo video desde cache: " + localFilePath);
                extractor.setDataSource(localFilePath);
            } else {
                // Fallback a assets
                Log.d(TAG, "Abriendo video desde assets: " + videoFileName);
                AssetFileDescriptor afd = context.getAssets().openFd(videoFileName);
                extractor.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                afd.close();
            }

            // Buscar track de video
            videoTrackIndex = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrackIndex = i;
                    break;
                }
            }

            if (videoTrackIndex < 0) {
                Log.e(TAG, "No se encontró track de video");
                return false;
            }

            extractor.selectTrack(videoTrackIndex);
            MediaFormat format = extractor.getTrackFormat(videoTrackIndex);
            String mime = format.getString(MediaFormat.KEY_MIME);

            Log.d(TAG, "📹 Video: " + mime + " " +
                format.getInteger(MediaFormat.KEY_WIDTH) + "x" +
                format.getInteger(MediaFormat.KEY_HEIGHT));

            // 🔧 FIX: Crear decoder con fallback si el primario falla
            try {
                decoder = MediaCodec.createDecoderByType(mime);
                decoder.configure(format, surface, null, 0);
                decoder.start();
                Log.d(TAG, "✅ MediaCodec configurado (by type: " + mime + ")");
            } catch (Exception codecEx) {
                Log.w(TAG, "⚠️ Codec por tipo falló: " + codecEx.getMessage() + ", buscando alternativo...");
                decoder = null;
                // Fallback: buscar codec específico por nombre
                int codecCount = MediaCodecList.getCodecCount();
                for (int ci = 0; ci < codecCount; ci++) {
                    MediaCodecInfo info = MediaCodecList.getCodecInfoAt(ci);
                    if (info.isEncoder()) continue;
                    for (String type : info.getSupportedTypes()) {
                        if (type.equalsIgnoreCase(mime)) {
                            try {
                                decoder = MediaCodec.createByCodecName(info.getName());
                                decoder.configure(format, surface, null, 0);
                                decoder.start();
                                Log.d(TAG, "✅ MediaCodec fallback: " + info.getName());
                                break;
                            } catch (Exception e2) {
                                Log.w(TAG, "⚠️ Codec " + info.getName() + " falló: " + e2.getMessage());
                                if (decoder != null) {
                                    try { decoder.release(); } catch (Exception ignored) {}
                                    decoder = null;
                                }
                            }
                        }
                    }
                    if (decoder != null) break;
                }
                if (decoder == null) {
                    Log.e(TAG, "❌ No se encontró ningún codec compatible para " + mime);
                    return false;
                }
            }
            return true;

        } catch (IOException e) {
            Log.e(TAG, "Error abriendo video: " + e.getMessage());
            return false;
        }
    }

    /**
     * Loop de decodificación con SEAMLESS LOOPING
     * Usa seekTo(0) + flush() en vez de recrear decoder (ahorra ~100ms por loop)
     */
    private void decodeLoop() {
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        long startTime = System.nanoTime();

        // Loop continuo hasta que isRunning = false o decoder liberado externamente
        while (isRunning && decoder != null && extractor != null) {
            try {
            // Enviar datos al decoder
            if (!inputDone) {
                int inputIndex = decoder.dequeueInputBuffer(5000);
                if (inputIndex >= 0) {
                    ByteBuffer inputBuffer = decoder.getInputBuffer(inputIndex);
                    int sampleSize = extractor.readSampleData(inputBuffer, 0);

                    if (sampleSize < 0) {
                        // Fin del archivo - enviar EOS
                        decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        long presentationTimeUs = extractor.getSampleTime();
                        decoder.queueInputBuffer(inputIndex, 0, sampleSize, presentationTimeUs, 0);
                        extractor.advance();
                    }
                }
            }

            // Obtener frames decodificados (reduced timeout: 5ms instead of 10ms)
            int outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 5000);
            if (outputIndex < 0) {
                // No output ready - yield CPU instead of busy-waiting
                try { Thread.sleep(2); } catch (InterruptedException e) { break; }
            } else if (outputIndex >= 0) {
                // Sincronización de tiempo para playback suave
                long presentationTimeNs = bufferInfo.presentationTimeUs * 1000;
                long elapsed = System.nanoTime() - startTime;
                long sleepTime = (presentationTimeNs - elapsed) / 1000000;

                if (sleepTime > 0 && sleepTime < 100) {
                    try {
                        Thread.sleep(sleepTime);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }

                // Liberar buffer y renderizar al Surface
                decoder.releaseOutputBuffer(outputIndex, true);

                // ✅ SEAMLESS LOOP: Cuando llega al final, seek al inicio
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    Log.d(TAG, "🔄 Seamless loop: seekTo(0) + flush()");
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    decoder.flush();
                    inputDone = false;  // Reset para recibir nuevos datos
                    startTime = System.nanoTime();  // Reset timing
                }
            }
            } catch (IllegalStateException e) {
                // Decoder was released externally (by release() on main thread)
                Log.d(TAG, "🛑 Decoder released externally, exiting decode loop");
                break;
            }
        }
    }

    private void releaseDecoder() {
        if (decoder != null) {
            try {
                decoder.stop();
                decoder.release();
            } catch (Exception ignored) {}
            decoder = null;
        }

        if (extractor != null) {
            try {
                extractor.release();
            } catch (Exception ignored) {}
            extractor = null;
        }
    }

    // Flag para saber si hay frame disponible
    private volatile boolean frameAvailable = false;
    private final Object frameLock = new Object();

    // 🔧 FIX FREEZE: Flag para saber si ya recibimos al menos un frame
    // Esto evita dibujar texturas vacías que causan congelamiento visual
    private volatile boolean hasReceivedFirstFrame = false;

    public void draw() {
        if (!isInitialized || videoTextureId == -1 || surfaceTexture == null) return;

        // 🔧 FIX FREEZE: No dibujar si aún no tenemos el primer frame
        // Esto permite que el resto de la escena (reloj, batería) siga renderizando
        // mientras el video se inicializa, evitando el "congelamiento visual"
        if (!hasReceivedFirstFrame) {
            return; // Retornar rápido - la escena dibujará sus otros elementos
        }

        try {
            // Solo actualizar si hay frame nuevo disponible
            synchronized (frameLock) {
                if (frameAvailable) {
                    surfaceTexture.updateTexImage();
                    surfaceTexture.getTransformMatrix(stMatrix);
                    frameAvailable = false;
                }
            }

            GLES20.glUseProgram(shaderProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId);

            GLES20.glUniformMatrix4fv(uMVPLoc, 1, false, mvpMatrix, 0);
            GLES20.glUniformMatrix4fv(uSTLoc, 1, false, stMatrix, 0);

            GLES20.glEnableVertexAttribArray(aPositionLoc);
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);
            GLES20.glEnableVertexAttribArray(aTexCoordLoc);
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPositionLoc);
            GLES20.glDisableVertexAttribArray(aTexCoordLoc);
        } catch (Exception e) {
            Log.e(TAG, "❌ Error en draw(): " + e.getMessage());
            // No propagar la excepción para no crashear el render loop
        }
    }

    /**
     * ⏸️ PAUSA REAL - Detiene el thread de decodificación
     * Esto libera CPU/batería cuando el wallpaper no es visible
     */
    public void pause() {
        if (!isRunning) {
            Log.d(TAG, "⏸️ Ya estaba pausado");
            return;
        }

        Log.d(TAG, "⏸️ PAUSANDO decodificación de video...");
        isRunning = false;

        // Esperar a que el thread termine limpiamente
        if (decoderThread != null && decoderThread.isAlive()) {
            decoderThread.interrupt();
            try {
                decoderThread.join(1000); // Máximo 1s (was 500ms)
            } catch (InterruptedException ignored) {}
            if (decoderThread.isAlive()) {
                Log.w(TAG, "⚠️ Decoder thread still alive after pause join timeout");
            }
        }
        decoderThread = null;  // 🔧 FIX: Always null out to prevent orphan on next startDecoder()

        // Liberar decoder pero mantener textura/surface
        releaseDecoder();
        Log.d(TAG, "⏸️ Video PAUSADO - recursos liberados");
    }

    /**
     * ⏸️🧹 RELEASE FOR PAUSE - Libera Surface, SurfaceTexture, decoder y textura OES
     * Mantiene shader program y vertex/texCoord buffers (son baratos ~1KB).
     * Ahorra ~40-60 MB de RAM cuando el wallpaper no es visible.
     *
     * Usar reinitializeAfterPause() para recrear los recursos liberados.
     */
    public void releaseForPause() {
        Log.d(TAG, "⏸️🧹 releaseForPause: Liberando Surface+Texture+Decoder...");
        isRunning = false;

        // Detener thread de decodificación
        if (decoderThread != null) {
            decoderThread.interrupt();
            try { decoderThread.join(500); } catch (InterruptedException ignored) {}
            decoderThread = null;
        }

        // Liberar decoder y extractor
        releaseDecoder();

        // Liberar Surface y SurfaceTexture (los consumidores principales de memoria)
        if (surface != null) {
            surface.release();
            surface = null;
        }
        if (surfaceTexture != null) {
            surfaceTexture.setOnFrameAvailableListener(null);
            surfaceTexture.release();
            surfaceTexture = null;
        }

        // Liberar textura OES de video
        if (videoTextureId != -1) {
            GLES20.glDeleteTextures(1, new int[]{videoTextureId}, 0);
            videoTextureId = -1;
        }

        // NO liberar shaderProgram ni vertexBuffer/texCoordBuffer (son baratos ~1KB)
        // NO marcar isInitialized = false (el shader sigue válido)

        hasReceivedFirstFrame = false;
        frameAvailable = false;
        Log.d(TAG, "⏸️🧹 releaseForPause: Surface+Texture+Decoder liberados (~40-60 MB ahorrados)");
    }

    /**
     * ▶️🔄 REINITIALIZE AFTER PAUSE - Recrea Surface, SurfaceTexture, textura OES y decoder
     * Reutiliza shader program y buffers existentes para arranque rápido.
     *
     * @return true si la reinicialización fue exitosa
     */
    public boolean reinitializeAfterPause() {
        Log.d(TAG, "▶️🔄 reinitializeAfterPause: Recreando recursos de video...");

        // Si no hay shader, hacer initialize() completo
        if (shaderProgram == 0) {
            Log.d(TAG, "▶️🔄 Sin shader, haciendo initialize() completo");
            initialize();
            return isInitialized;
        }

        try {
            // Recrear textura OES para video
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            videoTextureId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);

            // Recrear SurfaceTexture + Surface con listener de frame
            surfaceTexture = new SurfaceTexture(videoTextureId);
            surfaceTexture.setOnFrameAvailableListener(st -> {
                synchronized (frameLock) {
                    frameAvailable = true;
                    if (!hasReceivedFirstFrame) {
                        hasReceivedFirstFrame = true;
                        Log.d(TAG, "🎬 ¡Primer frame recibido! Video listo para mostrar (post-reinit)");
                    }
                }
            });
            surface = new Surface(surfaceTexture);

            // Reiniciar decoder
            isInitialized = true;
            startDecoder();

            Log.d(TAG, "▶️🔄 reinitializeAfterPause: Recursos recreados exitosamente");
            return true;

        } catch (Exception e) {
            Log.e(TAG, "❌ Error en reinitializeAfterPause: " + e.getMessage(), e);
            // Limpiar recursos parcialmente creados
            if (surface != null) { surface.release(); surface = null; }
            if (surfaceTexture != null) {
                surfaceTexture.setOnFrameAvailableListener(null);
                surfaceTexture.release();
                surfaceTexture = null;
            }
            if (videoTextureId != -1) {
                GLES20.glDeleteTextures(1, new int[]{videoTextureId}, 0);
                videoTextureId = -1;
            }
            isInitialized = false;
            return false;
        }
    }

    /**
     * ▶️ RESUME REAL - Reinicia el thread de decodificación
     */
    public void resume() {
        if (isRunning) {
            Log.d(TAG, "▶️ Ya estaba corriendo");
            return;
        }

        if (!isInitialized) {
            Log.w(TAG, "▶️ No inicializado, no se puede reanudar");
            return;
        }

        Log.d(TAG, "▶️ REANUDANDO decodificación de video...");
        startDecoder();
        Log.d(TAG, "▶️ Video REANUDADO");
    }

    public void release() {
        Log.d(TAG, "🗑️ Liberando recursos MediaCodec");
        isInitialized = false;
        isRunning = false;

        // 🔧 FIX: Release decoder FIRST while thread can still see it,
        // then stop/release will unblock any dequeueInputBuffer/dequeueOutputBuffer calls
        // that are keeping the thread alive
        releaseDecoder();

        // Now stop thread (should exit quickly since decoder is gone)
        if (decoderThread != null) {
            decoderThread.interrupt();
            try {
                decoderThread.join(3000);
            } catch (InterruptedException ignored) {}
            if (decoderThread.isAlive()) {
                Log.e(TAG, "❌ Decoder thread STILL alive after 3s - force abandoning");
            }
            decoderThread = null;
        }

        if (surface != null) {
            surface.release();
            surface = null;
        }

        if (surfaceTexture != null) {
            // ⚡ CRÍTICO: Remover listener ANTES de release para evitar memory leak
            surfaceTexture.setOnFrameAvailableListener(null);
            surfaceTexture.release();
            surfaceTexture = null;
        }

        if (videoTextureId != -1) {
            GLES20.glDeleteTextures(1, new int[]{videoTextureId}, 0);
            videoTextureId = -1;
        }

        if (shaderProgram != 0) {
            GLES20.glDeleteProgram(shaderProgram);
            shaderProgram = 0;
        }
    }

    public void setScreenSize(int w, int h) {
        // No necesitamos hacer nada especial
    }

    private int createProgram() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        if (vs == 0 || fs == 0) return 0;

        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);

        int[] status = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            GLES20.glDeleteProgram(prog);
            return 0;
        }

        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return prog;
    }

    private int compileShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);

        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    public boolean isInitialized() { return isInitialized; }
    public boolean isPlaying() { return isRunning && decoder != null; }

    /** 🔧 FIX FREEZE: Indica si ya tenemos al menos un frame listo para mostrar */
    public boolean hasFirstFrame() { return hasReceivedFirstFrame; }

    /** 🔧 FIX FREEZE: Indica si el video está listo para renderizar */
    public boolean isReadyToRender() { return isInitialized && hasReceivedFirstFrame; }
}
