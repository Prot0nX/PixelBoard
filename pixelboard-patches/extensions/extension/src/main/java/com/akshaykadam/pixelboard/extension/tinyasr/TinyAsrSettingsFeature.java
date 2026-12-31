/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsContract;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PixelBoard Advanced Settings screen for TinyASR offline speech-to-text:
 * voice engine switching, smart Gboard/Rambler fallback, language selection,
 * decoding & silence parameters, 75-language model downloader, local model
 * import, and live self-diagnostics.
 */
public final class TinyAsrSettingsFeature implements GboardPatchesSettingsContract.Feature {
    // ===== STATE =====
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private final String entryTitle;
    private final String entrySummary;
    private final String headerBadge;
    private final String headerSummary;

    private volatile String activeDownloadLabel;
    private volatile int activeDownloadPercent = -1;
    private volatile AtomicBoolean activeDownloadCancel;
    private volatile String lastHealthStatus;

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
        String mirror = TinyAsrSettings.getCustomMirrorUrl(context);
        boolean micPerm = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        List<TinyAsrModelStorage.InstalledModel> installed =
                TinyAsrModelStorage.listInstalledModels(context);

        List<GboardPatchesSettingsContract.Section> sections = new ArrayList<>();

        // Section 1: Engine & Trigger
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
                TinyAsrSettings.LANG_AUTO.equals(prefLang)
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_auto)
                        : TinyAsrModelCatalog.displayNameForLanguage(prefLang),
                tinyAsrSelected,
                () -> showLanguageDialog(host, context, installed, prefLang)));

        sections.add(new GboardPatchesSettingsContract.Section(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_section_engine),
                engineRows));

        // Section 2: Dictation Quality & Behavior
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

        // Section 3: Offline Models (75 Languages)
        List<GboardPatchesSettingsContract.Row> modelRows = new ArrayList<>();
        if (activeDownloadLabel != null) {
            String dlSummary = activeDownloadPercent >= 0
                    ? activeDownloadLabel + " (" + activeDownloadPercent + "%)"
                    : activeDownloadLabel;
            modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                    GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_in_progress),
                    dlSummary,
                    true,
                    () -> {
                        AtomicBoolean cancel = activeDownloadCancel;
                        if (cancel != null) {
                            cancel.set(true);
                        }
                    }));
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

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_summary),
                activeDownloadLabel == null,
                () -> showDownloadCatalogDialog(host, context)));

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_title),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_summary),
                activeDownloadLabel == null,
                () -> startLocalImport(host, context)));

        modelRows.add(new GboardPatchesSettingsContract.CommandRow(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mirror_title),
                mirror.isEmpty()
                        ? GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_mirror_default)
                        : mirror,
                true,
                () -> showMirrorDialog(host, context, mirror)));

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
            String current) {
        List<String> labels = new ArrayList<>();
        List<String> values = new ArrayList<>();
        labels.add(GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_language_auto));
        values.add(TinyAsrSettings.LANG_AUTO);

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

    private void showDownloadCatalogDialog(
            GboardPatchesSettingsContract.FeatureHost host, Context context) {
        List<TinyAsrModelCatalog.ModelSpec> all = TinyAsrModelCatalog.allModels();
        List<String> labels = new ArrayList<>(all.size());
        List<String> values = new ArrayList<>(all.size());
        for (TinyAsrModelCatalog.ModelSpec spec : all) {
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
                        startModelDownload(host, context, spec);
                    }
                });
    }

    private void startModelDownload(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            TinyAsrModelCatalog.ModelSpec spec) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        activeDownloadCancel = cancelled;
        activeDownloadLabel = spec.displayName;
        activeDownloadPercent = 0;
        refreshSafely(host);

        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        IO_EXECUTOR.execute(() -> {
            try {
                TinyAsrModelStorage.downloadCatalogModel(
                        appContext,
                        spec,
                        (pct, status) -> {
                            activeDownloadPercent = pct;
                            activeDownloadLabel = spec.displayName + " — " + status;
                            MAIN_HANDLER.post(() -> refreshSafely(host));
                        },
                        cancelled);
                MAIN_HANDLER.post(() -> {
                    activeDownloadLabel = null;
                    activeDownloadPercent = -1;
                    activeDownloadCancel = null;
                    GboardPatchesSettingsContract.showMessage(
                            host,
                            GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_done)
                                    + ": " + spec.displayName);
                    refreshSafely(host);
                });
            } catch (Throwable err) {
                MAIN_HANDLER.post(() -> {
                    activeDownloadLabel = null;
                    activeDownloadPercent = -1;
                    activeDownloadCancel = null;
                    GboardPatchesSettingsContract.showMessage(
                            host,
                            GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_download_failed)
                                    + ": " + err.getMessage());
                    refreshSafely(host);
                });
            }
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
        activeDownloadLabel = displayName != null ? displayName : "Importing...";
        activeDownloadPercent = 5;
        refreshSafely(host);

        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        IO_EXECUTOR.execute(() -> {
            try {
                TinyAsrModelStorage.InstalledModel model = TinyAsrModelStorage.importLocalModel(
                        appContext,
                        uri,
                        displayName,
                        (pct, status) -> {
                            activeDownloadPercent = pct;
                            MAIN_HANDLER.post(() -> refreshSafely(host));
                        });
                MAIN_HANDLER.post(() -> {
                    activeDownloadLabel = null;
                    activeDownloadPercent = -1;
                    GboardPatchesSettingsContract.showMessage(
                            host,
                            GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_import_done)
                                    + ": " + model.fileName);
                    refreshSafely(host);
                });
            } catch (Throwable err) {
                MAIN_HANDLER.post(() -> {
                    activeDownloadLabel = null;
                    activeDownloadPercent = -1;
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
