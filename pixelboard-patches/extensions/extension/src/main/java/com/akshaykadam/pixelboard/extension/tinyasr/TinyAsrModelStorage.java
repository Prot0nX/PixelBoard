/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * Manages offline TinyASR model storage under {@code <filesDir>/tinyasr/}:
 * in-memory inventory caching (zero UI-thread disk I/O), atomic bundled asset
 * extraction & offline restore, resumable HTTP Range downloads with pinned
 * SHA-256 / Git-Blob-SHA-1 verification, local {@code .tzf}/{@code .tzf.gz}
 * imports, TinyLID model storage, and disk usage cleanup.
 */
public final class TinyAsrModelStorage {
    // ===== CONFIGURATION =====
    private static final String TAG = "PixelBoardTinyASR";
    private static final String STORAGE_DIR_NAME = "tinyasr";
    private static final String ASSET_PREFIX = "tinyasr/";
    private static final String BUNDLED_MARKER_FILE = ".bundled_manifest_v1";
    private static final String META_SUFFIX = ".meta.json";
    private static final String PART_SUFFIX = ".part";
    private static final String PART_META_SUFFIX = ".part.meta";
    private static final int IO_BUFFER_SIZE = 32 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final long MIN_TZF_BYTES = 1024 * 1024L;
    private static final long MIN_TINYLID_BYTES = 512 * 1024L;
    private static final long MAX_IMPORT_BYTES = 256L * 1024L * 1024L;

    // ===== TYPES =====
    public interface ProgressListener {
        void onProgress(int percent, long downloadedBytes, long totalBytes, String statusMessage);
    }

    public static final class DownloadControl {
        public final AtomicBoolean paused = new AtomicBoolean(false);
        public final AtomicBoolean cancelled = new AtomicBoolean(false);

        public boolean isStopped() {
            return paused.get() || cancelled.get();
        }
    }

    public static final class DownloadPausedException extends IOException {
        public DownloadPausedException() {
            super("Download paused");
        }
    }

    public static final class DownloadCancelledException extends IOException {
        public DownloadCancelledException() {
            super("Download cancelled");
        }
    }

    public static final class InstalledModel {
        public final File file;
        public final String fileName;
        public final String displayName;
        public final List<String> languages;
        public final long sizeBytes;
        public final boolean bundled;
        public final boolean imported;

        public InstalledModel(
                File file,
                String fileName,
                String displayName,
                List<String> languages,
                long sizeBytes,
                boolean bundled,
                boolean imported) {
            this.file = file;
            this.fileName = fileName;
            this.displayName = displayName;
            this.languages = Collections.unmodifiableList(new ArrayList<>(languages));
            this.sizeBytes = sizeBytes;
            this.bundled = bundled;
            this.imported = imported;
        }

        public String matchLanguageCode(String normalizedTag) {
            if (normalizedTag == null || normalizedTag.isEmpty()) {
                return null;
            }
            for (String lang : languages) {
                if (lang.equalsIgnoreCase(normalizedTag)) {
                    return lang;
                }
            }
            String base = TinyAsrModelCatalog.baseSubtag(normalizedTag);
            for (String lang : languages) {
                if (TinyAsrModelCatalog.baseSubtag(lang).equalsIgnoreCase(base)) {
                    return lang;
                }
            }
            return null;
        }
    }

    public static final class ResolvedModel {
        public final InstalledModel model;
        public final String exactLanguageCode;

        public ResolvedModel(InstalledModel model, String exactLanguageCode) {
            this.model = model;
            this.exactLanguageCode = exactLanguageCode;
        }
    }

    public static final class StorageUsage {
        public final long modelsBytes;
        public final long supportBytes;
        public final long tempBytes;
        public final int modelCount;
        public final int tempFileCount;

        public StorageUsage(
                long modelsBytes,
                long supportBytes,
                long tempBytes,
                int modelCount,
                int tempFileCount) {
            this.modelsBytes = modelsBytes;
            this.supportBytes = supportBytes;
            this.tempBytes = tempBytes;
            this.modelCount = modelCount;
            this.tempFileCount = tempFileCount;
        }

        public long totalBytes() {
            return modelsBytes + supportBytes + tempBytes;
        }
    }

    public static final class ResumablePartial {
        public final String gzFileName;
        public final long downloadedBytes;
        public final long totalBytes;

        public ResumablePartial(String gzFileName, long downloadedBytes, long totalBytes) {
            this.gzFileName = gzFileName;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
        }

        public int percent() {
            if (totalBytes <= 0L) {
                return 0;
            }
            return (int) Math.min(85L, (downloadedBytes * 85L) / totalBytes);
        }
    }

    // ===== STATE =====
    private static final Object EXTRACT_LOCK = new Object();
    private static final Set<String> ACTIVE_DOWNLOADS = ConcurrentHashMap.newKeySet();
    private static final Map<String, Boolean> BUNDLED_ASSET_CACHE = new ConcurrentHashMap<>();
    private static volatile List<InstalledModel> cachedInstalledModels;
    private static volatile boolean initialExtractionCompleted;

    private TinyAsrModelStorage() {
    }

    /** Clears in-memory caches (intended for unit test isolation). */
    static void resetCachesForTesting() {
        cachedInstalledModels = null;
        initialExtractionCompleted = false;
        BUNDLED_ASSET_CACHE.clear();
        ACTIVE_DOWNLOADS.clear();
    }

    // ===== DIRECTORY RESOLUTION =====
    public static File storageDir(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("Context required for TinyASR storage");
        }
        Context app = context.getApplicationContext();
        Context base = app != null ? app : context;
        File root = base.getFilesDir();
        if (root == null) {
            root = base.getCacheDir();
        }
        File dir = new File(root, STORAGE_DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static File vadFile(Context context) {
        return new File(storageDir(context), TinyAsrModelCatalog.VAD_FILE_NAME);
    }

    public static File paraFile(Context context) {
        return new File(storageDir(context), TinyAsrModelCatalog.PARA_FILE_NAME);
    }

    public static File tinyLidFile(Context context) {
        return new File(storageDir(context), TinyAsrModelCatalog.TINYLID_FILE_NAME);
    }

    public static boolean isTinyLidInstalled(Context context) {
        if (context == null) {
            return false;
        }
        File f = tinyLidFile(context);
        return f.isFile() && f.length() >= MIN_TINYLID_BYTES;
    }

    public static boolean isInitialExtractionCompleted() {
        return initialExtractionCompleted;
    }

    // ===== ASSET EXTRACTION & OFFLINE RESTORE =====
    /**
     * Ensures bundled assets ({@code silero_vad.onnx}, {@code tinypar.tpar}, and
     * default {@code fa.tzf} when present in Full builds) are extracted into
     * internal storage. Safe to call repeatedly from a background thread.
     */
    public static boolean ensureBundledAssetsExtracted(Context context) {
        if (context == null) {
            return false;
        }
        synchronized (EXTRACT_LOCK) {
            File dir = storageDir(context);
            File vad = new File(dir, TinyAsrModelCatalog.VAD_FILE_NAME);
            File para = new File(dir, TinyAsrModelCatalog.PARA_FILE_NAME);
            File defaultAsr = new File(dir, TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE);
            File marker = new File(dir, BUNDLED_MARKER_FILE);

            AssetManager assets = context.getAssets();
            if (assets == null) {
                refreshInstalledModelsCache(context);
                initialExtractionCompleted = true;
                return vad.isFile();
            }

            // Prime bundled asset availability cache off the UI thread.
            hasBundledModelAsset(context, TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE);

            String bundledManifestSignature = readAssetStringQuietly(assets, ASSET_PREFIX + "manifest.json");
            boolean alreadyExtracted = marker.isFile() && vad.isFile();
            if (alreadyExtracted && bundledManifestSignature != null) {
                String installedSig = readTextFileQuietly(marker);
                if (bundledManifestSignature.equals(installedSig)) {
                    refreshInstalledModelsCache(context);
                    initialExtractionCompleted = true;
                    return true;
                }
            } else if (alreadyExtracted) {
                refreshInstalledModelsCache(context);
                initialExtractionCompleted = true;
                return true;
            }

            boolean extractedAny = false;
            try {
                if (assetExists(assets, ASSET_PREFIX + TinyAsrModelCatalog.VAD_GZ_NAME)) {
                    extractGzipAssetAtomically(assets, ASSET_PREFIX + TinyAsrModelCatalog.VAD_GZ_NAME, vad, null);
                    extractedAny = true;
                }
                if (assetExists(assets, ASSET_PREFIX + TinyAsrModelCatalog.PARA_GZ_NAME)) {
                    extractGzipAssetAtomically(assets, ASSET_PREFIX + TinyAsrModelCatalog.PARA_GZ_NAME, para, "TPAR");
                    extractedAny = true;
                }
                String defaultGz = TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE + ".gz";
                if (assetExists(assets, ASSET_PREFIX + defaultGz)) {
                    if (!defaultAsr.isFile() || !marker.isFile()) {
                        extractGzipAssetAtomically(assets, ASSET_PREFIX + defaultGz, defaultAsr, "TZF");
                        writeModelMetadata(
                                dir,
                                TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE,
                                Collections.singletonList(TinyAsrModelCatalog.DEFAULT_BUNDLED_LANG_CODE),
                                true,
                                false);
                        extractedAny = true;
                    }
                }
                if (extractedAny && bundledManifestSignature != null) {
                    writeTextFileAtomically(marker, bundledManifestSignature);
                } else if (extractedAny && !marker.isFile()) {
                    writeTextFileAtomically(marker, "v1");
                }
            } catch (Throwable throwable) {
                Log.w(TAG, "Failed extracting bundled TinyASR assets", throwable);
            }
            refreshInstalledModelsCache(context);
            initialExtractionCompleted = true;
            return vad.isFile();
        }
    }

    /**
     * Re-extracts the bundled Persian v2 model (and VAD/tinypar if missing) directly
     * from APK assets without requiring internet access.
     */
    public static boolean restoreBundledDefaultModel(Context context) {
        if (context == null) {
            return false;
        }
        synchronized (EXTRACT_LOCK) {
            AssetManager assets = context.getAssets();
            if (assets == null) {
                return false;
            }
            String defaultGz = ASSET_PREFIX + TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE + ".gz";
            if (!assetExists(assets, defaultGz)) {
                return false;
            }
            File dir = storageDir(context);
            File vad = new File(dir, TinyAsrModelCatalog.VAD_FILE_NAME);
            File para = new File(dir, TinyAsrModelCatalog.PARA_FILE_NAME);
            File defaultAsr = new File(dir, TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE);
            try {
                if (!vad.isFile() && assetExists(assets, ASSET_PREFIX + TinyAsrModelCatalog.VAD_GZ_NAME)) {
                    extractGzipAssetAtomically(assets, ASSET_PREFIX + TinyAsrModelCatalog.VAD_GZ_NAME, vad, null);
                }
                if (!para.isFile() && assetExists(assets, ASSET_PREFIX + TinyAsrModelCatalog.PARA_GZ_NAME)) {
                    extractGzipAssetAtomically(assets, ASSET_PREFIX + TinyAsrModelCatalog.PARA_GZ_NAME, para, "TPAR");
                }
                extractGzipAssetAtomically(assets, defaultGz, defaultAsr, "TZF");
                writeModelMetadata(
                        dir,
                        TinyAsrModelCatalog.DEFAULT_BUNDLED_MODEL_FILE,
                        Collections.singletonList(TinyAsrModelCatalog.DEFAULT_BUNDLED_LANG_CODE),
                        true,
                        false);
                refreshInstalledModelsCache(context);
                return defaultAsr.isFile();
            } catch (Throwable throwable) {
                Log.w(TAG, "Failed restoring bundled default Persian model", throwable);
                return false;
            }
        }
    }

    // ===== INVENTORY & ZERO-IO CACHE =====
    /**
     * Returns the latest in-memory snapshot of installed models without touching disk.
     * Safe for hot UI-thread paths such as {@code SoftKeyboardView.dispatchTouchEvent}.
     */
    public static List<InstalledModel> listInstalledModelsCached(Context context) {
        List<InstalledModel> snapshot = cachedInstalledModels;
        if (snapshot != null) {
            return snapshot;
        }
        return Collections.emptyList();
    }

    public static boolean isInventoryCacheWarm() {
        return cachedInstalledModels != null;
    }

    public static List<InstalledModel> refreshInstalledModelsCache(Context context) {
        List<InstalledModel> fresh = scanInstalledModelsFromDisk(context);
        cachedInstalledModels = fresh;
        return fresh;
    }

    public static List<InstalledModel> listInstalledModels(Context context) {
        return refreshInstalledModelsCache(context);
    }

    private static List<InstalledModel> scanInstalledModelsFromDisk(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        File dir = storageDir(context);
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return Collections.emptyList();
        }
        Map<String, InstalledModel> byName = new LinkedHashMap<>();
        for (TinyAsrModelCatalog.ModelSpec spec : TinyAsrModelCatalog.allModels()) {
            File f = new File(dir, spec.fileName);
            if (f.isFile() && f.length() >= MIN_TZF_BYTES) {
                List<String> langs = readMetadataLanguages(dir, spec.fileName);
                if (langs.isEmpty()) {
                    langs = spec.languageCodes;
                }
                byName.put(spec.fileName, new InstalledModel(
                        f,
                        spec.fileName,
                        spec.displayName,
                        langs,
                        f.length(),
                        spec.bundledByDefault && hasBundledModelAsset(context, spec.fileName),
                        false));
            }
        }
        Arrays.sort(files);
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".tzf") || f.length() < MIN_TZF_BYTES) {
                continue;
            }
            if (byName.containsKey(f.getName())) {
                continue;
            }
            List<String> langs = readMetadataLanguages(dir, f.getName());
            if (langs.isEmpty()) {
                langs = inferLanguagesFromFileName(f.getName());
            }
            byName.put(f.getName(), new InstalledModel(
                    f,
                    f.getName(),
                    f.getName(),
                    langs,
                    f.length(),
                    false,
                    true));
        }
        return Collections.unmodifiableList(new ArrayList<>(byName.values()));
    }

    public static boolean isModelInstalled(Context context, String fileName) {
        String safe = sanitizeTzfFileName(fileName);
        if (safe == null || context == null) {
            return false;
        }
        File f = new File(storageDir(context), safe);
        return f.isFile() && f.length() >= MIN_TZF_BYTES;
    }

    public static ResolvedModel resolveInstalledModelForLanguage(Context context, String rawLanguageTag) {
        return resolveFromList(listInstalledModels(context), rawLanguageTag);
    }

    /** Zero-disk-I/O lookup using the in-memory snapshot cache. */
    public static ResolvedModel resolveInstalledModelForLanguageCached(Context context, String rawLanguageTag) {
        return resolveFromList(listInstalledModelsCached(context), rawLanguageTag);
    }

    static ResolvedModel resolveFromList(List<InstalledModel> installed, String rawLanguageTag) {
        String normalized = TinyAsrModelCatalog.normalizeLanguageCode(rawLanguageTag);
        if (normalized == null || installed == null || installed.isEmpty()) {
            return null;
        }
        for (InstalledModel model : installed) {
            for (String lang : model.languages) {
                if (lang.equalsIgnoreCase(normalized)) {
                    return new ResolvedModel(model, lang);
                }
            }
        }
        String base = TinyAsrModelCatalog.baseSubtag(normalized);
        for (InstalledModel model : installed) {
            for (String lang : model.languages) {
                if (TinyAsrModelCatalog.baseSubtag(lang).equalsIgnoreCase(base)) {
                    return new ResolvedModel(model, lang);
                }
            }
        }
        return null;
    }

    public static boolean hasBundledModelAsset(Context context, String fileName) {
        if (context == null || fileName == null) {
            return false;
        }
        Boolean cached = BUNDLED_ASSET_CACHE.get(fileName);
        if (cached != null) {
            return cached;
        }
        AssetManager assets = context.getAssets();
        boolean exists = assets != null && assetExists(assets, ASSET_PREFIX + fileName + ".gz");
        BUNDLED_ASSET_CACHE.put(fileName, exists);
        return exists;
    }

    public static boolean hasBundledModelAssetCached(String fileName) {
        Boolean cached = fileName != null ? BUNDLED_ASSET_CACHE.get(fileName) : null;
        return cached != null && cached;
    }

    public static boolean isDownloadInProgress(String fileName) {
        return fileName != null && ACTIVE_DOWNLOADS.contains(fileName);
    }

    // ===== STORAGE USAGE & CLEANUP =====
    public static StorageUsage calculateStorageUsage(Context context) {
        if (context == null) {
            return new StorageUsage(0L, 0L, 0L, 0, 0);
        }
        File dir = storageDir(context);
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return new StorageUsage(0L, 0L, 0L, 0, 0);
        }
        long modelsBytes = 0L;
        long supportBytes = 0L;
        long tempBytes = 0L;
        int modelCount = 0;
        int tempFileCount = 0;
        for (File f : files) {
            if (!f.isFile()) {
                continue;
            }
            String name = f.getName();
            long len = f.length();
            if (name.endsWith(".tzf") && len >= MIN_TZF_BYTES) {
                modelsBytes += len;
                modelCount++;
            } else if (name.equals(TinyAsrModelCatalog.VAD_FILE_NAME)
                    || name.equals(TinyAsrModelCatalog.PARA_FILE_NAME)
                    || name.equals(TinyAsrModelCatalog.TINYLID_FILE_NAME)) {
                supportBytes += len;
            } else if (name.endsWith(PART_SUFFIX)
                    || name.endsWith(PART_META_SUFFIX)
                    || name.endsWith(".tmp")) {
                tempBytes += len;
                tempFileCount++;
            }
        }
        return new StorageUsage(modelsBytes, supportBytes, tempBytes, modelCount, tempFileCount);
    }

    /** Deletes orphaned temporary and partial download files that are not actively downloading. */
    public static long cleanupTemporaryFiles(Context context) {
        if (context == null) {
            return 0L;
        }
        File dir = storageDir(context);
        File[] files = dir.listFiles();
        if (files == null) {
            return 0L;
        }
        long reclaimed = 0L;
        for (File f : files) {
            if (!f.isFile()) {
                continue;
            }
            String name = f.getName();
            boolean isTemp = name.endsWith(PART_SUFFIX)
                    || name.endsWith(PART_META_SUFFIX)
                    || name.endsWith(".tmp");
            if (!isTemp) {
                continue;
            }
            boolean active = false;
            for (String activeKey : ACTIVE_DOWNLOADS) {
                if (name.contains(activeKey)) {
                    active = true;
                    break;
                }
            }
            if (!active) {
                long len = f.length();
                if (f.delete()) {
                    reclaimed += len;
                }
            }
        }
        return reclaimed;
    }

    public static List<ResumablePartial> findResumablePartials(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        File dir = storageDir(context);
        File[] files = dir.listFiles();
        if (files == null) {
            return Collections.emptyList();
        }
        List<ResumablePartial> out = new ArrayList<>();
        for (File f : files) {
            String name = f.getName();
            if (!f.isFile() || !name.startsWith(".") || !name.endsWith(PART_SUFFIX)) {
                continue;
            }
            String gzName = name.substring(1, name.length() - PART_SUFFIX.length());
            if (!gzName.endsWith(".gz")) {
                continue;
            }
            long len = f.length();
            if (len <= 0L) {
                continue;
            }
            PartMetadata meta = readPartMetadata(new File(dir, "." + gzName + PART_META_SUFFIX));
            long total = meta != null && meta.totalBytes > 0L ? meta.totalBytes : 0L;
            if (total <= 0L) {
                TinyAsrModelCatalog.AssetIntegrity integrity = TinyAsrModelCatalog.integrityForAsset(gzName);
                if (integrity != null) {
                    total = integrity.ghBytes;
                }
            }
            out.add(new ResumablePartial(gzName, len, total));
        }
        return out;
    }

    public static void deletePartialFiles(Context context, String gzFileName) {
        if (context == null || gzFileName == null || gzFileName.isEmpty()) {
            return;
        }
        File dir = storageDir(context);
        //noinspection ResultOfMethodCallIgnored
        new File(dir, "." + gzFileName + PART_SUFFIX).delete();
        //noinspection ResultOfMethodCallIgnored
        new File(dir, "." + gzFileName + PART_META_SUFFIX).delete();
    }

    // ===== DOWNLOADER (CATALOG, SUPPORT ASSETS & TINYLID) =====
    public static InstalledModel downloadCatalogModel(
            Context context,
            TinyAsrModelCatalog.ModelSpec spec,
            ProgressListener progressListener,
            DownloadControl control) throws IOException {
        if (context == null || spec == null) {
            throw new IllegalArgumentException("Context and ModelSpec are required");
        }
        if (!ACTIVE_DOWNLOADS.add(spec.fileName)) {
            throw new IOException("Download already in progress for " + spec.fileName);
        }
        try {
            File dir = storageDir(context);
            ensureSupportAssetsAvailable(context, control);

            File target = new File(dir, spec.fileName);
            long expectedBytes = (long) (spec.downloadMb * 1024f * 1024f);
            String customMirror = TinyAsrSettings.getCustomMirrorUrl(context);
            List<String> urls = TinyAsrModelCatalog.downloadUrlsForAsset(spec.gzFileName(), customMirror);

            downloadGzipAssetFromUrls(
                    urls,
                    spec.gzFileName(),
                    target,
                    "TZF",
                    expectedBytes,
                    TinyAsrModelCatalog.integrityForAsset(spec.gzFileName()),
                    progressListener,
                    control);

            List<String> languages = probeModelLanguagesOrDefault(target, vadFile(context), spec.languageCodes);
            writeModelMetadata(dir, spec.fileName, languages, false, false);
            refreshInstalledModelsCache(context);

            return new InstalledModel(
                    target,
                    spec.fileName,
                    spec.displayName,
                    languages,
                    target.length(),
                    false,
                    false);
        } finally {
            ACTIVE_DOWNLOADS.remove(spec.fileName);
        }
    }

    public static File downloadTinyLidModel(
            Context context,
            ProgressListener progressListener,
            DownloadControl control) throws IOException {
        if (context == null) {
            throw new IllegalArgumentException("Context required");
        }
        if (!ACTIVE_DOWNLOADS.add(TinyAsrModelCatalog.TINYLID_FILE_NAME)) {
            throw new IOException("TinyLID download already in progress");
        }
        try {
            ensureSupportAssetsAvailable(context, control);
            File target = tinyLidFile(context);
            String customMirror = TinyAsrSettings.getCustomMirrorUrl(context);
            List<String> urls = TinyAsrModelCatalog.downloadUrlsForAsset(
                    TinyAsrModelCatalog.TINYLID_GZ_NAME, customMirror);

            downloadGzipAssetFromUrls(
                    urls,
                    TinyAsrModelCatalog.TINYLID_GZ_NAME,
                    target,
                    null,
                    (long) (TinyAsrModelCatalog.TINYLID_DOWNLOAD_MB * 1024f * 1024f),
                    TinyAsrModelCatalog.integrityForAsset(TinyAsrModelCatalog.TINYLID_GZ_NAME),
                    progressListener,
                    control);

            if (target.length() < MIN_TINYLID_BYTES) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                throw new IOException("Downloaded tinylid.bin is unexpectedly small");
            }
            return target;
        } finally {
            ACTIVE_DOWNLOADS.remove(TinyAsrModelCatalog.TINYLID_FILE_NAME);
        }
    }

    public static boolean deleteTinyLidModel(Context context) {
        if (context == null) {
            return false;
        }
        deletePartialFiles(context, TinyAsrModelCatalog.TINYLID_GZ_NAME);
        File target = tinyLidFile(context);
        return !target.exists() || target.delete();
    }

    /** Ensures Silero VAD and optional tinypar exist, downloading them if not bundled. */
    public static void ensureSupportAssetsAvailable(Context context, DownloadControl control) throws IOException {
        if (context == null) {
            return;
        }
        File vad = vadFile(context);
        File para = paraFile(context);
        if (!vad.isFile() || !para.isFile()) {
            ensureBundledAssetsExtracted(context);
        }
        String customMirror = TinyAsrSettings.getCustomMirrorUrl(context);
        if (!vad.isFile()) {
            List<String> vadUrls = TinyAsrModelCatalog.downloadUrlsForAsset(
                    TinyAsrModelCatalog.VAD_GZ_NAME, customMirror);
            downloadGzipAssetFromUrls(
                    vadUrls,
                    TinyAsrModelCatalog.VAD_GZ_NAME,
                    vad,
                    null,
                    1_936_861L,
                    TinyAsrModelCatalog.integrityForAsset(TinyAsrModelCatalog.VAD_GZ_NAME),
                    null,
                    control);
        }
        if (!para.isFile()) {
            try {
                List<String> paraUrls = TinyAsrModelCatalog.downloadUrlsForAsset(
                        TinyAsrModelCatalog.PARA_GZ_NAME, customMirror);
                downloadGzipAssetFromUrls(
                        paraUrls,
                        TinyAsrModelCatalog.PARA_GZ_NAME,
                        para,
                        "TPAR",
                        714_848L,
                        TinyAsrModelCatalog.integrityForAsset(TinyAsrModelCatalog.PARA_GZ_NAME),
                        null,
                        control);
            } catch (DownloadPausedException | DownloadCancelledException stopErr) {
                throw stopErr;
            } catch (IOException paraErr) {
                // Paragraphing is optional; never block ASR model download if tinypar fails.
                Log.w(TAG, "Optional tinypar download failed: " + paraErr.getMessage());
            }
        }
    }

    /**
     * Core resumable HTTP Range downloader with pinned cryptographic integrity
     * verification and atomic gzip unpacking. Package-private for JVM unit tests.
     */
    static void downloadGzipAssetFromUrls(
            List<String> urls,
            String gzFileName,
            File targetFile,
            String expectedMagic,
            long fallbackTotalBytes,
            TinyAsrModelCatalog.AssetIntegrity expectedIntegrity,
            ProgressListener progressListener,
            DownloadControl control) throws IOException {
        if (urls == null || urls.isEmpty()) {
            throw new IOException("No download URLs configured for " + gzFileName);
        }
        File dir = targetFile.getParentFile();
        if (dir != null && !dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File partFile = new File(dir, "." + gzFileName + PART_SUFFIX);
        File partMetaFile = new File(dir, "." + gzFileName + PART_META_SUFFIX);
        File outTmp = new File(dir, "." + targetFile.getName() + ".unpacked.tmp");
        IOException lastError = null;

        for (String urlStr : urls) {
            checkControl(control, partFile, partMetaFile, outTmp);
            HttpURLConnection conn = null;
            try {
                PartMetadata savedMeta = readPartMetadata(partMetaFile);
                long existingOffset = partFile.isFile() ? partFile.length() : 0L;

                // Only resume against the same mirror URL so byte offsets match identically.
                if (existingOffset > 0L
                        && savedMeta != null
                        && savedMeta.url != null
                        && !savedMeta.url.equals(urlStr)) {
                    existingOffset = 0L;
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    partMetaFile.delete();
                }

                // If part file already matches an expected integrity digest, skip HTTP!
                boolean alreadyComplete = existingOffset > 0L
                        && expectedIntegrity != null
                        && verifyIntegrity(partFile, expectedIntegrity);

                if (!alreadyComplete) {
                    URL url = new URL(urlStr);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setRequestProperty("User-Agent", "PixelBoard-TinyASR/2.0");
                    conn.setRequestProperty("Accept-Encoding", "identity");
                    if (existingOffset > 0L) {
                        conn.setRequestProperty("Range", "bytes=" + existingOffset + "-");
                        if (savedMeta != null && savedMeta.etag != null && !savedMeta.etag.isEmpty()) {
                            conn.setRequestProperty("If-Range", savedMeta.etag);
                        }
                    }

                    int code = conn.getResponseCode();
                    boolean appendMode = false;
                    long totalBytes = fallbackTotalBytes;

                    if (code == HttpURLConnection.HTTP_PARTIAL && existingOffset > 0L) {
                        appendMode = true;
                        long parsedTotal = parseTotalFromContentRange(conn.getHeaderField("Content-Range"));
                        if (parsedTotal > 0L) {
                            totalBytes = parsedTotal;
                        } else {
                            long rem = conn.getContentLengthLong();
                            if (rem > 0L) {
                                totalBytes = existingOffset + rem;
                            }
                        }
                    } else if (code == HttpURLConnection.HTTP_OK) {
                        appendMode = false;
                        existingOffset = 0L;
                        long cl = conn.getContentLengthLong();
                        if (cl > 0L) {
                            totalBytes = cl;
                        }
                    } else if (code == 416 && existingOffset > 0L) {
                        // Range not satisfiable: either complete or stale offset -> reset and fail cleanly to retry.
                        conn.disconnect();
                        conn = null;
                        if (expectedIntegrity != null && verifyIntegrity(partFile, expectedIntegrity)) {
                            alreadyComplete = true;
                        } else {
                            //noinspection ResultOfMethodCallIgnored
                            partFile.delete();
                            //noinspection ResultOfMethodCallIgnored
                            partMetaFile.delete();
                            throw new IOException("HTTP 416 stale partial file; retrying cleanly");
                        }
                    } else {
                        throw new IOException("HTTP " + code + " from " + urlStr);
                    }

                    if (!alreadyComplete) {
                        String etag = conn.getHeaderField("ETag");
                        writePartMetadata(partMetaFile, new PartMetadata(urlStr, etag, totalBytes));

                        long downloaded = appendMode ? existingOffset : 0L;
                        int lastReported = -1;
                        if (progressListener != null && totalBytes > 0L) {
                            int initPct = (int) Math.min(85L, (downloaded * 85L) / totalBytes);
                            lastReported = initPct;
                            progressListener.onProgress(initPct, downloaded, totalBytes,
                                    formatMbProgress(downloaded, totalBytes));
                        }

                        try (InputStream in = new BufferedInputStream(conn.getInputStream(), IO_BUFFER_SIZE);
                             OutputStream out = new BufferedOutputStream(
                                     new FileOutputStream(partFile, appendMode), IO_BUFFER_SIZE)) {
                            byte[] buf = new byte[IO_BUFFER_SIZE];
                            int read;
                            while ((read = in.read(buf)) != -1) {
                                if (control != null && control.isStopped()) {
                                    out.flush();
                                    break;
                                }
                                out.write(buf, 0, read);
                                downloaded += read;
                                if (progressListener != null && totalBytes > 0L) {
                                    int pct = (int) Math.min(85L, (downloaded * 85L) / totalBytes);
                                    if (pct != lastReported) {
                                        lastReported = pct;
                                        progressListener.onProgress(
                                                pct, downloaded, totalBytes,
                                                formatMbProgress(downloaded, totalBytes));
                                    }
                                }
                            }
                            out.flush();
                        }
                        checkControl(control, partFile, partMetaFile, outTmp);
                    }
                }

                long finalPartSize = partFile.length();
                if (progressListener != null) {
                    progressListener.onProgress(88, finalPartSize, finalPartSize, "Verifying SHA-256...");
                }

                if (expectedIntegrity != null && !verifyIntegrity(partFile, expectedIntegrity)) {
                    // Corrupt or tampered file: remove partial and try next fallback URL.
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    partMetaFile.delete();
                    throw new IOException("Integrity check failed for " + gzFileName + " from " + urlStr);
                }

                checkControl(control, partFile, partMetaFile, outTmp);

                if (progressListener != null) {
                    progressListener.onProgress(92, finalPartSize, finalPartSize, "Unpacking...");
                }

                try (InputStream raw = new BufferedInputStream(new FileInputStream(partFile), IO_BUFFER_SIZE)) {
                    raw.mark(4);
                    int b0 = raw.read();
                    int b1 = raw.read();
                    raw.reset();
                    InputStream decoded = (b0 == 0x1f && b1 == 0x8b)
                            ? new GZIPInputStream(raw, IO_BUFFER_SIZE)
                            : raw;
                    try {
                        copyAndValidateToFile(decoded, outTmp, expectedMagic, MAX_IMPORT_BYTES);
                    } finally {
                        if (decoded != raw) {
                            decoded.close();
                        }
                    }
                }

                atomicReplace(outTmp, targetFile);
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
                //noinspection ResultOfMethodCallIgnored
                partMetaFile.delete();

                if (progressListener != null) {
                    progressListener.onProgress(100, finalPartSize, finalPartSize, "Done");
                }
                return;
            } catch (DownloadPausedException paused) {
                // Keep .part and .part.meta intact so user can resume later!
                //noinspection ResultOfMethodCallIgnored
                outTmp.delete();
                throw paused;
            } catch (DownloadCancelledException cancelled) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
                //noinspection ResultOfMethodCallIgnored
                partMetaFile.delete();
                //noinspection ResultOfMethodCallIgnored
                outTmp.delete();
                throw cancelled;
            } catch (IOException err) {
                lastError = err;
                Log.w(TAG, "Download attempt failed from " + urlStr + ": " + err.getMessage());
                //noinspection ResultOfMethodCallIgnored
                outTmp.delete();
                // Keep .part on transient network read errors so subsequent resume can continue!
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw lastError != null ? lastError : new IOException("No download URL succeeded for " + gzFileName);
    }

    private static void checkControl(
            DownloadControl control, File partFile, File partMetaFile, File outTmp) throws IOException {
        if (control == null) {
            return;
        }
        if (control.cancelled.get()) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            //noinspection ResultOfMethodCallIgnored
            partMetaFile.delete();
            //noinspection ResultOfMethodCallIgnored
            outTmp.delete();
            throw new DownloadCancelledException();
        }
        if (control.paused.get()) {
            //noinspection ResultOfMethodCallIgnored
            outTmp.delete();
            throw new DownloadPausedException();
        }
    }

    /**
     * Computes SHA-256 and Git Blob SHA-1 in a single streaming pass and verifies
     * against the pinned {@link TinyAsrModelCatalog.AssetIntegrity} entry.
     */
    static boolean verifyIntegrity(File file, TinyAsrModelCatalog.AssetIntegrity expected) throws IOException {
        if (file == null || !file.isFile() || expected == null) {
            return false;
        }
        long length = file.length();
        if (length != expected.hfBytes && length != expected.ghBytes) {
            return false;
        }
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            MessageDigest gitSha1 = MessageDigest.getInstance("SHA-1");
            byte[] gitHeader = ("blob " + length + "\0").getBytes(StandardCharsets.US_ASCII);
            gitSha1.update(gitHeader);

            byte[] buf = new byte[IO_BUFFER_SIZE];
            try (InputStream in = new BufferedInputStream(new FileInputStream(file), IO_BUFFER_SIZE)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    sha256.update(buf, 0, read);
                    gitSha1.update(buf, 0, read);
                }
            }
            String actualSha256 = toHexLower(sha256.digest());
            String actualGitSha1 = toHexLower(gitSha1.digest());
            return expected.matches(length, actualSha256, actualGitSha1);
        } catch (NoSuchAlgorithmException err) {
            throw new IOException("Required hash algorithm unavailable", err);
        }
    }

    static String sha256Hex(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[IO_BUFFER_SIZE];
            try (InputStream in = new BufferedInputStream(new FileInputStream(file), IO_BUFFER_SIZE)) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    md.update(buf, 0, read);
                }
            }
            return toHexLower(md.digest());
        } catch (NoSuchAlgorithmException err) {
            throw new IOException("SHA-256 unavailable", err);
        }
    }

    static long parseTotalFromContentRange(String header) {
        if (header == null) {
            return -1L;
        }
        int slash = header.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= header.length()) {
            return -1L;
        }
        String totalPart = header.substring(slash + 1).trim();
        if ("*".equals(totalPart)) {
            return -1L;
        }
        try {
            return Long.parseLong(totalPart);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static String formatMbProgress(long downloaded, long total) {
        return String.format(Locale.US, "%.1f / %.1f MB",
                downloaded / (1024f * 1024f),
                total / (1024f * 1024f));
    }

    private static String toHexLower(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    // ===== LOCAL IMPORT =====
    public static InstalledModel importLocalModel(
            Context context,
            Uri sourceUri,
            String displayName,
            ProgressListener progressListener) throws IOException {
        if (context == null || sourceUri == null) {
            throw new IllegalArgumentException("Context and Uri are required");
        }
        String safeName = sanitizeTzfFileName(displayName);
        if (safeName == null) {
            safeName = "imported_" + System.currentTimeMillis() + ".tzf";
        }
        File dir = storageDir(context);
        File target = new File(dir, safeName);
        File tmp = new File(dir, "." + safeName + ".import.tmp");

        if (progressListener != null) {
            progressListener.onProgress(5, 0L, 0L, "Reading file...");
        }

        try (InputStream raw = context.getContentResolver().openInputStream(sourceUri)) {
            if (raw == null) {
                throw new IOException("Cannot open selected document");
            }
            BufferedInputStream buffered = new BufferedInputStream(raw, IO_BUFFER_SIZE);
            buffered.mark(4);
            int b0 = buffered.read();
            int b1 = buffered.read();
            buffered.reset();

            boolean isGzip = (b0 == 0x1f && b1 == 0x8b);
            InputStream decoded = isGzip ? new GZIPInputStream(buffered, IO_BUFFER_SIZE) : buffered;
            try {
                copyAndValidateToFile(decoded, tmp, "TZF", MAX_IMPORT_BYTES);
            } finally {
                if (decoded != buffered) {
                    decoded.close();
                }
            }
        } catch (IOException err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }

        if (tmp.length() < MIN_TZF_BYTES) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("File is too small to be a valid TinyASR .tzf model");
        }

        if (progressListener != null) {
            progressListener.onProgress(85, tmp.length(), tmp.length(), "Validating model...");
        }

        ensureBundledAssetsExtracted(context);
        TinyAsrModelCatalog.ModelSpec catalogMatch = TinyAsrModelCatalog.findByFileName(safeName);
        List<String> fallbackLangs = catalogMatch != null
                ? catalogMatch.languageCodes
                : inferLanguagesFromFileName(safeName);
        List<String> languages = probeModelLanguagesOrDefault(tmp, vadFile(context), fallbackLangs);
        if (languages.isEmpty()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Could not determine model languages; invalid or unsupported .tzf file");
        }

        atomicReplace(tmp, target);
        writeModelMetadata(dir, safeName, languages, false, true);
        refreshInstalledModelsCache(context);

        if (progressListener != null) {
            progressListener.onProgress(100, target.length(), target.length(), "Imported");
        }

        return new InstalledModel(
                target,
                safeName,
                catalogMatch != null ? catalogMatch.displayName : safeName,
                languages,
                target.length(),
                false,
                true);
    }

    // ===== DELETE =====
    public static boolean deleteModel(Context context, String fileName) {
        String safe = sanitizeTzfFileName(fileName);
        if (context == null || safe == null) {
            return false;
        }
        File dir = storageDir(context);
        File target = new File(dir, safe);
        File meta = new File(dir, safe + META_SUFFIX);
        boolean deleted = !target.exists() || target.delete();
        if (meta.exists()) {
            //noinspection ResultOfMethodCallIgnored
            meta.delete();
        }
        deletePartialFiles(context, safe + ".gz");
        refreshInstalledModelsCache(context);
        return deleted;
    }

    // ===== SANITIZATION & HELPERS =====
    static String sanitizeTzfFileName(String rawName) {
        if (rawName == null) {
            return null;
        }
        String name = rawName.trim();
        if (name.contains("..") || name.indexOf('\0') >= 0) {
            return null;
        }
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.endsWith(".gz")) {
            name = name.substring(0, name.length() - 3);
        }
        if (!name.endsWith(".tzf")) {
            return null;
        }
        if (name.isEmpty() || name.length() > 96) {
            return null;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!ok) {
                return null;
            }
        }
        return name.toLowerCase(Locale.ROOT);
    }

    static List<String> inferLanguagesFromFileName(String fileName) {
        if (fileName == null || !fileName.endsWith(".tzf")) {
            return Collections.emptyList();
        }
        String stem = fileName.substring(0, fileName.length() - 4);
        TinyAsrModelCatalog.ModelSpec spec = TinyAsrModelCatalog.findByFileName(fileName);
        if (spec != null) {
            return spec.languageCodes;
        }
        String[] parts = stem.split("-");
        List<String> langs = new ArrayList<>();
        for (String part : parts) {
            String norm = TinyAsrModelCatalog.normalizeLanguageCode(part);
            if (norm != null && !norm.isEmpty() && !langs.contains(norm)) {
                langs.add(norm);
            }
        }
        return langs;
    }

    private static List<String> probeModelLanguagesOrDefault(
            File tzfFile, File vadFile, List<String> fallback) {
        if (TinyAsrNative.isAvailable() && vadFile != null && vadFile.isFile()) {
            String[] err = new String[1];
            long handle = TinyAsrNative.bridge().loadModel(
                    tzfFile.getAbsolutePath(),
                    vadFile.getAbsolutePath(),
                    null,
                    1,
                    err);
            if (handle != 0L) {
                try {
                    List<String> langs = TinyAsrNative.bridge().getModelLanguages(handle);
                    if (langs != null && !langs.isEmpty()) {
                        return langs;
                    }
                } finally {
                    TinyAsrNative.bridge().freeModel(handle);
                }
            }
        }
        return fallback != null ? fallback : Collections.emptyList();
    }

    private static void extractGzipAssetAtomically(
            AssetManager assets, String assetPath, File target, String expectedMagic) throws IOException {
        File tmp = new File(target.getParentFile(), "." + target.getName() + ".extract.tmp");
        try (InputStream raw = new BufferedInputStream(assets.open(assetPath), IO_BUFFER_SIZE);
             GZIPInputStream gz = new GZIPInputStream(raw, IO_BUFFER_SIZE)) {
            copyAndValidateToFile(gz, tmp, expectedMagic, MAX_IMPORT_BYTES);
            atomicReplace(tmp, target);
        } catch (IOException err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
    }

    private static void copyAndValidateToFile(
            InputStream in, File dest, String expectedMagic, long maxBytes) throws IOException {
        byte[] buf = new byte[IO_BUFFER_SIZE];
        long total = 0L;
        boolean headerChecked = (expectedMagic == null || expectedMagic.isEmpty());
        byte[] expectedBytes = headerChecked ? null : expectedMagic.getBytes(StandardCharsets.US_ASCII);

        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), IO_BUFFER_SIZE)) {
            int read;
            while ((read = in.read(buf)) != -1) {
                if (!headerChecked) {
                    if (read < expectedBytes.length) {
                        throw new IOException("File header too short");
                    }
                    for (int i = 0; i < expectedBytes.length; i++) {
                        if (buf[i] != expectedBytes[i]) {
                            throw new IOException("Unexpected file magic header (expected " + expectedMagic + ")");
                        }
                    }
                    headerChecked = true;
                }
                total += read;
                if (total > maxBytes) {
                    throw new IOException("File exceeds maximum allowed size");
                }
                out.write(buf, 0, read);
            }
        }
        if (total == 0L || !headerChecked) {
            throw new IOException("Empty or invalid file");
        }
    }

    private static void atomicReplace(File tmp, File target) throws IOException {
        if (target.exists() && !target.delete()) {
            Log.w(TAG, "Could not pre-delete existing file " + target.getName());
        }
        if (!tmp.renameTo(target)) {
            throw new IOException("Failed to move " + tmp.getName() + " into " + target.getName());
        }
    }

    private static final class PartMetadata {
        final String url;
        final String etag;
        final long totalBytes;

        PartMetadata(String url, String etag, long totalBytes) {
            this.url = url;
            this.etag = etag;
            this.totalBytes = totalBytes;
        }
    }

    private static void writePartMetadata(File metaFile, PartMetadata meta) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("url", meta.url != null ? meta.url : "");
            obj.put("etag", meta.etag != null ? meta.etag : "");
            obj.put("totalBytes", meta.totalBytes);
            writeTextFileAtomically(metaFile, obj.toString());
        } catch (Throwable ignored) {
        }
    }

    private static PartMetadata readPartMetadata(File metaFile) {
        String text = readTextFileQuietly(metaFile);
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(text);
            return new PartMetadata(
                    obj.optString("url", ""),
                    obj.optString("etag", ""),
                    obj.optLong("totalBytes", 0L));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeModelMetadata(
            File dir, String fileName, List<String> languages, boolean bundled, boolean imported) {
        try {
            JSONObject json = new JSONObject();
            json.put("file", fileName);
            json.put("bundled", bundled);
            json.put("imported", imported);
            JSONArray arr = new JSONArray();
            for (String lang : languages) {
                arr.put(lang);
            }
            json.put("languages", arr);
            writeTextFileAtomically(new File(dir, fileName + META_SUFFIX), json.toString());
        } catch (Throwable ignored) {
        }
    }

    private static List<String> readMetadataLanguages(File dir, String fileName) {
        File meta = new File(dir, fileName + META_SUFFIX);
        String text = readTextFileQuietly(meta);
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            JSONObject obj = new JSONObject(text);
            JSONArray arr = obj.optJSONArray("languages");
            if (arr == null) {
                return Collections.emptyList();
            }
            List<String> out = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                String code = arr.optString(i, "").trim();
                if (!code.isEmpty()) {
                    out.add(code);
                }
            }
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static boolean assetExists(AssetManager assets, String path) {
        try (InputStream ignored = assets.open(path)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String readAssetStringQuietly(AssetManager assets, String path) {
        try (InputStream in = assets.open(path)) {
            byte[] buf = new byte[4096];
            StringBuilder sb = new StringBuilder();
            int read;
            while ((read = in.read(buf)) != -1) {
                sb.append(new String(buf, 0, read, StandardCharsets.UTF_8));
            }
            return sb.toString();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String readTextFileQuietly(File file) {
        if (file == null || !file.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[4096];
            StringBuilder sb = new StringBuilder();
            int read;
            while ((read = in.read(buf)) != -1) {
                sb.append(new String(buf, 0, read, StandardCharsets.UTF_8));
            }
            return sb.toString();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void writeTextFileAtomically(File target, String content) throws IOException {
        File tmp = new File(target.getParentFile(), "." + target.getName() + ".tmp");
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp))) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
        atomicReplace(tmp, target);
    }
}
