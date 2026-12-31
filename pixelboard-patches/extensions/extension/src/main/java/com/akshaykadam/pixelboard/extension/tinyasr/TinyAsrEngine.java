/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages live 16 kHz audio capture and on-device TinyASR streaming + second-pass
 * recognition on a big-core-pinned worker thread, with lazy model caching and
 * automatic idle memory release.
 */
public final class TinyAsrEngine {
    // ===== CONFIGURATION =====
    private static final String TAG = "PixelBoardTinyASR";
    private static final int SAMPLE_RATE_HZ = 16_000;
    private static final int DEFAULT_CHUNK_MS = 160;
    private static final int AUDIO_QUEUE_CAPACITY = 96;
    private static final long MODEL_IDLE_RELEASE_MS = 90_000L;
    private static final float SPEECH_RMS_THRESHOLD = 0.018f;
    private static final float PCM16_INV_SCALE = 1.0f / 32768.0f;

    // ===== TYPES =====
    public interface Listener {
        void onStateChanged(State state, String detail);
        void onAudioLevel(float normalizedLevel);
        void onEvents(TinyAsrEventParser.ParsedBatch batch, boolean isFinal);
        void onError(String message);
    }

    public enum State {
        IDLE,
        LOADING_MODEL,
        LISTENING,
        FINALIZING
    }

    private static final class AudioChunk {
        final float[] samples;
        final int length;
        final float rms;
        final boolean endOfStream;

        AudioChunk(float[] samples, int length, float rms, boolean endOfStream) {
            this.samples = samples;
            this.length = length;
            this.rms = rms;
            this.endOfStream = endOfStream;
        }
    }

    // ===== SINGLETON STATE =====
    private static final TinyAsrEngine INSTANCE = new TinyAsrEngine();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PixelBoard-TinyASR-Worker");
        t.setPriority(Thread.NORM_PRIORITY + 1);
        return t;
    });
    private final AtomicInteger sessionGeneration = new AtomicInteger(0);
    private final AtomicBoolean workerPinned = new AtomicBoolean(false);

    // Model cache (accessed exclusively on worker thread).
    private long cachedModelHandle;
    private String cachedModelPath;
    private boolean cachedParaEnabled;
    private int cachedChunkMs = DEFAULT_CHUNK_MS;

    // Active capture controls (accessed across main & audio threads).
    private volatile AtomicBoolean activeRecordingFlag;
    private volatile AtomicBoolean activeCancelFlag;
    private volatile BlockingQueue<AudioChunk> activeQueue;
    private volatile Thread activeAudioThread;
    private volatile State currentState = State.IDLE;
    private volatile String activeLanguageCode;

    private final Runnable idleReleaseTask = () -> worker.execute(this::releaseCachedModelInternal);

    private TinyAsrEngine() {
    }

    public static TinyAsrEngine getInstance() {
        return INSTANCE;
    }

    public boolean isActive() {
        State s = currentState;
        return s == State.LOADING_MODEL || s == State.LISTENING || s == State.FINALIZING;
    }

    public State getState() {
        return currentState;
    }

    public String getActiveLanguageCode() {
        return activeLanguageCode;
    }

    // ===== SESSION LIFECYCLE =====
    public void startSession(
            Context context,
            TinyAsrModelStorage.ResolvedModel resolvedModel,
            String contextTitle,
            String contextDescription,
            Listener listener) {
        if (context == null || resolvedModel == null || listener == null) {
            return;
        }
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;

        // Cancel any previous session cleanly before starting a new one.
        cancelSession();

        mainHandler.removeCallbacks(idleReleaseTask);
        final int gen = sessionGeneration.incrementAndGet();
        final AtomicBoolean recording = new AtomicBoolean(true);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final BlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(AUDIO_QUEUE_CAPACITY);

        activeRecordingFlag = recording;
        activeCancelFlag = cancelled;
        activeQueue = queue;
        activeLanguageCode = resolvedModel.exactLanguageCode;

        final int beam = TinyAsrSettings.getBeamWidth(appContext);
        final boolean lowCpu = TinyAsrSettings.isLowCpuModeEnabled(appContext);
        final boolean paraEnabled = TinyAsrSettings.isParagraphingEnabled(appContext);
        final int silenceTimeoutSec = TinyAsrSettings.getSilenceTimeoutSec(appContext);

        notifyState(listener, gen, State.LOADING_MODEL, resolvedModel.model.displayName);

        worker.execute(() -> runSessionOnWorker(
                appContext,
                gen,
                resolvedModel,
                beam,
                lowCpu,
                paraEnabled,
                silenceTimeoutSec,
                contextTitle,
                contextDescription,
                recording,
                cancelled,
                queue,
                listener));
    }

    /** Stops recording cleanly and runs TinyASR's full-context second-pass finish. */
    public void stopAndFinish() {
        AtomicBoolean recording = activeRecordingFlag;
        if (recording != null && recording.compareAndSet(true, false)) {
            BlockingQueue<AudioChunk> queue = activeQueue;
            if (queue != null) {
                queue.offer(new AudioChunk(null, 0, 0f, true));
            }
        }
    }

    /** Cancels recording immediately without running final second-pass commit. */
    public void cancelSession() {
        sessionGeneration.incrementAndGet();
        AtomicBoolean cancelled = activeCancelFlag;
        if (cancelled != null) {
            cancelled.set(true);
        }
        AtomicBoolean recording = activeRecordingFlag;
        if (recording != null) {
            recording.set(false);
        }
        BlockingQueue<AudioChunk> queue = activeQueue;
        if (queue != null) {
            queue.clear();
            queue.offer(new AudioChunk(null, 0, 0f, true));
        }
        Thread audioThread = activeAudioThread;
        if (audioThread != null) {
            audioThread.interrupt();
        }
        currentState = State.IDLE;
        scheduleIdleModelRelease();
    }

    /** Immediately unloads any cached native model (e.g. after deleting a model). */
    public void invalidateCachedModel() {
        mainHandler.removeCallbacks(idleReleaseTask);
        worker.execute(this::releaseCachedModelInternal);
    }

    /** Runs a quick native + model load verification off the UI thread. */
    public void verifyHealthAsync(Context context, HealthCallback callback) {
        if (context == null || callback == null) {
            return;
        }
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        worker.execute(() -> {
            TinyAsrModelStorage.ensureBundledAssetsExtracted(appContext);
            boolean libOk = TinyAsrNative.isAvailable();
            int version = libOk ? TinyAsrNative.version() : 0;
            File vad = TinyAsrModelStorage.vadFile(appContext);
            TinyAsrModelStorage.ResolvedModel fa =
                    TinyAsrModelStorage.resolveInstalledModelForLanguage(
                            appContext, TinyAsrModelCatalog.DEFAULT_BUNDLED_LANG_CODE);
            if (fa == null) {
                java.util.List<TinyAsrModelStorage.InstalledModel> all =
                        TinyAsrModelStorage.listInstalledModels(appContext);
                if (!all.isEmpty() && !all.get(0).languages.isEmpty()) {
                    fa = new TinyAsrModelStorage.ResolvedModel(
                            all.get(0), all.get(0).languages.get(0));
                }
            }
            if (!libOk) {
                String err = TinyAsrNative.getLoadError();
                mainHandler.post(() -> callback.onResult(false,
                        "Native libtinyasr_jni.so unavailable: " + (err != null ? err : "unknown")));
                return;
            }
            if (!vad.isFile()) {
                mainHandler.post(() -> callback.onResult(false, "Silero VAD asset missing"));
                return;
            }
            if (fa == null) {
                mainHandler.post(() -> callback.onResult(false,
                        "TinyASR API v" + version + " loaded, but no language model is installed"));
                return;
            }
            String[] errOut = new String[1];
            long handle = ensureModelLoadedOnWorker(
                    appContext, fa.model.file, TinyAsrSettings.isParagraphingEnabled(appContext), errOut);
            if (handle == 0L) {
                String msg = errOut[0] != null ? errOut[0] : "Model load failed";
                mainHandler.post(() -> callback.onResult(false, msg));
                return;
            }
            scheduleIdleModelRelease();
            String summary = "TinyASR v" + version + " OK (" + fa.model.fileName
                    + ", chunk=" + cachedChunkMs + "ms)";
            mainHandler.post(() -> callback.onResult(true, summary));
        });
    }

    public interface HealthCallback {
        void onResult(boolean ok, String details);
    }

    // ===== WORKER EXECUTION =====
    private void runSessionOnWorker(
            Context appContext,
            int gen,
            TinyAsrModelStorage.ResolvedModel resolvedModel,
            int beam,
            boolean lowCpu,
            boolean paraEnabled,
            int silenceTimeoutSec,
            String contextTitle,
            String contextDescription,
            AtomicBoolean recording,
            AtomicBoolean cancelled,
            BlockingQueue<AudioChunk> queue,
            Listener listener) {
        long sessionHandle = 0L;
        Thread audioThread = null;
        try {
            if (workerPinned.compareAndSet(false, true)) {
                TinyAsrNative.pinBigCores();
            }

            TinyAsrModelStorage.ensureBundledAssetsExtracted(appContext);

            if (cancelled.get() || gen != sessionGeneration.get()) {
                return;
            }

            String[] errOut = new String[1];
            long modelHandle = ensureModelLoadedOnWorker(
                    appContext, resolvedModel.model.file, paraEnabled, errOut);
            if (modelHandle == 0L) {
                notifyError(listener, gen, errOut[0] != null ? errOut[0] : "Failed to load TinyASR model");
                return;
            }

            if (cancelled.get() || gen != sessionGeneration.get()) {
                return;
            }

            errOut[0] = null;
            sessionHandle = TinyAsrNative.bridge().sessionNew(
                    modelHandle,
                    resolvedModel.exactLanguageCode,
                    beam,
                    lowCpu,
                    errOut);
            if (sessionHandle == 0L) {
                notifyError(listener, gen, errOut[0] != null ? errOut[0] : "Failed to create TinyASR session");
                return;
            }

            if ((contextTitle != null && !contextTitle.isEmpty())
                    || (contextDescription != null && !contextDescription.isEmpty())) {
                TinyAsrNative.bridge().sessionSetContext(
                        sessionHandle, contextTitle, contextDescription, null, 0f);
            }

            final int chunkSamples = Math.max(
                    SAMPLE_RATE_HZ / 10,
                    (SAMPLE_RATE_HZ * (cachedChunkMs > 0 ? cachedChunkMs : DEFAULT_CHUNK_MS)) / 1000);

            AudioRecord recorder = createAudioRecord(chunkSamples);
            if (recorder == null) {
                notifyError(listener, gen, "Microphone initialization failed (check RECORD_AUDIO permission)");
                return;
            }

            final AudioRecord activeRecorder = recorder;
            audioThread = new Thread(() -> captureAudioLoop(activeRecorder, chunkSamples, recording, cancelled, queue),
                    "PixelBoard-TinyASR-Audio");
            activeAudioThread = audioThread;
            audioThread.start();

            notifyState(listener, gen, State.LISTENING, resolvedModel.exactLanguageCode);

            long lastSpeechMs = System.currentTimeMillis();
            boolean heardAnySpeech = false;
            final long silenceLimitMs = silenceTimeoutSec > 0 ? silenceTimeoutSec * 1000L : 0L;

            while (!cancelled.get() && gen == sessionGeneration.get()) {
                AudioChunk chunk;
                try {
                    chunk = queue.poll(250, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    break;
                }
                if (chunk == null) {
                    if (!recording.get()) {
                        break;
                    }
                    if (silenceLimitMs > 0 && (System.currentTimeMillis() - lastSpeechMs) >= silenceLimitMs) {
                        recording.set(false);
                        break;
                    }
                    continue;
                }
                if (chunk.endOfStream) {
                    break;
                }

                float level = Math.min(1.0f, chunk.rms * 7.5f);
                mainHandler.post(() -> {
                    if (gen == sessionGeneration.get()) {
                        listener.onAudioLevel(level);
                    }
                });

                long now = System.currentTimeMillis();
                if (chunk.rms >= SPEECH_RMS_THRESHOLD) {
                    lastSpeechMs = now;
                    heardAnySpeech = true;
                }

                String json = TinyAsrNative.bridge().sessionPush(sessionHandle, chunk.samples, chunk.length);
                TinyAsrEventParser.ParsedBatch batch = TinyAsrEventParser.parse(json);
                if (batch.hasSpeechActivity()) {
                    lastSpeechMs = System.currentTimeMillis();
                    heardAnySpeech = true;
                    dispatchEvents(listener, gen, batch, false);
                } else if (batch.hasPartial) {
                    dispatchEvents(listener, gen, batch, false);
                }

                if (silenceLimitMs > 0) {
                    long elapsedSilence = System.currentTimeMillis() - lastSpeechMs;
                    // Give slightly longer initial patience if user hasn't started speaking yet.
                    long effectiveLimit = heardAnySpeech ? silenceLimitMs : Math.max(silenceLimitMs, 10_000L);
                    if (elapsedSilence >= effectiveLimit) {
                        recording.set(false);
                        break;
                    }
                }
            }

            recording.set(false);
            if (audioThread != null) {
                try {
                    audioThread.join(1200L);
                } catch (InterruptedException ignored) {
                }
            }

            if (!cancelled.get() && gen == sessionGeneration.get()) {
                notifyState(listener, gen, State.FINALIZING, resolvedModel.exactLanguageCode);
                // Drain any tiny residual chunks queued right before stop.
                AudioChunk residual;
                while ((residual = queue.poll()) != null) {
                    if (!residual.endOfStream && residual.length > 0) {
                        String json = TinyAsrNative.bridge().sessionPush(
                                sessionHandle, residual.samples, residual.length);
                        TinyAsrEventParser.ParsedBatch batch = TinyAsrEventParser.parse(json);
                        if (batch.hasSpeechActivity()) {
                            dispatchEvents(listener, gen, batch, false);
                        }
                    }
                }
                String finalJson = TinyAsrNative.bridge().sessionFinish(sessionHandle);
                TinyAsrEventParser.ParsedBatch finalBatch = TinyAsrEventParser.parse(finalJson);
                dispatchEvents(listener, gen, finalBatch, true);
                notifyState(listener, gen, State.IDLE, "");
            }
        } catch (Throwable throwable) {
            Log.w(TAG, "TinyASR worker error", throwable);
            notifyError(listener, gen, throwable.getMessage() != null
                    ? throwable.getMessage() : "TinyASR recognition error");
        } finally {
            recording.set(false);
            if (sessionHandle != 0L) {
                TinyAsrNative.bridge().sessionFree(sessionHandle);
            }
            if (activeAudioThread == audioThread) {
                activeAudioThread = null;
            }
            if (gen == sessionGeneration.get()) {
                currentState = State.IDLE;
            }
            scheduleIdleModelRelease();
        }
    }

    private long ensureModelLoadedOnWorker(
            Context appContext, File modelFile, boolean paraEnabled, String[] errOut) {
        if (!TinyAsrNative.isAvailable()) {
            errOut[0] = TinyAsrNative.getLoadError() != null
                    ? TinyAsrNative.getLoadError()
                    : "Native TinyASR library is not loaded";
            return 0L;
        }
        if (modelFile == null || !modelFile.isFile()) {
            errOut[0] = "TinyASR model file not found";
            return 0L;
        }
        File vad = TinyAsrModelStorage.vadFile(appContext);
        if (!vad.isFile()) {
            errOut[0] = "Silero VAD file missing";
            return 0L;
        }

        String path = modelFile.getAbsolutePath();
        if (cachedModelHandle != 0L
                && path.equals(cachedModelPath)
                && cachedParaEnabled == paraEnabled) {
            return cachedModelHandle;
        }

        releaseCachedModelInternal();

        File para = TinyAsrModelStorage.paraFile(appContext);
        String paraPath = (paraEnabled && para.isFile()) ? para.getAbsolutePath() : null;
        long handle = TinyAsrNative.bridge().loadModel(
                path,
                vad.getAbsolutePath(),
                paraPath,
                0, // auto big-core thread count
                errOut);
        if (handle != 0L) {
            cachedModelHandle = handle;
            cachedModelPath = path;
            cachedParaEnabled = paraEnabled;
            int chunk = TinyAsrNative.bridge().getChunkMs(handle);
            cachedChunkMs = chunk > 0 ? chunk : DEFAULT_CHUNK_MS;
        }
        return handle;
    }

    private void releaseCachedModelInternal() {
        if (cachedModelHandle != 0L) {
            TinyAsrNative.bridge().freeModel(cachedModelHandle);
            cachedModelHandle = 0L;
            cachedModelPath = null;
        }
    }

    private void scheduleIdleModelRelease() {
        mainHandler.removeCallbacks(idleReleaseTask);
        mainHandler.postDelayed(idleReleaseTask, MODEL_IDLE_RELEASE_MS);
    }

    @SuppressLint("MissingPermission")
    private static AudioRecord createAudioRecord(int chunkSamples) {
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            minBuf = chunkSamples * 2;
        }
        int bufferBytes = Math.max(minBuf * 2, chunkSamples * 2 * 4);
        int[] sources = {
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        for (int source : sources) {
            try {
                AudioRecord record = new AudioRecord(
                        source,
                        SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferBytes);
                if (record.getState() == AudioRecord.STATE_INITIALIZED) {
                    return record;
                }
                record.release();
            } catch (Throwable throwable) {
                Log.w(TAG, "AudioRecord init failed for source " + source, throwable);
            }
        }
        return null;
    }

    private static void captureAudioLoop(
            AudioRecord recorder,
            int chunkSamples,
            AtomicBoolean recording,
            AtomicBoolean cancelled,
            BlockingQueue<AudioChunk> queue) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {
        }
        short[] pcm16 = new short[chunkSamples];
        try {
            recorder.startRecording();
            while (recording.get() && !cancelled.get()) {
                int read = recorder.read(pcm16, 0, chunkSamples);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION
                            || read == AudioRecord.ERROR_BAD_VALUE) {
                        break;
                    }
                    continue;
                }
                float[] floats = new float[read];
                double sumSq = 0.0;
                for (int i = 0; i < read; i++) {
                    float sample = pcm16[i] * PCM16_INV_SCALE;
                    floats[i] = sample;
                    sumSq += (double) sample * (double) sample;
                }
                float rms = (float) Math.sqrt(sumSq / read);
                AudioChunk chunk = new AudioChunk(floats, read, rms, false);
                if (!queue.offer(chunk)) {
                    // Drop oldest frame if inference falls behind rather than blocking capture.
                    queue.poll();
                    queue.offer(chunk);
                }
            }
        } catch (Throwable throwable) {
            Log.w(TAG, "Audio capture loop terminated unexpectedly", throwable);
        } finally {
            try {
                if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                recorder.release();
            } catch (Throwable ignored) {
            }
            queue.offer(new AudioChunk(null, 0, 0f, true));
        }
    }

    private void notifyState(Listener listener, int gen, State state, String detail) {
        if (gen == sessionGeneration.get()) {
            currentState = state;
        }
        mainHandler.post(() -> {
            if (gen == sessionGeneration.get() || state == State.IDLE) {
                listener.onStateChanged(state, detail);
            }
        });
    }

    private void dispatchEvents(
            Listener listener, int gen, TinyAsrEventParser.ParsedBatch batch, boolean isFinal) {
        mainHandler.post(() -> {
            if (gen == sessionGeneration.get()) {
                listener.onEvents(batch, isFinal);
            }
        });
    }

    private void notifyError(Listener listener, int gen, String message) {
        if (gen == sessionGeneration.get()) {
            currentState = State.IDLE;
        }
        mainHandler.post(() -> {
            if (gen == sessionGeneration.get()) {
                listener.onError(message);
            }
        });
    }
}
