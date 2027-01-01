/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.annotation.SuppressLint;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages zero-latency 16 kHz audio capture and on-device TinyASR streaming +
 * second-pass recognition on a big/performance-core-pinned worker thread.
 *
 * <p>Key optimizations:</p>
 * <ul>
 *   <li>Starts {@link AudioRecord} immediately in parallel with native model loading so
 *       zero milliseconds of speech are lost on cold starts.</li>
 *   <li>Optional {@code TinyLID} spoken language detection (~1.6s speech window) with
 *       lossless full-buffer replay into the resolved language model.</li>
 *   <li>Adaptive 3-minute RAM cache with instant eviction on Android {@code onTrimMemory}.</li>
 *   <li>Silero VAD + End-of-Utterance ({@code eou}) + adaptive noise-floor silence detection.</li>
 *   <li>Configurable {@link AudioManager} AudioFocus (Duck / Pause / Off) and hardware
 *       {@link NoiseSuppressor}.</li>
 * </ul>
 */
public final class TinyAsrEngine {
    // ===== CONFIGURATION =====
    private static final String TAG = "PixelBoardTinyASR";
    private static final int SAMPLE_RATE_HZ = 16_000;
    private static final int DEFAULT_CHUNK_MS = 160;
    private static final int AUDIO_QUEUE_CAPACITY = 160;
    private static final int BUFFER_POOL_CAPACITY = 24;
    private static final long MODEL_IDLE_RELEASE_MS_64BIT = 180_000L; // 3 minutes on arm64-v8a
    private static final long MODEL_IDLE_RELEASE_MS_32BIT = 90_000L;  // 90 seconds on armeabi-v7a
    private static final int LID_MIN_SPEECH_SAMPLES = SAMPLE_RATE_HZ * 16 / 10; // 1.6s speech
    private static final int LID_MAX_TOTAL_SAMPLES = SAMPLE_RATE_HZ * 4;        // 4.0s cap
    private static final float LID_MIN_CONFIDENCE = 0.15f;
    private static final float PCM16_INV_SCALE = 1.0f / 32768.0f;

    // ===== TYPES =====
    public interface Listener {
        void onStateChanged(State state, String detail);
        void onAudioLevel(float normalizedLevel);
        void onEvents(TinyAsrEventParser.ParsedBatch batch, boolean isFinal);
        void onError(String message);

        default void onLanguageResolved(String langCode) {
        }
    }

    public enum State {
        IDLE,
        LOADING_MODEL,
        DETECTING_LANGUAGE,
        LISTENING,
        FINALIZING
    }

    public static final class ContextBiasing {
        public final String title;       // Highest priority: custom vocabulary + editor label
        public final String description; // Pre-cursor editor text
        public final String caption;     // Editor hint text
        public final float score;

        public ContextBiasing(String title, String description, String caption, float score) {
            this.title = title;
            this.description = description;
            this.caption = caption;
            this.score = score;
        }

        public boolean hasContent() {
            return (title != null && !title.isEmpty())
                    || (description != null && !description.isEmpty())
                    || (caption != null && !caption.isEmpty());
        }
    }

    static final class AudioChunk {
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

    /**
     * Adaptive silence detector combining Silero VAD / neural EOU events with an
     * exponential-moving-average background noise floor. Package-private for unit tests.
     */
    static final class AdaptiveSilenceTracker {
        private static final float INITIAL_NOISE_FLOOR = 0.008f;
        private static final float MIN_NOISE_FLOOR = 0.004f;
        private static final float MAX_NOISE_FLOOR = 0.080f;
        private static final float MIN_SPEECH_THRESHOLD = 0.015f;
        private static final float NOISE_MULTIPLIER = 2.4f;
        private static final float NOISE_EMA_ALPHA = 0.08f;
        private static final long INITIAL_MIN_PATIENCE_MS = 10_000L;
        private static final long MID_THOUGHT_GRACE_MS = 2_000L;

        private final long silenceLimitMs;
        private long lastSpeechMs;
        private boolean heardAnySpeech;
        private boolean lastEouOpen;
        private float noiseFloor = INITIAL_NOISE_FLOOR;

        AdaptiveSilenceTracker(int silenceTimeoutSec, long startTimeMs) {
            this.silenceLimitMs = silenceTimeoutSec > 0 ? silenceTimeoutSec * 1000L : 0L;
            this.lastSpeechMs = startTimeMs;
        }

        boolean isEnabled() {
            return silenceLimitMs > 0L;
        }

        float currentSpeechThreshold() {
            return Math.max(MIN_SPEECH_THRESHOLD, noiseFloor * NOISE_MULTIPLIER);
        }

        void onChunkProcessed(float chunkRms, TinyAsrEventParser.ParsedBatch batch, long nowMs) {
            boolean batchSpeech = batch != null && batch.hasSpeechActivity();
            boolean rmsSpeech = chunkRms >= currentSpeechThreshold();

            if (batchSpeech) {
                lastSpeechMs = nowMs;
                heardAnySpeech = true;
                lastEouOpen = false;
            } else if (rmsSpeech) {
                // Only refresh silence timer via acoustic energy if noise floor isn't flat ambient hum.
                lastSpeechMs = nowMs;
                heardAnySpeech = true;
            } else if (chunkRms > 0f) {
                // Update adaptive background noise floor smoothly on non-speech frames.
                float updated = noiseFloor * (1.0f - NOISE_EMA_ALPHA) + chunkRms * NOISE_EMA_ALPHA;
                noiseFloor = Math.max(MIN_NOISE_FLOOR, Math.min(MAX_NOISE_FLOOR, updated));
            }

            if (batch != null && batch.hasEou) {
                // p > 0.5: neural end-of-turn head says speaker finished sentence.
                // p <= 0.5: speaker paused mid-thought -> grant gentle grace extension.
                lastEouOpen = batch.eouProbability <= 0.5f;
            }
        }

        boolean shouldAutoStop(long nowMs) {
            if (silenceLimitMs <= 0L) {
                return false;
            }
            long elapsed = nowMs - lastSpeechMs;
            if (!heardAnySpeech) {
                return elapsed >= Math.max(silenceLimitMs, INITIAL_MIN_PATIENCE_MS);
            }
            long effectiveLimit = lastEouOpen ? (silenceLimitMs + MID_THOUGHT_GRACE_MS) : silenceLimitMs;
            return elapsed >= effectiveLimit;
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
    private final BlockingQueue<float[]> bufferPool = new ArrayBlockingQueue<>(BUFFER_POOL_CAPACITY);

    // Native caches (accessed exclusively on worker thread).
    private long cachedModelHandle;
    private String cachedModelPath;
    private boolean cachedParaEnabled;
    private int cachedChunkMs = DEFAULT_CHUNK_MS;
    private long cachedLidHandle;
    private String cachedLidPath;

    // Active capture controls (accessed across main & audio threads).
    private volatile AtomicBoolean activeRecordingFlag;
    private volatile AtomicBoolean activeCancelFlag;
    private volatile BlockingQueue<AudioChunk> activeQueue;
    private volatile Thread activeAudioThread;
    private volatile State currentState = State.IDLE;
    private volatile String activeLanguageCode;

    private final Runnable idleReleaseTask = () -> worker.execute(this::releaseAllCachedNativeInternal);

    private TinyAsrEngine() {
    }

    public static TinyAsrEngine getInstance() {
        return INSTANCE;
    }

    public boolean isActive() {
        State s = currentState;
        return s == State.LOADING_MODEL
                || s == State.DETECTING_LANGUAGE
                || s == State.LISTENING
                || s == State.FINALIZING;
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
            ContextBiasing contextBiasing,
            Listener listener) {
        startSessionInternal(context, resolvedModel, Collections.emptyList(), contextBiasing, listener);
    }

    /**
     * Starts dictation using {@code TinyLID} spoken language auto-detection among
     * {@code candidates}, falling back to {@code fallbackModel} when LID cannot
     * confidently classify the spoken language.
     */
    public void startAutoLanguageSession(
            Context context,
            TinyAsrModelStorage.ResolvedModel fallbackModel,
            List<TinyAsrModelStorage.ResolvedModel> candidates,
            ContextBiasing contextBiasing,
            Listener listener) {
        startSessionInternal(context, fallbackModel, candidates, contextBiasing, listener);
    }

    private void startSessionInternal(
            Context context,
            TinyAsrModelStorage.ResolvedModel fallbackModel,
            List<TinyAsrModelStorage.ResolvedModel> lidCandidates,
            ContextBiasing contextBiasing,
            Listener listener) {
        if (context == null || listener == null) {
            return;
        }
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;

        cancelSession();

        mainHandler.removeCallbacks(idleReleaseTask);
        final int gen = sessionGeneration.incrementAndGet();
        final AtomicBoolean recording = new AtomicBoolean(true);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final BlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(AUDIO_QUEUE_CAPACITY);

        activeRecordingFlag = recording;
        activeCancelFlag = cancelled;
        activeQueue = queue;
        activeLanguageCode = fallbackModel != null ? fallbackModel.exactLanguageCode : "";

        final int beam = TinyAsrSettings.getBeamWidth(appContext);
        final boolean lowCpu = TinyAsrSettings.isLowCpuModeEnabled(appContext);
        final boolean paraEnabled = TinyAsrSettings.isParagraphingEnabled(appContext);
        final int silenceTimeoutSec = TinyAsrSettings.getSilenceTimeoutSec(appContext);
        final String audioFocusMode = TinyAsrSettings.getAudioFocusMode(appContext);
        final boolean noiseSuppression = TinyAsrSettings.isNoiseSuppressionEnabled(appContext);
        final List<TinyAsrModelStorage.ResolvedModel> candidatesCopy = lidCandidates != null
                ? Collections.unmodifiableList(new ArrayList<>(lidCandidates))
                : Collections.emptyList();

        boolean willUseLid = candidatesCopy.size() >= 2 && TinyAsrModelStorage.isTinyLidInstalled(appContext);
        notifyState(
                listener,
                gen,
                willUseLid ? State.DETECTING_LANGUAGE : State.LOADING_MODEL,
                fallbackModel != null ? fallbackModel.model.displayName : "");

        worker.execute(() -> runSessionOnWorker(
                appContext,
                gen,
                fallbackModel,
                candidatesCopy,
                beam,
                lowCpu,
                paraEnabled,
                silenceTimeoutSec,
                audioFocusMode,
                noiseSuppression,
                contextBiasing,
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

    /** Immediately unloads cached native models (e.g. after deleting a model or toggling paragraphing). */
    public void invalidateCachedModel() {
        mainHandler.removeCallbacks(idleReleaseTask);
        worker.execute(this::releaseAllCachedNativeInternal);
    }

    /**
     * Releases cached native ASR & TinyLID memory promptly under Android memory
     * pressure when no dictation session is actively running.
     */
    public void onTrimMemory(int level) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
                || level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            if (!isActive()) {
                mainHandler.removeCallbacks(idleReleaseTask);
                worker.execute(this::releaseAllCachedNativeInternal);
            }
        }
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
                List<TinyAsrModelStorage.InstalledModel> all =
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
                        "TinyASR API v" + version + " OK, no language model installed"));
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
            String lidNote = TinyAsrModelStorage.isTinyLidInstalled(appContext) ? ", TinyLID ready" : "";
            String summary = "TinyASR v" + version + " OK (" + fa.model.fileName
                    + ", chunk=" + cachedChunkMs + "ms" + lidNote + ")";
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
            TinyAsrModelStorage.ResolvedModel initialModel,
            List<TinyAsrModelStorage.ResolvedModel> lidCandidates,
            int beam,
            boolean lowCpu,
            boolean paraEnabled,
            int silenceTimeoutSec,
            String audioFocusMode,
            boolean noiseSuppression,
            ContextBiasing contextBiasing,
            AtomicBoolean recording,
            AtomicBoolean cancelled,
            BlockingQueue<AudioChunk> queue,
            Listener listener) {
        long sessionHandle = 0L;
        Thread audioThread = null;
        AudioFocusHolder focusHolder = null;
        try {
            if (workerPinned.compareAndSet(false, true)) {
                TinyAsrNative.pinBigCores();
            }

            // 1. Start AudioRecord IMMEDIATELY in parallel with asset extraction & model load
            //    so zero milliseconds of initial speech are lost on cold start!
            final int captureChunkSamples = Math.max(
                    SAMPLE_RATE_HZ / 10,
                    (SAMPLE_RATE_HZ * (cachedChunkMs > 0 ? cachedChunkMs : DEFAULT_CHUNK_MS)) / 1000);

            focusHolder = AudioFocusHolder.acquire(appContext, audioFocusMode);

            AudioRecord recorder = createAudioRecord(captureChunkSamples);
            if (recorder == null) {
                notifyError(listener, gen, "Microphone initialization failed (check RECORD_AUDIO permission)");
                return;
            }

            final AudioRecord activeRecorder = recorder;
            final boolean useNs = noiseSuppression;
            audioThread = new Thread(
                    () -> captureAudioLoop(activeRecorder, captureChunkSamples, useNs, recording, cancelled, queue),
                    "PixelBoard-TinyASR-Audio");
            activeAudioThread = audioThread;
            audioThread.start();

            // 2. Ensure bundled assets exist on disk (off UI thread while audio is already buffering!).
            TinyAsrModelStorage.ensureBundledAssetsExtracted(appContext);

            if (cancelled.get() || gen != sessionGeneration.get()) {
                return;
            }

            // 3. Resolve target model — optionally running TinyLID on buffered initial audio.
            TinyAsrModelStorage.ResolvedModel resolvedModel = initialModel;
            List<AudioChunk> preBufferedForReplay = null;

            boolean useLid = lidCandidates != null
                    && lidCandidates.size() >= 2
                    && TinyAsrModelStorage.isTinyLidInstalled(appContext);

            if (useLid) {
                notifyState(listener, gen, State.DETECTING_LANGUAGE, "");
                LidCaptureResult lidResult = runTinyLidDetectionOnWorker(
                        appContext, gen, lidCandidates, initialModel, recording, cancelled, queue, listener);
                if (cancelled.get() || gen != sessionGeneration.get()) {
                    return;
                }
                resolvedModel = lidResult.chosenModel;
                preBufferedForReplay = lidResult.bufferedChunks;
                if (resolvedModel != null) {
                    activeLanguageCode = resolvedModel.exactLanguageCode;
                    final String resolvedCode = resolvedModel.exactLanguageCode;
                    mainHandler.post(() -> {
                        if (gen == sessionGeneration.get()) {
                            listener.onLanguageResolved(resolvedCode);
                        }
                    });
                }
            } else if (resolvedModel == null) {
                resolvedModel = TinyAsrModelStorage.resolveInstalledModelForLanguage(
                        appContext, TinyAsrModelCatalog.DEFAULT_BUNDLED_LANG_CODE);
            }

            if (resolvedModel == null) {
                notifyError(listener, gen, "No TinyASR offline language model installed");
                return;
            }

            // 4. Load or reuse cached ASR model on worker thread (audio keeps buffering in queue!).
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

            if (contextBiasing != null && contextBiasing.hasContent()) {
                TinyAsrNative.bridge().sessionSetContext(
                        sessionHandle,
                        contextBiasing.title,
                        contextBiasing.description,
                        contextBiasing.caption,
                        contextBiasing.score);
            }

            activeLanguageCode = resolvedModel.exactLanguageCode;
            notifyState(listener, gen, State.LISTENING, resolvedModel.exactLanguageCode);

            AdaptiveSilenceTracker silenceTracker =
                    new AdaptiveSilenceTracker(silenceTimeoutSec, System.currentTimeMillis());

            // 5. Losslessly replay any audio chunks captured during TinyLID classification.
            if (preBufferedForReplay != null && !preBufferedForReplay.isEmpty()) {
                for (AudioChunk buffered : preBufferedForReplay) {
                    if (cancelled.get() || gen != sessionGeneration.get()) {
                        return;
                    }
                    if (!buffered.endOfStream && buffered.length > 0) {
                        processAudioChunk(sessionHandle, buffered, silenceTracker, gen, listener);
                        recycleBuffer(buffered.samples);
                    }
                }
            }

            // 6. Main live streaming loop (drains cold-start buffered chunks then streams real-time).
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
                    if (silenceTracker.shouldAutoStop(System.currentTimeMillis())) {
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

                processAudioChunk(sessionHandle, chunk, silenceTracker, gen, listener);
                recycleBuffer(chunk.samples);

                if (silenceTracker.shouldAutoStop(System.currentTimeMillis())) {
                    recording.set(false);
                    break;
                }
            }

            recording.set(false);
            if (audioThread != null) {
                try {
                    audioThread.join(1200L);
                } catch (InterruptedException ignored) {
                }
            }

            // 7. Drain residual chunks and run full-context second-pass finish.
            if (!cancelled.get() && gen == sessionGeneration.get()) {
                notifyState(listener, gen, State.FINALIZING, resolvedModel.exactLanguageCode);
                AudioChunk residual;
                while ((residual = queue.poll()) != null) {
                    if (!residual.endOfStream && residual.length > 0) {
                        processAudioChunk(sessionHandle, residual, silenceTracker, gen, listener);
                        recycleBuffer(residual.samples);
                    }
                }
                String finalJson = TinyAsrNative.bridge().sessionFinish(sessionHandle);
                if (finalJson != null && !finalJson.isEmpty()) {
                    TinyAsrEventParser.ParsedBatch finalBatch = TinyAsrEventParser.parse(finalJson);
                    dispatchEvents(listener, gen, finalBatch, true);
                } else {
                    dispatchEvents(listener, gen, TinyAsrEventParser.parse(null), true);
                }
                notifyState(listener, gen, State.IDLE, "");
            }
        } catch (Throwable throwable) {
            Log.w(TAG, "TinyASR worker error", throwable);
            notifyError(listener, gen, throwable.getMessage() != null
                    ? throwable.getMessage() : "TinyASR recognition error");
        } finally {
            recording.set(false);
            if (focusHolder != null) {
                focusHolder.release();
            }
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

    private void processAudioChunk(
            long sessionHandle,
            AudioChunk chunk,
            AdaptiveSilenceTracker silenceTracker,
            int gen,
            Listener listener) {
        String json = TinyAsrNative.bridge().sessionPush(sessionHandle, chunk.samples, chunk.length);
        TinyAsrEventParser.ParsedBatch batch = (json == null || json.isEmpty())
                ? null
                : TinyAsrEventParser.parse(json);
        silenceTracker.onChunkProcessed(chunk.rms, batch, System.currentTimeMillis());
        if (batch != null && (batch.hasSpeechActivity() || batch.hasPartial)) {
            dispatchEvents(listener, gen, batch, false);
        }
    }

    // ===== TINYLID SPOKEN LANGUAGE DETECTION =====
    private static final class LidCaptureResult {
        final TinyAsrModelStorage.ResolvedModel chosenModel;
        final List<AudioChunk> bufferedChunks;

        LidCaptureResult(TinyAsrModelStorage.ResolvedModel chosenModel, List<AudioChunk> bufferedChunks) {
            this.chosenModel = chosenModel;
            this.bufferedChunks = bufferedChunks;
        }
    }

    private LidCaptureResult runTinyLidDetectionOnWorker(
            Context appContext,
            int gen,
            List<TinyAsrModelStorage.ResolvedModel> candidates,
            TinyAsrModelStorage.ResolvedModel fallbackModel,
            AtomicBoolean recording,
            AtomicBoolean cancelled,
            BlockingQueue<AudioChunk> queue,
            Listener listener) {
        List<AudioChunk> buffered = new ArrayList<>(32);
        long lidHandle = ensureLidLoadedOnWorker(appContext);
        if (lidHandle == 0L) {
            return new LidCaptureResult(
                    fallbackModel != null ? fallbackModel : candidates.get(0),
                    buffered);
        }

        int totalSamples = 0;
        int speechSamples = 0;

        while (!cancelled.get() && gen == sessionGeneration.get()) {
            AudioChunk chunk;
            try {
                chunk = queue.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                break;
            }
            if (chunk == null) {
                if (!recording.get()) {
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

            buffered.add(chunk);
            totalSamples += chunk.length;
            if (chunk.rms >= 0.015f) {
                speechSamples += chunk.length;
            }
            if (speechSamples >= LID_MIN_SPEECH_SAMPLES || totalSamples >= LID_MAX_TOTAL_SAMPLES) {
                break;
            }
        }

        TinyAsrModelStorage.ResolvedModel chosen = selectModelViaTinyLid(
                lidHandle, buffered, totalSamples, candidates, fallbackModel);
        return new LidCaptureResult(chosen, buffered);
    }

    static TinyAsrModelStorage.ResolvedModel selectModelViaTinyLid(
            long lidHandle,
            List<AudioChunk> buffered,
            int totalSamples,
            List<TinyAsrModelStorage.ResolvedModel> candidates,
            TinyAsrModelStorage.ResolvedModel fallbackModel) {
        TinyAsrModelStorage.ResolvedModel defaultChoice =
                fallbackModel != null ? fallbackModel : (candidates.isEmpty() ? null : candidates.get(0));
        if (lidHandle == 0L || totalSamples <= 0 || candidates == null || candidates.isEmpty()) {
            return defaultChoice;
        }
        float[] combined = new float[totalSamples];
        int offset = 0;
        for (AudioChunk chunk : buffered) {
            if (!chunk.endOfStream && chunk.samples != null && chunk.length > 0) {
                System.arraycopy(chunk.samples, 0, combined, offset, chunk.length);
                offset += chunk.length;
            }
        }
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < candidates.size(); i++) {
            if (i > 0) {
                csv.append(',');
            }
            csv.append(candidates.get(i).exactLanguageCode);
        }
        float[] probOut = new float[1];
        String detected = TinyAsrNative.bridge().lidDetect(
                lidHandle, combined, offset, csv.toString(), probOut);
        if (detected == null || detected.isEmpty() || probOut[0] < LID_MIN_CONFIDENCE) {
            return defaultChoice;
        }
        for (TinyAsrModelStorage.ResolvedModel candidate : candidates) {
            if (candidate.exactLanguageCode.equalsIgnoreCase(detected)) {
                return candidate;
            }
        }
        String detectedBase = TinyAsrModelCatalog.baseSubtag(detected);
        for (TinyAsrModelStorage.ResolvedModel candidate : candidates) {
            if (TinyAsrModelCatalog.baseSubtag(candidate.exactLanguageCode).equalsIgnoreCase(detectedBase)) {
                return candidate;
            }
        }
        return defaultChoice;
    }

    private long ensureLidLoadedOnWorker(Context appContext) {
        if (!TinyAsrNative.isAvailable()) {
            return 0L;
        }
        File lidFile = TinyAsrModelStorage.tinyLidFile(appContext);
        if (!lidFile.isFile()) {
            return 0L;
        }
        String path = lidFile.getAbsolutePath();
        if (cachedLidHandle != 0L && path.equals(cachedLidPath)) {
            return cachedLidHandle;
        }
        releaseCachedLidInternal();
        File vad = TinyAsrModelStorage.vadFile(appContext);
        String vadPath = vad.isFile() ? vad.getAbsolutePath() : null;
        String[] errOut = new String[1];
        long handle = TinyAsrNative.bridge().lidLoadFile(path, vadPath, 0, errOut);
        if (handle != 0L) {
            cachedLidHandle = handle;
            cachedLidPath = path;
        } else if (errOut[0] != null) {
            Log.w(TAG, "TinyLID load failed: " + errOut[0]);
        }
        return handle;
    }

    // ===== NATIVE MODEL CACHE =====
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
        long handle = 0L;
        try {
            handle = TinyAsrNative.bridge().loadModel(
                    path,
                    vad.getAbsolutePath(),
                    paraPath,
                    0, // auto core-pinned thread count (<=4 on arm64, <=2 on armv7)
                    errOut);
        } catch (OutOfMemoryError oom) {
            releaseAllCachedNativeInternal();
            errOut[0] = "Out of memory loading TinyASR model";
            return 0L;
        }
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

    private void releaseCachedLidInternal() {
        if (cachedLidHandle != 0L) {
            TinyAsrNative.bridge().lidFree(cachedLidHandle);
            cachedLidHandle = 0L;
            cachedLidPath = null;
        }
    }

    private void releaseAllCachedNativeInternal() {
        releaseCachedModelInternal();
        releaseCachedLidInternal();
    }

    private void scheduleIdleModelRelease() {
        mainHandler.removeCallbacks(idleReleaseTask);
        mainHandler.postDelayed(idleReleaseTask, resolveIdleReleaseMs());
    }

    static long resolveIdleReleaseMs() {
        return is64BitProcess() ? MODEL_IDLE_RELEASE_MS_64BIT : MODEL_IDLE_RELEASE_MS_32BIT;
    }

    private static boolean is64BitProcess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                return Process.is64Bit();
            } catch (Throwable ignored) {
            }
        }
        return true;
    }

    // ===== BUFFER POOL =====
    private float[] acquireBuffer(int minSize) {
        float[] pooled = bufferPool.poll();
        if (pooled != null && pooled.length >= minSize) {
            return pooled;
        }
        return new float[minSize];
    }

    private void recycleBuffer(float[] buf) {
        if (buf != null) {
            bufferPool.offer(buf);
        }
    }

    // ===== AUDIO CAPTURE, NOISE SUPPRESSION & AUDIO FOCUS =====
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

    private void captureAudioLoop(
            AudioRecord recorder,
            int chunkSamples,
            boolean noiseSuppressionEnabled,
            AtomicBoolean recording,
            AtomicBoolean cancelled,
            BlockingQueue<AudioChunk> queue) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {
        }
        NoiseSuppressor suppressor = null;
        if (noiseSuppressionEnabled) {
            try {
                if (NoiseSuppressor.isAvailable()) {
                    suppressor = NoiseSuppressor.create(recorder.getAudioSessionId());
                    if (suppressor != null) {
                        suppressor.setEnabled(true);
                    }
                }
            } catch (Throwable throwable) {
                Log.w(TAG, "Hardware NoiseSuppressor unavailable", throwable);
                suppressor = null;
            }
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
                float[] floats = acquireBuffer(read);
                double sumSq = 0.0;
                for (int i = 0; i < read; i++) {
                    float sample = pcm16[i] * PCM16_INV_SCALE;
                    floats[i] = sample;
                    sumSq += (double) sample * (double) sample;
                }
                float rms = (float) Math.sqrt(sumSq / read);
                AudioChunk chunk = new AudioChunk(floats, read, rms, false);
                if (!queue.offer(chunk)) {
                    AudioChunk dropped = queue.poll();
                    if (dropped != null) {
                        recycleBuffer(dropped.samples);
                    }
                    queue.offer(chunk);
                }
            }
        } catch (Throwable throwable) {
            Log.w(TAG, "Audio capture loop terminated unexpectedly", throwable);
        } finally {
            if (suppressor != null) {
                try {
                    suppressor.release();
                } catch (Throwable ignored) {
                }
            }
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

    private static final class AudioFocusHolder {
        private final AudioManager audioManager;
        private final AudioFocusRequest focusRequest;
        private final AudioManager.OnAudioFocusChangeListener legacyListener;

        private AudioFocusHolder(
                AudioManager audioManager,
                AudioFocusRequest focusRequest,
                AudioManager.OnAudioFocusChangeListener legacyListener) {
            this.audioManager = audioManager;
            this.focusRequest = focusRequest;
            this.legacyListener = legacyListener;
        }

        @SuppressWarnings("deprecation")
        static AudioFocusHolder acquire(Context context, String mode) {
            if (context == null || TinyAsrSettings.AUDIO_FOCUS_OFF.equals(mode)) {
                return null;
            }
            try {
                AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) {
                    return null;
                }
                int gain = TinyAsrSettings.AUDIO_FOCUS_PAUSE.equals(mode)
                        ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                        : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
                AudioManager.OnAudioFocusChangeListener listener = focusChange -> { };
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build();
                    AudioFocusRequest req = new AudioFocusRequest.Builder(gain)
                            .setAudioAttributes(attrs)
                            .setAcceptsDelayedFocusGain(false)
                            .setWillPauseWhenDucked(false)
                            .setOnAudioFocusChangeListener(listener)
                            .build();
                    am.requestAudioFocus(req);
                    return new AudioFocusHolder(am, req, listener);
                } else {
                    am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, gain);
                    return new AudioFocusHolder(am, null, listener);
                }
            } catch (Throwable throwable) {
                Log.w(TAG, "AudioFocus request failed", throwable);
                return null;
            }
        }

        @SuppressWarnings("deprecation")
        void release() {
            if (audioManager == null) {
                return;
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                    audioManager.abandonAudioFocusRequest(focusRequest);
                } else if (legacyListener != null) {
                    audioManager.abandonAudioFocus(legacyListener);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ===== LISTENER DISPATCH =====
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
