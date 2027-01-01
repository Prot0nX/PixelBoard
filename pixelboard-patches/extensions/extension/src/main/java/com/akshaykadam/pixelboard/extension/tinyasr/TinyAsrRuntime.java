/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.Manifest;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.TextView;
import android.widget.Toast;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsActivity;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runtime coordinator and bytecode hook entrypoint for TinyASR offline speech-to-text.
 *
 * <p>Hooks into {@code LatinIME} ({@link InputMethodService}) and {@code SoftKeyboardView}
 * in a Gboard-version-agnostic manner so the main microphone key seamlessly triggers
 * offline TinyASR with zero UI-thread disk I/O, on-device context biasing, optional
 * TinyLID spoken language detection, smart fallback to Gboard/Rambler, and automatic
 * memory trimming via {@link ComponentCallbacks2}.</p>
 */
public final class TinyAsrRuntime {
    // ===== CONFIGURATION =====
    private static final String TAG = "PixelBoardTinyASR";
    private static final String MIC_KEY_ID = "key_pos_header_power_key";
    private static final String SPACE_KEY_ID = "key_pos_space";
    private static final int KEYCODE_START_VOICE_INPUT = -10042;
    private static final int KEYCODE_VOICE_INPUT_ALT = -10066;
    private static final long BYPASS_WINDOW_MS = 1800L;
    private static final int CONTEXT_BEFORE_CURSOR_CHARS = 300;

    private static final String[] MIC_DESCRIPTION_HINTS = {
            "voice", "dictat", "mic", "speech", "talk",
            "صوتی", "گفتار", "میکروفون", "صوت", "گویش",
            "الإملاء", "ميكروفون",
            "голос", "дикт", "микрофон",
            "sesli", "mikrofon",
            "sprache", "diktier", "dictée", "voz", "vocale"
    };

    private static final String[] NON_MIC_DESCRIPTION_HINTS = {
            "close", "cancel", "back", "done", "clear", "delete", "backspace", "collapse",
            "بستن", "لغو", "بازگشت", "پاک", "حذف", "انجام"
    };

    // ===== STATE =====
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService PREPARE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PixelBoard-TinyASR-Prepare");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean INITIAL_EXTRACT_SCHEDULED = new AtomicBoolean(false);
    private static final AtomicBoolean TRIM_CALLBACK_REGISTERED = new AtomicBoolean(false);

    private static volatile WeakReference<InputMethodService> activeServiceRef = new WeakReference<>(null);
    private static volatile EditorInfo activeEditorInfo;
    private static volatile String observedLanguageTag;

    private static volatile boolean interceptingCurrentGesture;
    private static volatile WeakReference<View> trackedKeyboardViewRef = new WeakReference<>(null);
    private static volatile WeakReference<View> trackedMicViewRef = new WeakReference<>(null);
    private static volatile long bypassStockMicUntilMs;

    private static TinyAsrVoiceOverlay activeOverlay;
    private static TinyAsrModelStorage.ResolvedModel activeModel;
    private static final TinyAsrEditorSession EDITOR_SESSION = new TinyAsrEditorSession();

    private TinyAsrRuntime() {
    }

    // ===== BYTECODE HOOK ENTRYPOINTS (Registered in RuntimeAbi.kt) =====

    /** Called from {@code LatinIME.onStartInputView(EditorInfo, boolean)}. */
    public static void onImeStartInputView(InputMethodService service, EditorInfo editorInfo) {
        if (service == null) {
            return;
        }
        activeServiceRef = new WeakReference<>(service);
        activeEditorInfo = editorInfo;
        registerTrimMemoryCallbackOnce(service);
        scheduleInitialAssetExtraction(service);
        if (TinyAsrEngine.getInstance().isActive()) {
            cancelActiveDictation();
        }
    }

    /** Called from {@code LatinIME.onFinishInputView(boolean)}. */
    public static void onImeFinishInputView(InputMethodService service) {
        if (service != null) {
            activeServiceRef = new WeakReference<>(service);
        }
        if (TinyAsrEngine.getInstance().isActive() || (activeOverlay != null && activeOverlay.isShowing())) {
            stopActiveDictation();
        }
    }

    /** Fallback service capture from {@code LatinIME.onComputeInsets}. */
    public static void onImeComputeInsets(InputMethodService service) {
        if (service != null) {
            activeServiceRef = new WeakReference<>(service);
            registerTrimMemoryCallbackOnce(service);
            scheduleInitialAssetExtraction(service);
        }
    }

    /**
     * Called from {@code SoftKeyboardView.dispatchTouchEvent(MotionEvent)}.
     * Performs strictly zero disk I/O so touch latency stays sub-millisecond.
     *
     * @return {@code true} if TinyASR consumed the touch event on the microphone key
     */
    public static boolean onKeyboardViewTouch(View keyboardView, MotionEvent event) {
        if (keyboardView == null || event == null) {
            return false;
        }
        try {
            Context context = keyboardView.getContext();
            if (context == null) {
                return false;
            }
            if (SystemClock.uptimeMillis() < bypassStockMicUntilMs) {
                return false;
            }

            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                interceptingCurrentGesture = false;
                if (!TinyAsrSettings.isTinyAsrEngineSelected(context)) {
                    return false;
                }
                View micView = findHitVoiceKey(keyboardView, event);
                if (micView == null) {
                    return false;
                }
                if (!TinyAsrEngine.getInstance().isActive()
                        && !shouldHandleLanguageWithTinyAsrZeroIo(context, keyboardView)) {
                    // Smart fallback to Gboard / Rambler for languages without an installed model.
                    return false;
                }
                interceptingCurrentGesture = true;
                trackedKeyboardViewRef = new WeakReference<>(keyboardView);
                trackedMicViewRef = new WeakReference<>(micView);
                return true;
            }

            if (!interceptingCurrentGesture) {
                return false;
            }

            if (action == MotionEvent.ACTION_MOVE) {
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                interceptingCurrentGesture = false;
                View micView = trackedMicViewRef.get();
                if (micView != null && isTouchInsideViewWithSlop(micView, event, 32)) {
                    onMicTapped(keyboardView, micView);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                interceptingCurrentGesture = false;
                return true;
            }
        } catch (Throwable throwable) {
            interceptingCurrentGesture = false;
            Log.w(TAG, "TinyASR touch interception failed; falling back to stock", throwable);
        }
        return false;
    }

    /** Optional hook when Gboard observes/switches an active language tag object. */
    public static void onActiveLanguageTagObserved(Object languageTag) {
        if (languageTag == null) {
            return;
        }
        String raw = languageTag.toString();
        String norm = TinyAsrModelCatalog.normalizeLanguageCode(raw);
        if (norm != null && !norm.isEmpty()) {
            observedLanguageTag = norm;
        }
    }

    // ===== DICTATION FLOW =====
    private static void onMicTapped(View keyboardView, View micView) {
        if (TinyAsrEngine.getInstance().isActive()) {
            stopActiveDictation();
            return;
        }
        Context context = keyboardView.getContext();
        if (context == null) {
            return;
        }
        if (!hasRecordAudioPermission(context)) {
            Toast.makeText(
                    context,
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_permission_needed),
                    Toast.LENGTH_LONG).show();
            openTinyAsrSettings(context);
            return;
        }

        boolean autoAudioLid = TinyAsrSettings.isAudioLanguageAutoDetectEnabled(context);
        List<TinyAsrModelStorage.InstalledModel> cachedModels =
                TinyAsrModelStorage.isInventoryCacheWarm()
                        ? TinyAsrModelStorage.listInstalledModelsCached(context)
                        : TinyAsrModelStorage.listInstalledModels(context);

        List<TinyAsrModelStorage.ResolvedModel> allCandidates = collectAllResolvedCandidates(cachedModels);
        TinyAsrModelStorage.ResolvedModel resolved = resolveTargetModelFromList(context, keyboardView, cachedModels, null);

        // If first-boot background extraction of bundled Persian isn't done yet, let the worker
        // start AudioRecord immediately and finish extraction off the UI thread!
        if (resolved == null
                && !TinyAsrModelStorage.isInitialExtractionCompleted()
                && TinyAsrModelStorage.hasBundledModelAsset(context, TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE)) {
            startDictationSession(context, keyboardView, micView, null, Collections.emptyList());
            return;
        }

        if (resolved == null && (!autoAudioLid || allCandidates.isEmpty())) {
            if (TinyAsrSettings.isFallbackToGboardEnabled(context)) {
                dispatchStockMicTap(keyboardView, micView);
            } else {
                Toast.makeText(
                        context,
                        GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_no_model_toast),
                        Toast.LENGTH_LONG).show();
                openTinyAsrSettings(context);
            }
            return;
        }

        if (resolved == null && !allCandidates.isEmpty()) {
            resolved = allCandidates.get(0);
        }

        List<TinyAsrModelStorage.ResolvedModel> lidCandidates =
                (autoAudioLid && allCandidates.size() >= 2 && TinyAsrModelStorage.isTinyLidInstalled(context))
                        ? allCandidates
                        : Collections.emptyList();

        startDictationSession(context, keyboardView, micView, resolved, lidCandidates);
    }

    private static void startDictationSession(
            Context context,
            View keyboardView,
            View micView,
            TinyAsrModelStorage.ResolvedModel resolved,
            List<TinyAsrModelStorage.ResolvedModel> lidCandidates) {
        activeModel = resolved;
        EDITOR_SESSION.resetForNewSession();

        if (activeOverlay == null) {
            activeOverlay = new TinyAsrVoiceOverlay(context, new TinyAsrVoiceOverlay.Callbacks() {
                @Override
                public void onStopRequested() {
                    stopActiveDictation();
                }

                @Override
                public void onCancelRequested() {
                    cancelActiveDictation();
                }

                @Override
                public void onSwitchLanguageRequested() {
                    cycleInstalledLanguageAndRestart(keyboardView, micView);
                }

                @Override
                public void onSwitchToGboardRequested() {
                    cancelActiveDictation();
                    dispatchStockMicTap(keyboardView, micView);
                }

                @Override
                public void onUndoRequested() {
                    undoLastDictation();
                }

                @Override
                public void onOpenSettingsRequested() {
                    cancelActiveDictation();
                    openTinyAsrSettings(context);
                }
            });
        }

        String initialChipLang = !lidCandidates.isEmpty()
                ? "Auto"
                : (resolved != null ? resolved.exactLanguageCode : TinyAsrModelCatalog.DEFAULT_BUNDLED_LANG_CODE);
        activeOverlay.show(keyboardView, initialChipLang, EDITOR_SESSION.hasUndoableText());

        TinyAsrEngine.ContextBiasing biasing = buildContextBiasing(
                context, activeEditorInfo, currentInputConnection());

        TinyAsrEngine.Listener engineListener = new TinyAsrEngine.Listener() {
            @Override
            public void onStateChanged(TinyAsrEngine.State state, String detail) {
                if (activeOverlay == null) {
                    return;
                }
                if (state == TinyAsrEngine.State.LOADING_MODEL) {
                    activeOverlay.setBusyState(true);
                    activeOverlay.updateStatus(GboardSettingsText.get(
                            context, R.string.gboard_patches_tinyasr_header_status_loading));
                } else if (state == TinyAsrEngine.State.DETECTING_LANGUAGE) {
                    activeOverlay.setBusyState(false);
                    activeOverlay.updateStatus(GboardSettingsText.get(
                            context, R.string.gboard_patches_tinyasr_header_status_detecting));
                } else if (state == TinyAsrEngine.State.LISTENING) {
                    activeOverlay.setBusyState(false);
                    activeOverlay.updateStatus(GboardSettingsText.get(
                            context, R.string.gboard_patches_tinyasr_header_status_listening));
                } else if (state == TinyAsrEngine.State.FINALIZING) {
                    activeOverlay.setBusyState(true);
                    activeOverlay.updateStatus(GboardSettingsText.get(
                            context, R.string.gboard_patches_tinyasr_header_status_finalizing));
                } else if (state == TinyAsrEngine.State.IDLE) {
                    activeOverlay.dismiss();
                    activeOverlay = null;
                }
            }

            @Override
            public void onLanguageResolved(String langCode) {
                if (activeOverlay != null && langCode != null && !langCode.isEmpty()) {
                    activeOverlay.updateLanguage(langCode);
                }
                if (langCode != null) {
                    for (TinyAsrModelStorage.ResolvedModel cand : lidCandidates) {
                        if (cand.exactLanguageCode.equalsIgnoreCase(langCode)) {
                            activeModel = cand;
                            break;
                        }
                    }
                }
            }

            @Override
            public void onAudioLevel(float normalizedLevel) {
                if (activeOverlay != null) {
                    activeOverlay.updateAudioLevel(normalizedLevel);
                }
            }

            @Override
            public void onEvents(TinyAsrEventParser.ParsedBatch batch, boolean isFinal) {
                applyParsedBatchToEditor(context, batch, isFinal);
            }

            @Override
            public void onError(String message) {
                if (activeOverlay != null) {
                    activeOverlay.dismiss();
                    activeOverlay = null;
                }
                Toast.makeText(context, "TinyASR: " + message, Toast.LENGTH_LONG).show();
            }
        };

        if (!lidCandidates.isEmpty()) {
            TinyAsrEngine.getInstance().startAutoLanguageSession(
                    context, resolved, lidCandidates, biasing, engineListener);
        } else {
            TinyAsrEngine.getInstance().startSession(
                    context, resolved, biasing, engineListener);
        }
    }

    /**
     * Builds on-device context biasing parameters using custom user vocabulary
     * (highest priority in {@code title}), recent pre-cursor editor text
     * ({@code description}), and editor field hint ({@code caption}).
     * Package-private for JVM unit tests.
     */
    static TinyAsrEngine.ContextBiasing buildContextBiasing(
            Context context, EditorInfo editorInfo, InputConnection ic) {
        String customVocab = context != null ? TinyAsrSettings.getCustomVocabulary(context) : "";
        String editorLabel = (editorInfo != null && editorInfo.label != null)
                ? editorInfo.label.toString().trim() : "";
        String editorHint = (editorInfo != null && editorInfo.hintText != null)
                ? editorInfo.hintText.toString().trim() : "";

        String preCursor = "";
        if (ic != null) {
            try {
                CharSequence before = ic.getTextBeforeCursor(CONTEXT_BEFORE_CURSOR_CHARS, 0);
                if (before != null) {
                    preCursor = sanitizeContextSnippet(before.toString());
                }
            } catch (Throwable ignored) {
            }
        }

        return assembleContextBiasing(customVocab, editorLabel, preCursor, editorHint);
    }

    static TinyAsrEngine.ContextBiasing assembleContextBiasing(
            String customVocab, String editorLabel, String preCursorText, String editorHint) {
        StringBuilder title = new StringBuilder();
        if (customVocab != null && !customVocab.trim().isEmpty()) {
            title.append(customVocab.trim());
        }
        if (editorLabel != null && !editorLabel.trim().isEmpty()) {
            if (title.length() > 0) {
                title.append(' ');
            }
            title.append(editorLabel.trim());
        }
        String desc = preCursorText != null ? sanitizeContextSnippet(preCursorText) : "";
        String caption = editorHint != null ? sanitizeContextSnippet(editorHint) : "";

        return new TinyAsrEngine.ContextBiasing(
                title.length() > 0 ? title.toString() : null,
                !desc.isEmpty() ? desc : null,
                !caption.isEmpty() ? caption : null,
                0f);
    }

    private static String sanitizeContextSnippet(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), CONTEXT_BEFORE_CURSOR_CHARS));
        boolean prevSpace = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 && c != '\n' && c != '\t') {
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        return sb.toString().trim();
    }

    private static void stopActiveDictation() {
        TinyAsrEngine.getInstance().stopAndFinish();
    }

    private static void cancelActiveDictation() {
        TinyAsrEngine.getInstance().cancelSession();
        clearComposingInEditor();
        if (activeOverlay != null) {
            activeOverlay.dismiss();
            activeOverlay = null;
        }
    }

    private static void cycleInstalledLanguageAndRestart(View keyboardView, View micView) {
        if (keyboardView == null) {
            return;
        }
        Context context = keyboardView.getContext();
        if (context == null) {
            return;
        }
        List<TinyAsrModelStorage.InstalledModel> models = TinyAsrModelStorage.listInstalledModels(context);
        List<TinyAsrModelStorage.ResolvedModel> choices = collectAllResolvedCandidates(models);
        if (choices.size() <= 1) {
            cancelActiveDictation();
            openTinyAsrSettings(context);
            return;
        }
        String current = activeModel != null ? activeModel.exactLanguageCode : "";
        int nextIdx = 0;
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).exactLanguageCode.equalsIgnoreCase(current)) {
                nextIdx = (i + 1) % choices.size();
                break;
            }
        }
        TinyAsrModelStorage.ResolvedModel next = choices.get(nextIdx);
        cancelActiveDictation();
        startDictationSession(context, keyboardView, micView, next, Collections.emptyList());
    }

    private static List<TinyAsrModelStorage.ResolvedModel> collectAllResolvedCandidates(
            List<TinyAsrModelStorage.InstalledModel> models) {
        if (models == null || models.isEmpty()) {
            return Collections.emptyList();
        }
        List<TinyAsrModelStorage.ResolvedModel> choices = new ArrayList<>();
        for (TinyAsrModelStorage.InstalledModel m : models) {
            for (String lang : m.languages) {
                choices.add(new TinyAsrModelStorage.ResolvedModel(m, lang));
            }
        }
        return choices;
    }

    private static void dispatchStockMicTap(View keyboardView, View micView) {
        if (keyboardView == null || micView == null || !keyboardView.isAttachedToWindow()) {
            return;
        }
        bypassStockMicUntilMs = SystemClock.uptimeMillis() + BYPASS_WINDOW_MS;
        MAIN_HANDLER.post(() -> {
            try {
                int[] kbLoc = new int[2];
                int[] micLoc = new int[2];
                keyboardView.getLocationOnScreen(kbLoc);
                micView.getLocationOnScreen(micLoc);
                float x = (micLoc[0] - kbLoc[0]) + micView.getWidth() * 0.5f;
                float y = (micLoc[1] - kbLoc[1]) + micView.getHeight() * 0.5f;
                long now = SystemClock.uptimeMillis();
                MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
                MotionEvent up = MotionEvent.obtain(now, now + 45L, MotionEvent.ACTION_UP, x, y, 0);
                keyboardView.dispatchTouchEvent(down);
                keyboardView.dispatchTouchEvent(up);
                down.recycle();
                up.recycle();
            } catch (Throwable throwable) {
                Log.w(TAG, "Failed to dispatch fallback stock mic tap", throwable);
            }
        });
    }

    // ===== INPUT CONNECTION TEXT COMMIT / DIFFING / REPLACE / UNDO =====
    private static void applyParsedBatchToEditor(
            Context context, TinyAsrEventParser.ParsedBatch batch, boolean isFinal) {
        if (batch == null) {
            return;
        }
        InputConnection ic = currentInputConnection();
        if (ic == null) {
            return;
        }
        String preview = EDITOR_SESSION.applyBatch(ic, batch, isFinal);
        updateOverlayPreview(context, preview);
    }

    private static void updateOverlayPreview(Context context, String text) {
        if (activeOverlay != null) {
            if (EDITOR_SESSION.isLivePartialFallbackOnly() && text != null && !text.trim().isEmpty()) {
                activeOverlay.updateFallbackPreview(text.trim());
            } else if (!EDITOR_SESSION.isLivePartialFallbackOnly() && activeOverlay.isFallbackPreviewActive()) {
                activeOverlay.updateStatus(GboardSettingsText.get(
                        context, R.string.gboard_patches_tinyasr_header_status_listening));
            }
            activeOverlay.updateUndoVisible(EDITOR_SESSION.hasUndoableText());
        }
    }

    private static void clearComposingInEditor() {
        EDITOR_SESSION.cancelAndClearPartial(currentInputConnection());
    }

    private static void undoLastDictation() {
        if (EDITOR_SESSION.undoLastDictation(currentInputConnection()) && activeOverlay != null) {
            activeOverlay.updateUndoVisible(false);
        }
    }

    private static InputConnection currentInputConnection() {
        InputMethodService service = activeServiceRef.get();
        return service != null ? service.getCurrentInputConnection() : null;
    }

    // ===== ZERO-IO LANGUAGE RESOLUTION & SMART FALLBACK =====
    private static boolean shouldHandleLanguageWithTinyAsrZeroIo(Context context, View keyboardView) {
        if (!TinyAsrNative.isAvailable()) {
            return false;
        }
        // Zero-IO check using in-memory model snapshot!
        List<TinyAsrModelStorage.InstalledModel> cached =
                TinyAsrModelStorage.listInstalledModelsCached(context);
        if (TinyAsrSettings.isAudioLanguageAutoDetectEnabled(context) && !cached.isEmpty()) {
            return true;
        }
        TinyAsrModelStorage.ResolvedModel resolved =
                resolveTargetModelFromList(context, keyboardView, cached, null);
        if (resolved != null) {
            return true;
        }
        // If initial background asset extraction is still running on first boot, intercept Persian
        // cleanly so worker finishes extraction in parallel with AudioRecord (never block UI thread!).
        if (!TinyAsrModelStorage.isInitialExtractionCompleted()) {
            String desiredLang = detectDesiredLanguageCode(context, keyboardView);
            if (desiredLang == null
                    || TinyAsrModelCatalog.DEFAULT_BUNDLED_LANG_CODE.equalsIgnoreCase(desiredLang)) {
                return TinyAsrModelStorage.hasBundledModelAssetCached(
                        TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE)
                        || !TinyAsrModelStorage.isInventoryCacheWarm();
            }
        }
        return !TinyAsrSettings.isFallbackToGboardEnabled(context);
    }

    private static TinyAsrModelStorage.ResolvedModel resolveTargetModelFromList(
            Context context,
            View keyboardView,
            List<TinyAsrModelStorage.InstalledModel> installed,
            String explicitOverride) {
        if (explicitOverride != null && !explicitOverride.isEmpty()) {
            return TinyAsrModelStorage.resolveFromList(installed, explicitOverride);
        }
        String desired = detectDesiredLanguageCode(context, keyboardView);
        TinyAsrModelStorage.ResolvedModel matched =
                TinyAsrModelStorage.resolveFromList(installed, desired);
        if (matched != null) {
            return matched;
        }
        if (!TinyAsrSettings.isFallbackToGboardEnabled(context)
                && installed != null
                && !installed.isEmpty()
                && !installed.get(0).languages.isEmpty()) {
            return new TinyAsrModelStorage.ResolvedModel(
                    installed.get(0), installed.get(0).languages.get(0));
        }
        return null;
    }

    static String detectDesiredLanguageCode(Context context, View keyboardView) {
        String pref = TinyAsrSettings.getPreferredLanguage(context);
        if (!TinyAsrSettings.LANG_AUTO.equals(pref)
                && !TinyAsrSettings.LANG_AUTO_AUDIO.equals(pref)) {
            return TinyAsrModelCatalog.normalizeLanguageCode(pref);
        }
        String viewLang = inferLanguageFromKeyboardHierarchy(keyboardView);
        if (viewLang != null) {
            return viewLang;
        }
        if (observedLanguageTag != null && !observedLanguageTag.isEmpty()) {
            return observedLanguageTag;
        }
        try {
            InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                InputMethodSubtype subtype = imm.getCurrentInputMethodSubtype();
                if (subtype != null) {
                    String tag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? subtype.getLanguageTag() : subtype.getLocale();
                    String norm = TinyAsrModelCatalog.normalizeLanguageCode(tag);
                    if (norm != null) {
                        return norm;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return TinyAsrModelCatalog.normalizeLanguageCode(Locale.getDefault().toLanguageTag());
    }

    static String inferLanguageFromKeyboardHierarchy(View keyboardView) {
        if (keyboardView == null) {
            return null;
        }
        View root = keyboardView.getRootView();
        if (root == null) {
            root = keyboardView;
        }
        View spaceKey = findShownViewByIdName(root, SPACE_KEY_ID);
        if (spaceKey != null) {
            String spaceText = collectVisibleText(spaceKey);
            String mapped = mapSpacebarLabelToLanguage(spaceText);
            if (mapped != null) {
                return mapped;
            }
        }
        return detectScriptFromVisibleKeys(root);
    }

    static String mapSpacebarLabelToLanguage(String label) {
        if (label == null) {
            return null;
        }
        String lower = label.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return null;
        }
        if (lower.contains("فارسی") || lower.contains("persian") || lower.contains("farsi") || lower.contains("پارس")) {
            return "fa";
        }
        if (lower.contains("english") || lower.contains("انگلیسی") || lower.contains("qwerty")) {
            return "en";
        }
        if (lower.contains("العرب") || lower.contains("arabic") || lower.contains("عربی")) {
            return "ar";
        }
        if (lower.contains("کوردی") || lower.contains("سۆرانی") || lower.contains("sorani")) {
            return "ku-Sorani";
        }
        if (lower.contains("kurmanc") || lower.contains("kurdish")) {
            return "ku-Kurmanji";
        }
        if (lower.contains("türkçe") || lower.contains("turkish") || lower.contains("ترکی")) {
            return "tr";
        }
        if (lower.contains("azərbay") || lower.contains("azerbaijani")) {
            return "az";
        }
        if (lower.contains("рус") || lower.contains("russian")) {
            return "ru";
        }
        if (lower.contains("укра") || lower.contains("ukrainian")) {
            return "uk";
        }
        if (lower.contains("deutsch") || lower.contains("german")) {
            return "de";
        }
        if (lower.contains("français") || lower.contains("french")) {
            return "fr";
        }
        if (lower.contains("español") || lower.contains("spanish")) {
            return "es";
        }
        if (lower.contains("italiano") || lower.contains("italian")) {
            return "it";
        }
        if (lower.contains("português") || lower.contains("portuguese")) {
            return "pt";
        }
        if (lower.contains("اردو") || lower.contains("urdu")) {
            return "ur";
        }
        if (lower.contains("हिन्दी") || lower.contains("hindi")) {
            return "hi";
        }
        if (lower.contains("中文") || lower.contains("chinese")) {
            return "zh-Hans";
        }
        if (lower.contains("日本") || lower.contains("japanese")) {
            return "ja";
        }
        if (lower.contains("한국") || lower.contains("korean")) {
            return "ko";
        }
        return null;
    }

    private static String detectScriptFromVisibleKeys(View root) {
        int[] counts = new int[5];
        countKeyScripts(root, counts, 0);
        if (counts[0] >= 2) {
            return "fa";
        }
        if (counts[1] >= 8) {
            return "ar";
        }
        if (counts[3] >= 8) {
            return "ru";
        }
        if (counts[4] >= 8) {
            return "he";
        }
        if (counts[2] >= 8) {
            return "en";
        }
        return null;
    }

    private static void countKeyScripts(View view, int[] counts, int depth) {
        if (view == null || view.getVisibility() != View.VISIBLE || depth > 10) {
            return;
        }
        if (view instanceof TextView) {
            CharSequence cs = ((TextView) view).getText();
            if (cs != null && cs.length() == 1) {
                char c = cs.charAt(0);
                if (c == 'پ' || c == 'چ' || c == 'ژ' || c == 'گ' || c == 'ک' || c == 'ی') {
                    counts[0]++;
                } else if (c >= 0x0600 && c <= 0x06FF) {
                    counts[1]++;
                } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                    counts[2]++;
                } else if (c >= 0x0400 && c <= 0x04FF) {
                    counts[3]++;
                } else if (c >= 0x0590 && c <= 0x05FF) {
                    counts[4]++;
                }
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                countKeyScripts(group.getChildAt(i), counts, depth + 1);
            }
        }
    }

    // ===== MIC BUTTON HIT-TESTING & VERIFICATION =====
    private static View findHitVoiceKey(View keyboardView, MotionEvent event) {
        View headerMic = findShownViewByIdName(keyboardView, MIC_KEY_ID);
        if (headerMic != null && isTouchInsideViewWithSlop(headerMic, event, 8)
                && isConfirmedVoiceKey(headerMic)) {
            return headerMic;
        }
        return findVoiceSoftKeyAtTouch(keyboardView, event, 0);
    }

    private static View findVoiceSoftKeyAtTouch(View view, MotionEvent event, int depth) {
        if (view == null || view.getVisibility() != View.VISIBLE || depth > 8) {
            return null;
        }
        if (!isTouchInsideViewWithSlop(view, event, 0)) {
            return null;
        }
        String className = view.getClass().getName();
        if (className.endsWith(".SoftKeyView")) {
            return isConfirmedVoiceKey(view) ? view : null;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View hit = findVoiceSoftKeyAtTouch(group.getChildAt(i), event, depth + 1);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    static boolean isConfirmedVoiceKey(View keyView) {
        if (keyView == null || keyView.getVisibility() != View.VISIBLE) {
            return false;
        }
        String desc = collectContentDescriptions(keyView).toLowerCase(Locale.ROOT);
        if (!desc.isEmpty()) {
            for (String nonMic : NON_MIC_DESCRIPTION_HINTS) {
                if (desc.contains(nonMic)) {
                    return false;
                }
            }
            for (String hint : MIC_DESCRIPTION_HINTS) {
                if (desc.contains(hint)) {
                    return true;
                }
            }
        }
        return inspectSoftKeyDefForVoiceKeyCode(keyView);
    }

    private static boolean inspectSoftKeyDefForVoiceKeyCode(View keyView) {
        try {
            for (Field field : keyView.getClass().getDeclaredFields()) {
                if (!field.getType().getName().endsWith(".SoftKeyDef")) {
                    continue;
                }
                field.setAccessible(true);
                Object softKeyDef = field.get(keyView);
                if (softKeyDef == null) {
                    continue;
                }
                String repr = softKeyDef.toString();
                if (repr != null) {
                    String lower = repr.toLowerCase(Locale.ROOT);
                    if (lower.contains("-10042") || lower.contains("-10066")
                            || lower.contains("voice_input") || lower.contains("start_voice")) {
                        return true;
                    }
                }
                for (Method m : softKeyDef.getClass().getMethods()) {
                    if (m.getParameterTypes().length == 0
                            && m.getReturnType().getName().endsWith(".ActionDef")) {
                        Object actionDef = m.invoke(softKeyDef);
                        if (actionDef != null) {
                            String aStr = actionDef.toString();
                            if (aStr != null && (aStr.contains(String.valueOf(KEYCODE_START_VOICE_INPUT))
                                    || aStr.contains(String.valueOf(KEYCODE_VOICE_INPUT_ALT))
                                    || aStr.toLowerCase(Locale.ROOT).contains("voice_input"))) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isTouchInsideViewWithSlop(View view, MotionEvent event, int slopPx) {
        if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) {
            return false;
        }
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        float rx = event.getRawX();
        float ry = event.getRawY();
        Rect rect = new Rect(
                loc[0] - slopPx,
                loc[1] - slopPx,
                loc[0] + view.getWidth() + slopPx,
                loc[1] + view.getHeight() + slopPx);
        return rect.contains(Math.round(rx), Math.round(ry));
    }

    private static View findShownViewByIdName(View root, String idName) {
        if (root == null || idName == null || root.getContext() == null) {
            return null;
        }
        int id = root.getResources().getIdentifier(idName, "id", root.getContext().getPackageName());
        if (id == 0) {
            return null;
        }
        View found = root.findViewById(id);
        return found != null && found.isShown() ? found : null;
    }

    private static String collectContentDescriptions(View view) {
        StringBuilder sb = new StringBuilder();
        appendContentDescriptions(view, sb, 0);
        return sb.toString();
    }

    private static void appendContentDescriptions(View view, StringBuilder sb, int depth) {
        if (view == null || depth > 5) {
            return;
        }
        CharSequence cd = view.getContentDescription();
        if (cd != null && cd.length() > 0) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(cd);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                appendContentDescriptions(group.getChildAt(i), sb, depth + 1);
            }
        }
    }

    private static String collectVisibleText(View view) {
        StringBuilder sb = new StringBuilder();
        appendVisibleText(view, sb, 0);
        return sb.toString();
    }

    private static void appendVisibleText(View view, StringBuilder sb, int depth) {
        if (view == null || view.getVisibility() != View.VISIBLE || depth > 5) {
            return;
        }
        if (view instanceof TextView) {
            CharSequence txt = ((TextView) view).getText();
            if (txt != null && txt.length() > 0) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(txt);
            }
        }
        CharSequence cd = view.getContentDescription();
        if (cd != null && cd.length() > 0) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(cd);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                appendVisibleText(group.getChildAt(i), sb, depth + 1);
            }
        }
    }

    // ===== LIFECYCLE HELPERS =====
    private static void registerTrimMemoryCallbackOnce(Context context) {
        if (context == null || !TRIM_CALLBACK_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            TRIM_CALLBACK_REGISTERED.set(false);
            return;
        }
        try {
            app.registerComponentCallbacks(new ComponentCallbacks2() {
                @Override
                public void onTrimMemory(int level) {
                    TinyAsrEngine.getInstance().onTrimMemory(level);
                }

                @Override
                public void onConfigurationChanged(Configuration newConfig) {
                }

                @Override
                public void onLowMemory() {
                    TinyAsrEngine.getInstance().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL);
                }
            });
        } catch (Throwable throwable) {
            TRIM_CALLBACK_REGISTERED.set(false);
            Log.w(TAG, "Failed registering TinyASR trimMemory callback", throwable);
        }
    }

    private static void scheduleInitialAssetExtraction(Context context) {
        if (context == null || !INITIAL_EXTRACT_SCHEDULED.compareAndSet(false, true)) {
            return;
        }
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        PREPARE_EXECUTOR.execute(() -> {
            TinyAsrModelStorage.ensureBundledAssetsExtracted(app);
            TinyAsrNative.ensureLoaded();
        });
    }

    private static boolean hasRecordAudioPermission(Context context) {
        return context != null
                && (Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED);
    }

    private static void openTinyAsrSettings(Context context) {
        if (context == null) {
            return;
        }
        try {
            Intent intent = new Intent(context, GboardPatchesSettingsActivity.class);
            intent.setAction(GboardPatchesSettingsActivity.ACTION_TINYASR);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable throwable) {
            Log.w(TAG, "Unable to launch PixelBoard TinyASR settings", throwable);
        }
    }
}
