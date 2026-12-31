/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Process-wide singleton download manager for TinyASR language models and TinyLID.
 *
 * <p>Decouples download lifecycle from {@link TinyAsrSettingsFeature} instances so
 * downloads continue uninterrupted when the user leaves Settings, preserve HTTP Range
 * {@code .part} files on pause/network drop for instant resume, and throttle UI state
 * callbacks to prevent Settings screen thrashing.</p>
 */
public final class TinyAsrDownloadManager {
    // ===== CONFIGURATION =====
    private static final long PROGRESS_THROTTLE_MS = 300L;
    private static final int PROGRESS_MIN_PERCENT_DELTA = 2;

    // ===== TYPES =====
    public enum Status {
        IDLE,
        DOWNLOADING,
        PAUSED,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    public static final class DownloadState {
        public final Status status;
        public final String assetKey;      // e.g. "en-ru-uk.tzf" or "tinylid.bin"
        public final String gzFileName;    // e.g. "en-ru-uk.tzf.gz" or "tinylid.bin.gz"
        public final String displayName;
        public final boolean isTinyLid;
        public final int percent;
        public final long downloadedBytes;
        public final long totalBytes;
        public final String detail;
        public final String errorMessage;

        public DownloadState(
                Status status,
                String assetKey,
                String gzFileName,
                String displayName,
                boolean isTinyLid,
                int percent,
                long downloadedBytes,
                long totalBytes,
                String detail,
                String errorMessage) {
            this.status = status;
            this.assetKey = assetKey;
            this.gzFileName = gzFileName;
            this.displayName = displayName;
            this.isTinyLid = isTinyLid;
            this.percent = percent;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
            this.detail = detail != null ? detail : "";
            this.errorMessage = errorMessage != null ? errorMessage : "";
        }

        public static DownloadState idle() {
            return new DownloadState(Status.IDLE, "", "", "", false, -1, 0L, 0L, "", "");
        }

        public boolean isActive() {
            return status == Status.DOWNLOADING;
        }

        public boolean isResumable() {
            return (status == Status.PAUSED || status == Status.FAILED)
                    && assetKey != null && !assetKey.isEmpty();
        }
    }

    public interface Listener {
        void onDownloadStateChanged(DownloadState state);
    }

    // ===== SINGLETON STATE =====
    private static final TinyAsrDownloadManager INSTANCE = new TinyAsrDownloadManager();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PixelBoard-TinyASR-Download");
        t.setDaemon(true);
        return t;
    });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Object stateLock = new Object();

    private volatile DownloadState currentState = DownloadState.idle();
    private volatile TinyAsrModelStorage.DownloadControl activeControl;
    private volatile long lastNotifyUptimeMs;
    private volatile int lastNotifiedPercent = -1;

    private TinyAsrDownloadManager() {
    }

    public static TinyAsrDownloadManager getInstance() {
        return INSTANCE;
    }

    /** Resets singleton state (intended for JVM unit tests). */
    static void resetForTesting() {
        INSTANCE.cancelSyncForTesting();
    }

    private void cancelSyncForTesting() {
        TinyAsrModelStorage.DownloadControl ctrl = activeControl;
        if (ctrl != null) {
            ctrl.cancelled.set(true);
        }
        activeControl = null;
        currentState = DownloadState.idle();
        listeners.clear();
        lastNotifyUptimeMs = 0L;
        lastNotifiedPercent = -1;
    }

    public DownloadState getState() {
        return currentState;
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /**
     * Checks disk for an interrupted/paused {@code .part} file when the manager is
     * currently idle so the user can resume it even after an app restart.
     */
    public void syncResumableFromDisk(Context context) {
        if (context == null) {
            return;
        }
        synchronized (stateLock) {
            if (currentState.status != Status.IDLE) {
                return;
            }
        }
        List<TinyAsrModelStorage.ResumablePartial> partials =
                TinyAsrModelStorage.findResumablePartials(context);
        if (partials.isEmpty()) {
            return;
        }
        TinyAsrModelStorage.ResumablePartial first = partials.get(0);
        boolean isLid = TinyAsrModelCatalog.TINYLID_GZ_NAME.equalsIgnoreCase(first.gzFileName);
        String assetKey;
        String displayName;
        if (isLid) {
            assetKey = TinyAsrModelCatalog.TINYLID_FILE_NAME;
            displayName = "TinyLID";
        } else {
            String tzfName = first.gzFileName.endsWith(".gz")
                    ? first.gzFileName.substring(0, first.gzFileName.length() - 3)
                    : first.gzFileName;
            TinyAsrModelCatalog.ModelSpec spec = TinyAsrModelCatalog.findByFileName(tzfName);
            if (spec == null) {
                return;
            }
            assetKey = spec.fileName;
            displayName = spec.displayName;
        }
        publishState(new DownloadState(
                Status.PAUSED,
                assetKey,
                first.gzFileName,
                displayName,
                isLid,
                first.percent(),
                first.downloadedBytes,
                first.totalBytes,
                "",
                ""), true);
    }

    // ===== ACTIONS =====
    public boolean startCatalogDownload(Context context, TinyAsrModelCatalog.ModelSpec spec) {
        if (context == null || spec == null) {
            return false;
        }
        return startTask(context, spec.fileName, spec.gzFileName(), spec.displayName, false, spec);
    }

    public boolean startTinyLidDownload(Context context) {
        if (context == null) {
            return false;
        }
        return startTask(
                context,
                TinyAsrModelCatalog.TINYLID_FILE_NAME,
                TinyAsrModelCatalog.TINYLID_GZ_NAME,
                "TinyLID",
                true,
                null);
    }

    public boolean resume(Context context) {
        if (context == null) {
            return false;
        }
        DownloadState snap = currentState;
        if (!snap.isResumable()) {
            return false;
        }
        if (snap.isTinyLid) {
            return startTinyLidDownload(context);
        }
        TinyAsrModelCatalog.ModelSpec spec = TinyAsrModelCatalog.findByFileName(snap.assetKey);
        return spec != null && startCatalogDownload(context, spec);
    }

    public void pause() {
        TinyAsrModelStorage.DownloadControl ctrl = activeControl;
        if (ctrl != null) {
            ctrl.paused.set(true);
        }
    }

    public void cancel(Context context) {
        DownloadState snap = currentState;
        TinyAsrModelStorage.DownloadControl ctrl = activeControl;
        if (ctrl != null) {
            ctrl.cancelled.set(true);
            return;
        }
        // If already paused or failed, delete the .part file immediately and reset to IDLE.
        if (context != null && snap.gzFileName != null && !snap.gzFileName.isEmpty()) {
            TinyAsrModelStorage.deletePartialFiles(context, snap.gzFileName);
        }
        publishState(DownloadState.idle(), true);
    }

    public void clearTerminalStatus() {
        synchronized (stateLock) {
            if (currentState.status == Status.COMPLETED
                    || currentState.status == Status.CANCELLED) {
                currentState = DownloadState.idle();
            }
        }
    }

    // ===== INTERNAL EXECUTION =====
    private boolean startTask(
            Context context,
            String assetKey,
            String gzFileName,
            String displayName,
            boolean isTinyLid,
            TinyAsrModelCatalog.ModelSpec spec) {
        final TinyAsrModelStorage.DownloadControl control;
        synchronized (stateLock) {
            if (currentState.isActive()) {
                return false;
            }
            control = new TinyAsrModelStorage.DownloadControl();
            activeControl = control;
            lastNotifiedPercent = -1;
            lastNotifyUptimeMs = 0L;
        }

        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;

        publishState(new DownloadState(
                Status.DOWNLOADING,
                assetKey,
                gzFileName,
                displayName,
                isTinyLid,
                0,
                0L,
                0L,
                "",
                ""), true);

        executor.execute(() -> {
            TinyAsrModelStorage.ProgressListener progress = (pct, downloaded, total, statusText) -> {
                DownloadState next = new DownloadState(
                        Status.DOWNLOADING,
                        assetKey,
                        gzFileName,
                        displayName,
                        isTinyLid,
                        pct,
                        downloaded,
                        total,
                        statusText,
                        "");
                publishState(next, pct >= 88);
            };

            try {
                if (isTinyLid) {
                    TinyAsrModelStorage.downloadTinyLidModel(appContext, progress, control);
                } else {
                    TinyAsrModelStorage.downloadCatalogModel(appContext, spec, progress, control);
                }
                synchronized (stateLock) {
                    activeControl = null;
                }
                publishState(new DownloadState(
                        Status.COMPLETED,
                        assetKey,
                        gzFileName,
                        displayName,
                        isTinyLid,
                        100,
                        currentState.totalBytes,
                        currentState.totalBytes,
                        "Done",
                        ""), true);
            } catch (TinyAsrModelStorage.DownloadPausedException paused) {
                synchronized (stateLock) {
                    activeControl = null;
                }
                DownloadState prev = currentState;
                publishState(new DownloadState(
                        Status.PAUSED,
                        assetKey,
                        gzFileName,
                        displayName,
                        isTinyLid,
                        Math.max(0, prev.percent),
                        prev.downloadedBytes,
                        prev.totalBytes,
                        prev.detail,
                        ""), true);
            } catch (TinyAsrModelStorage.DownloadCancelledException cancelled) {
                synchronized (stateLock) {
                    activeControl = null;
                }
                publishState(new DownloadState(
                        Status.CANCELLED,
                        assetKey,
                        gzFileName,
                        displayName,
                        isTinyLid,
                        -1,
                        0L,
                        0L,
                        "",
                        ""), true);
            } catch (Throwable err) {
                synchronized (stateLock) {
                    activeControl = null;
                }
                DownloadState prev = currentState;
                String msg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                publishState(new DownloadState(
                        Status.FAILED,
                        assetKey,
                        gzFileName,
                        displayName,
                        isTinyLid,
                        Math.max(0, prev.percent),
                        prev.downloadedBytes,
                        prev.totalBytes,
                        prev.detail,
                        msg), true);
            }
        });
        return true;
    }

    private void publishState(DownloadState next, boolean force) {
        currentState = next;
        long now = SystemClock.uptimeMillis();
        if (!force
                && next.status == Status.DOWNLOADING
                && (now - lastNotifyUptimeMs) < PROGRESS_THROTTLE_MS
                && Math.abs(next.percent - lastNotifiedPercent) < PROGRESS_MIN_PERCENT_DELTA) {
            return;
        }
        lastNotifyUptimeMs = now;
        lastNotifiedPercent = next.percent;

        if (listeners.isEmpty()) {
            return;
        }
        Runnable dispatch = () -> {
            for (Listener l : listeners) {
                try {
                    l.onDownloadStateChanged(next);
                } catch (Throwable ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch.run();
        } else {
            mainHandler.post(dispatch);
        }
    }
}
