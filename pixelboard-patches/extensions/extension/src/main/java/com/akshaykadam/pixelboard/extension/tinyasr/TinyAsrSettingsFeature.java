/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsContract;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * PixelBoard Advanced Settings screen for TinyASR offline speech-to-text:
 * voice engine switching, smart Gboard/Rambler fallback, keyboard & TinyLID
 * language selection, decoding/silence/audio pipeline controls, custom context
 * vocabulary, persistent resumable 75-language downloader with search, offline
 * bundled Persian restore, local model import, storage cleanup, and diagnostics.
 */
public final class TinyAsrSettingsFeature implements GboardPatchesSettingsContract.Feature {
    // ===== STATE =====
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PixelBoard-TinyASR-SettingsIO");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private final String entryTitle;
    private final String entrySummary;
    private final String headerBadge;
    private final String headerSummary;

    private volatile WeakReference<GboardPatchesSettingsContract.FeatureHost> visibleHostRef =
            new WeakReference<>(null);
    private volatile String activeImportLabel;
    private volatile int activeImportPercent = -1;
    private volatile String lastHealthStatus;
    private volatile TinyAsrDownloadManager.Status lastToastStatus = TinyAsrDownloadManager.Status.IDLE;

    private final TinyAsrDownloadManager.Listener downloadListener = this::onDownloadStateChanged;

    public TinyAsrSettingsFeature(Context context) {
        this.entryTitle = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_title);
        this.entrySummary = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_summary);
        this.headerBadge = GboardSettingsText.get(context, R.string.gboard_patches_header_badge);
        this.headerSummary = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_header_summary);
    }

    @Override
    public String getEntryTitle() {
        return entryTitle;
    }

    @Override
    public String getEntrySummary() {
        return entrySummary;
    }

    @Override
    public boolean isAvailable(Context context) {
        return true;
    }

    @Override
    public void onVisible(GboardPatchesSettingsContract.FeatureHost host) {
        visibleHostRef = new WeakReference<>(host);
        TinyAsrDownloadManager manager = TinyAsrDownloadManager.getInstance();
        manager.addListener(downloadListener);
        if (host != null && host.getContext() != null) {
            Context app = host.getContext().getApplicationContext() != null
                    ? host.getContext().getApplicationContext() : host.getContext();
            IO_EXECUTOR.execute(() -> {
                manager.syncResumableFromDisk(app);
                MAIN_HANDLER.post(() -> refreshSafely(host));
            });
        }
    }

    @Override
    public void onHidden(GboardPatchesSettingsContract.FeatureHost host) {
        TinyAsrDownloadManager.getInstance().removeListener(downloadListener);
        visibleHostRef = new WeakReference<>(null);
    }

    private void onDownloadStateChanged(TinyAsrDownloadManager.DownloadState state) {
        GboardPatchesSettingsContract.FeatureHost host = visibleHostRef.get();
        if (host == null || host.getContext() == null) {
            return;
        }
        Context context = host.getContext();
        if (state.status == TinyAsrDownloadManager.Status.COMPLETED
                && lastToastStatus != TinyAsrDownloadManager.Status.COMPLETED) {
            lastToastStatus = state.status;
            GboardPatchesSettingsContract.showMessage(
                    host,
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_done)
                            + ": " + state.displayName);
            TinyAsrDownloadManager.getInstance().clearTerminalStatus();
        } else if (state.status == TinyAsrDownloadManager.Status.FAILED
                && lastToastStatus != TinyAsrDownloadManager.Status.FAILED) {
            lastToastStatus = state.status;
            GboardPatchesSettingsContract.showMessage(
                    host,
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_failed)
                            + ": " + state.errorMessage);
        } else if (state.status == TinyAsrDownloadManager.Status.DOWNLOADING
                || state.status == TinyAsrDownloadManager.Status.PAUSED
                || state.status == TinyAsrDownloadManager.Status.IDLE) {
            lastToastStatus = state.status;
        }
        refreshSafely(host);
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        if (host == null || host.getContext() == null) {
            return new GboardPatchesSettingsContract.Screen(
                    getEntryTitle(), headerBadge, getEntryTitle(), "", Collections.emptyList());
        }
        Context context = host.getContext();
        boolean tinyAsrSelected = TinyAsrSettings.isTinyAsrEngineSelected(context);
        boolean fallbackEnabled = TinyAsrSettings.isFallbackToGboardEnabled(context);
        String prefLang = TinyAsrSettings.getPreferredLanguage(context);
        int beam = TinyAsrSettings.getBeamWidth(context);
        int silenceSec = TinyAsrSettings.getSilenceTimeoutSec(context);
        boolean paraEnabled = TinyAsrSettings.isParagraphingEnabled(context);
        boolean lowCpu = TinyAsrSettings.isLowCpuModeEnabled(context);
        String audioFocusMode = TinyAsrSettings.getAudioFocusMode(context);
        boolean noiseSuppression = TinyAsrSettings.isNoiseSuppressionEnabled(context);
        String customVocab = TinyAsrSettings.getCustomVocabulary(context);
        String mirror = TinyAsrSettings.getCustomMirrorUrl(context);
        boolean micPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        List<TinyAsrModelStorage.InstalledModel> installed =
                TinyAsrModelStorage.listInstalledModels(context);
        boolean tinyLidInstalled = TinyAsrModelStorage.isTinyLidInstalled(context);
        TinyAsrDownloadManager.DownloadState dlState = TinyAsrDownloadManager.getInstance().getState();
        TinyAsrModelStorage.StorageUsage storageUsage = TinyAsrModelStorage.calculateStorageUsage(context);

        List<GboardPatchesSettingsContract.Section> sections = new ArrayList<>();

        // Section 1: Engine & Language
        List<GboardPatchesSettingsContract.Row> engineRows = new ArrayList<>();
        engineRows.add(new GboardPatchesSettingsContract.SelectorRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_summary),
                tinyAsrSelected
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_tinyasr)
                        : GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_gboard),
                true,
                () -> showEngineDialog(host, context)));

        engineRows.add(new GboardPatchesSettingsContract.ToggleRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_fallback_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_fallback_summary),
                tinyAsrSelected,
                fallbackEnabled,
                value -> {
                    TinyAsrSettings.setFallbackToGboardEnabled(context, value);
                    refreshSafely(host);
                }));

        engineRows.add(new GboardPatchesSettingsContract.SelectorRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_summary),
                formatPreferredLanguage(context, prefLang),
                tinyAsrSelected,
                () -> showLanguageDialog(host, context, installed, prefLang, tinyLidInstalled)));

        sections.add(new GboardPatchesSettingsContract.Section(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_section_engine),
                engineRows));

        // Section 2: Dictation Quality, Context & Audio Pipeline
        List<GboardPatchesSettingsContract.Row> qualityRows = new ArrayList<>();
        qualityRows.add(new GboardPatchesSettingsContract.SelectorRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_summary),
                beam == TinyAsrSettings.BEAM_FAST
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_fast)
                        : GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_accurate),
                true,
                () -> showBeamDialog(host, context, beam)));

        qualityRows.add(new GboardPatchesSettingsContract.SelectorRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_silence_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_silence_summary),
                formatSilenceValue(context, silenceSec),
                true,
                () -> showSilenceTimeoutDialog(host, context, silenceSec)));

        qualityRows.add(new GboardPatchesSettingsContract.ToggleRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_para_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_para_summary),
                true,
                paraEnabled,
                value -> {
                    TinyAsrSettings.setParagraphingEnabled(context, value);
                    TinyAsrEngine.getInstance().invalidateCachedModel();
                    refreshSafely(host);
                }));

        qualityRows.add(new GboardPatchesSettingsContract.SelectorRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_summary),
                formatAudioFocusLabel(context, audioFocusMode),
                true,
                () -> showAudioFocusDialog(host, context, audioFocusMode)));

        qualityRows.add(new GboardPatchesSettingsContract.ToggleRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_noise_suppression_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_noise_suppression_summary),
                true,
                noiseSuppression,
                value -> {
                    TinyAsrSettings.setNoiseSuppressionEnabled(context, value);
                    refreshSafely(host);
                }));

        qualityRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_vocab_title),
                customVocab.isEmpty()
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_vocab_empty)
                        : truncatePreview(customVocab, 96),
                true,
                () -> showCustomVocabularyDialog(host, context, customVocab)));

        qualityRows.add(new GboardPatchesSettingsContract.ToggleRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_low_cpu_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_low_cpu_summary),
                true,
                lowCpu,
                value -> {
                    TinyAsrSettings.setLowCpuModeEnabled(context, value);
                    refreshSafely(host);
                }));

        sections.add(new GboardPatchesSettingsContract.Section(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_section_quality),
                qualityRows));

        // Section 3: Offline Models, Persistent Resumable Downloader & Storage
        List<GboardPatchesSettingsContract.Row> modelRows = new ArrayList<>();
        boolean busyTransfer = dlState.isActive() || activeImportLabel != null;

        if (dlState.isActive()) {
            String dlSummary = formatDownloadSummary(dlState);
            modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_pause_title),
                    dlSummary,
                    true,
                    () -> TinyAsrDownloadManager.getInstance().pause()));
            modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_cancel_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_cancel_summary),
                    true,
                    () -> TinyAsrDownloadManager.getInstance().cancel(context)));
        } else if (dlState.isResumable()) {
            String title = dlState.status == TinyAsrDownloadManager.Status.FAILED
                    ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_failed_resume_title)
                    : GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_paused_title);
            String summary = formatDownloadSummary(dlState);
            if (!dlState.errorMessage.isEmpty()) {
                summary = summary + " — " + dlState.errorMessage;
            }
            modelRows.add(new GboardPatchesSettingsContract.PrimaryCommandRow(
                    title,
                    summary,
                    true,
                    () -> TinyAsrDownloadManager.getInstance().resume(context)));
            modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_cancel_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_cancel_summary),
                    true,
                    () -> {
                        TinyAsrDownloadManager.getInstance().cancel(context);
                        refreshSafely(host);
                    }));
        } else if (activeImportLabel != null) {
            String impSummary = activeImportPercent >= 0
                    ? activeImportLabel + " (" + activeImportPercent + "%)"
                    : activeImportLabel;
            modelRows.add(new GboardPatchesSettingsContract.DetailRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_title),
                    impSummary,
                    true));
        }

        if (installed.isEmpty()) {
            modelRows.add(new GboardPatchesSettingsContract.DetailRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_no_models_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_no_models_summary),
                    true));
        } else {
            for (TinyAsrModelStorage.InstalledModel m : installed) {
                String tag = m.bundled
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_badge_bundled)
                        : (m.imported
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_badge_imported)
                        : GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_badge_downloaded));
                String sizeMb = String.format(Locale.US, "%.1f MB", m.sizeBytes / (1024f * 1024f));
                String summary = String.join(", ", m.languages) + " • " + sizeMb + " • " + tag;
                modelRows.add(new GboardPatchesSettingsContract.DangerRow(
                        m.displayName,
                        summary,
                        true,
                        () -> deleteInstalledModel(host, context, m),
                        GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_delete_confirm_title),
                        GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_delete_confirm_message)));
            }
        }

        // Offline restore row when bundled Persian asset exists in Full APK but was deleted from storage.
        if (!TinyAsrModelStorage.isModelInstalled(context, TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE)
                && TinyAsrModelStorage.hasBundledModelAsset(context, TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE)) {
            modelRows.add(new GboardPatchesSettingsContract.PrimaryCommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_restore_persian_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_restore_persian_summary),
                    !busyTransfer,
                    () -> restoreBundledPersianOffline(host, context)));
        }

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_search_download_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_summary),
                !busyTransfer,
                () -> showSearchOrBrowseCatalogDialog(host, context)));

        if (tinyLidInstalled) {
            modelRows.add(new GboardPatchesSettingsContract.DangerRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_tinylid_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_tinylid_installed),
                    !busyTransfer,
                    () -> {
                        TinyAsrEngine.getInstance().invalidateCachedModel();
                        TinyAsrModelStorage.deleteTinyLidModel(context);
                        if (TinyAsrSettings.isAudioLanguageAutoDetectEnabled(context)) {
                            TinyAsrSettings.setPreferredLanguage(context, TinyAsrSettings.LANG_AUTO);
                        }
                        refreshSafely(host);
                    },
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_delete_confirm_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_delete_confirm_message)));
        } else {
            modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_tinylid_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_tinylid_not_installed),
                    !busyTransfer,
                    () -> TinyAsrDownloadManager.getInstance().startTinyLidDownload(context)));
        }

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_summary),
                !busyTransfer,
                () -> startLocalImport(host, context)));

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mirror_title),
                mirror.isEmpty()
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mirror_default)
                        : mirror,
                true,
                () -> showMirrorDialog(host, context, mirror)));

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_storage_title),
                formatStorageSummary(storageUsage),
                !busyTransfer,
                () -> cleanupTempStorage(host, context)));

        sections.add(new GboardPatchesSettingsContract.Section(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_section_models),
                modelRows));

        // Section 4: Permissions & Diagnostics
        List<GboardPatchesSettingsContract.Row> diagRows = new ArrayList<>();
        if (!micPerm) {
            diagRows.add(new GboardPatchesSettingsContract.PrimaryCommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_grant_mic_title),
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_grant_mic_summary),
                    true,
                    () -> GboardPatchesSettingsContract.requestRuntimePermission(
                            host,
                            Manifest.permission.RECORD_AUDIO,
                            granted -> {
                                GboardPatchesSettingsContract.showMessage(host, granted
                                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mic_granted)
                                        : GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mic_denied));
                                refreshSafely(host);
                            })));
        }

        diagRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_diagnostics_title),
                lastHealthStatus != null
                        ? lastHealthStatus
                        : GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_diagnostics_summary),
                true,
                () -> runDiagnostics(host, context)));

        sections.add(new GboardPatchesSettingsContract.Section(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_section_diagnostics),
                diagRows));

        return new GboardPatchesSettingsContract.Screen(
                getEntryTitle(),
                headerBadge,
                getEntryTitle(),
                headerSummary,
                Collections.emptyList(),
                sections,
                GboardPatchesSettingsContract.RefreshPolicy.none(),
                GboardPatchesSettingsContract.PanelStyle.FLAT);
    }

    // ===== DIALOGS & ACTIONS =====
    private void showEngineDialog(GboardPatchesSettingsContract.FeatureHost host, Context context) {
        String[] labels = {
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_tinyasr),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_gboard)
        };
        String[] values = {TinyAsrSettings.ENGINE_TINYASR, TinyAsrSettings.ENGINE_GBOARD};
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_engine_title),
                labels,
                values,
                TinyAsrSettings.getVoiceEngine(context),
                null,
                null,
                chosen -> {
                    TinyAsrSettings.setVoiceEngine(context, chosen);
                    refreshSafely(host);
                });
    }

    private void showLanguageDialog(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            List<TinyAsrModelStorage.InstalledModel> installed,
            String current,
            boolean tinyLidInstalled) {
        List<String> labels = new ArrayList<>();
        List<String> values = new ArrayList<>();
        labels.add(GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_auto));
        values.add(TinyAsrSettings.LANG_AUTO);

        String lidLabel = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_auto_audio);
        if (!tinyLidInstalled) {
            lidLabel = lidLabel + " (3.7 MB)";
        }
        labels.add(lidLabel);
        values.add(TinyAsrSettings.LANG_AUTO_AUDIO);

        for (TinyAsrModelStorage.InstalledModel m : installed) {
            for (String lang : m.languages) {
                if (!values.contains(lang)) {
                    labels.add(TinyAsrModelCatalog.displayNameForLanguage(lang) + " (" + lang + ")");
                    values.add(lang);
                }
            }
        }
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_title),
                labels.toArray(new String[0]),
                values.toArray(new String[0]),
                current,
                null,
                null,
                chosen -> {
                    TinyAsrSettings.setPreferredLanguage(context, chosen);
                    if (TinyAsrSettings.LANG_AUTO_AUDIO.equals(chosen)
                            && !TinyAsrModelStorage.isTinyLidInstalled(context)) {
                        TinyAsrDownloadManager.getInstance().startTinyLidDownload(context);
                    }
                    refreshSafely(host);
                });
    }

    private void showBeamDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context, int currentBeam) {
        String[] labels = {
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_accurate),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_fast)
        };
        String[] values = {
                String.valueOf(TinyAsrSettings.BEAM_ACCURATE),
                String.valueOf(TinyAsrSettings.BEAM_FAST)
        };
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_beam_title),
                labels,
                values,
                String.valueOf(currentBeam),
                null,
                null,
                chosen -> {
                    int parsed = String.valueOf(TinyAsrSettings.BEAM_FAST).equals(chosen)
                            ? TinyAsrSettings.BEAM_FAST : TinyAsrSettings.BEAM_ACCURATE;
                    TinyAsrSettings.setBeamWidth(context, parsed);
                    refreshSafely(host);
                });
    }

    private void showSilenceTimeoutDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context, int currentSec) {
        String[] labels = {
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_silence_manual),
                "5s", "8s", "15s", "30s"
        };
        String[] values = {"0", "5", "8", "15", "30"};
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_silence_title),
                labels,
                values,
                String.valueOf(currentSec),
                null,
                null,
                chosen -> {
                    try {
                        TinyAsrSettings.setSilenceTimeoutSec(context, Integer.parseInt(chosen));
                    } catch (NumberFormatException ignored) {
                    }
                    refreshSafely(host);
                });
    }

    private void showAudioFocusDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context, String currentMode) {
        String[] labels = {
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_duck),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_pause),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_off)
        };
        String[] values = {
                TinyAsrSettings.AUDIO_FOCUS_DUCK,
                TinyAsrSettings.AUDIO_FOCUS_PAUSE,
                TinyAsrSettings.AUDIO_FOCUS_OFF
        };
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_title),
                labels,
                values,
                currentMode,
                null,
                null,
                chosen -> {
                    TinyAsrSettings.setAudioFocusMode(context, chosen);
                    refreshSafely(host);
                });
    }

    private void showCustomVocabularyDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context, String current) {
        GboardPatchesSettingsContract.showTextInputDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_vocab_title),
                "PixelBoard, TinyASR, ...",
                current,
                value -> {
                    TinyAsrSettings.setCustomVocabulary(context, value);
                    refreshSafely(host);
                });
    }

    private void showSearchOrBrowseCatalogDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context) {
        GboardPatchesSettingsContract.showTextInputDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_search_download_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_search_download_hint),
                "",
                query -> showDownloadCatalogDialog(host, context, query));
    }

    private void showDownloadCatalogDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context, String query) {
        List<TinyAsrModelCatalog.ModelSpec> filtered = TinyAsrModelCatalog.searchModels(query);
        if (filtered.isEmpty()) {
            GboardPatchesSettingsContract.showMessage(
                    host,
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_search_no_results));
            return;
        }
        List<String> labels = new ArrayList<>(filtered.size());
        List<String> values = new ArrayList<>(filtered.size());
        for (TinyAsrModelCatalog.ModelSpec spec : filtered) {
            boolean installed = TinyAsrModelStorage.isModelInstalled(context, spec.fileName);
            String suffix = String.format(Locale.US, " (%.1f MB%s)",
                    spec.downloadMb, installed ? " ✓" : "");
            labels.add(spec.displayName + suffix);
            values.add(spec.fileName);
        }
        GboardPatchesSettingsContract.showChoiceDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_title),
                labels.toArray(new String[0]),
                values.toArray(new String[0]),
                null,
                null,
                null,
                chosenFile -> {
                    TinyAsrModelCatalog.ModelSpec spec = TinyAsrModelCatalog.findByFileName(chosenFile);
                    if (spec != null) {
                        TinyAsrDownloadManager.getInstance().startCatalogDownload(context, spec);
                        refreshSafely(host);
                    }
                });
    }

    private void restoreBundledPersianOffline(
            GboardPatchesSettingsContract.FeatureHost host, Context context) {
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        IO_EXECUTOR.execute(() -> {
            boolean ok = TinyAsrModelStorage.restoreBundledDefaultModel(app);
            MAIN_HANDLER.post(() -> {
                if (ok) {
                    GboardPatchesSettingsContract.showMessage(
                            host,
                            GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_restore_persian_done));
                }
                refreshSafely(host);
            });
        });
    }

    private void cleanupTempStorage(GboardPatchesSettingsContract.FeatureHost host, Context context) {
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        IO_EXECUTOR.execute(() -> {
            long freed = TinyAsrModelStorage.cleanupTemporaryFiles(app);
            TinyAsrDownloadManager.getInstance().clearTerminalStatus();
            MAIN_HANDLER.post(() -> {
                String msg = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_storage_cleaned)
                        + String.format(Locale.US, " (%.1f MB)", freed / (1024f * 1024f));
                GboardPatchesSettingsContract.showMessage(host, msg);
                refreshSafely(host);
            });
        });
    }

    private void startLocalImport(GboardPatchesSettingsContract.FeatureHost host, Context context) {
        GboardPatchesSettingsContract.openDocumentUri(
                host,
                new String[]{"application/gzip", "application/octet-stream", "*/*"},
                (uri, displayName) -> importSelectedUri(host, context, uri, displayName));
    }

    private void importSelectedUri(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            Uri uri,
            String displayName) {
        if (uri == null) {
            return;
        }
        activeImportLabel = displayName != null ? displayName : "Importing...";
        activeImportPercent = 5;
        refreshSafely(host);

        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        IO_EXECUTOR.execute(() -> {
            try {
                TinyAsrModelStorage.InstalledModel model = TinyAsrModelStorage.importLocalModel(
                        appContext,
                        uri,
                        displayName,
                        (pct, downloaded, total, status) -> {
                            activeImportPercent = pct;
                            MAIN_HANDLER.post(() -> refreshSafely(host));
                        });
                MAIN_HANDLER.post(() -> {
                    activeImportLabel = null;
                    activeImportPercent = -1;
                    GboardPatchesSettingsContract.showMessage(
                            host,
                            GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_done)
                                    + ": " + model.fileName);
                    refreshSafely(host);
                });
            } catch (Throwable err) {
                MAIN_HANDLER.post(() -> {
                    activeImportLabel = null;
                    activeImportPercent = -1;
                    GboardPatchesSettingsContract.showMessage(
                            host,
                            GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_failed)
                                    + ": " + err.getMessage());
                    refreshSafely(host);
                });
            }
        });
    }

    private void deleteInstalledModel(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            TinyAsrModelStorage.InstalledModel model) {
        TinyAsrEngine.getInstance().invalidateCachedModel();
        TinyAsrModelStorage.deleteModel(context, model.fileName);
        refreshSafely(host);
    }

    private void showMirrorDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context, String current) {
        GboardPatchesSettingsContract.showTextInputDialog(
                host,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mirror_title),
                "https://mirror.example.com/tinyasr/models/",
                current,
                value -> {
                    if (TinyAsrSettings.setCustomMirrorUrl(context, value)) {
                        refreshSafely(host);
                    } else {
                        GboardPatchesSettingsContract.showMessage(
                                host,
                                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mirror_invalid));
                    }
                });
    }

    private void runDiagnostics(GboardPatchesSettingsContract.FeatureHost host, Context context) {
        lastHealthStatus = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_diagnostics_running);
        refreshSafely(host);
        TinyAsrEngine.getInstance().verifyHealthAsync(context, (ok, details) -> {
            lastHealthStatus = (ok ? "✓ " : "✗ ") + details;
            GboardPatchesSettingsContract.showMessage(host, lastHealthStatus);
            refreshSafely(host);
        });
    }

    // ===== FORMATTERS =====
    private static String formatPreferredLanguage(Context context, String prefLang) {
        if (TinyAsrSettings.LANG_AUTO.equals(prefLang)) {
            return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_auto);
        }
        if (TinyAsrSettings.LANG_AUTO_AUDIO.equals(prefLang)) {
            return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_auto_audio);
        }
        return TinyAsrModelCatalog.displayNameForLanguage(prefLang);
    }

    private static String formatAudioFocusLabel(Context context, String mode) {
        if (TinyAsrSettings.AUDIO_FOCUS_PAUSE.equals(mode)) {
            return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_pause);
        }
        if (TinyAsrSettings.AUDIO_FOCUS_OFF.equals(mode)) {
            return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_off);
        }
        return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_audio_focus_duck);
    }

    private static String formatDownloadSummary(TinyAsrDownloadManager.DownloadState state) {
        StringBuilder sb = new StringBuilder();
        sb.append(state.displayName);
        if (state.percent >= 0) {
            sb.append(" (").append(state.percent).append("%)");
        }
        if (state.detail != null && !state.detail.isEmpty()) {
            sb.append(" • ").append(state.detail);
        } else if (state.downloadedBytes > 0L && state.totalBytes > 0L) {
            sb.append(String.format(Locale.US, " • %.1f / %.1f MB",
                    state.downloadedBytes / (1024f * 1024f),
                    state.totalBytes / (1024f * 1024f)));
        }
        return sb.toString();
    }

    private static String formatStorageSummary(TinyAsrModelStorage.StorageUsage usage) {
        float totalMb = usage.totalBytes() / (1024f * 1024f);
        float modelsMb = usage.modelsBytes / (1024f * 1024f);
        float supportMb = usage.supportBytes / (1024f * 1024f);
        float tempMb = usage.tempBytes / (1024f * 1024f);
        return String.format(Locale.US,
                "%.1f MB (Models: %.1f MB • VAD/LID/Para: %.1f MB • Temp: %.1f MB)",
                totalMb, modelsMb, supportMb, tempMb);
    }

    private static String truncatePreview(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxLen) + "…";
    }

    private static String formatSilenceValue(Context context, int seconds) {
        if (seconds <= 0) {
            return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_silence_manual);
        }
        return seconds + "s";
    }

    private static void refreshSafely(GboardPatchesSettingsContract.FeatureHost host) {
        try {
            GboardPatchesSettingsContract.refresh(host);
        } catch (Throwable ignored) {
        }
    }
}
