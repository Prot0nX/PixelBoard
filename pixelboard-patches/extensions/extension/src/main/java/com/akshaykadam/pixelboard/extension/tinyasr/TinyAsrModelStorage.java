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
 * Manages offline TinyASR model storage under {@code <filesDir>/tinyasr/},
 * including atomic asset extraction from APK {@code assets/tinyasr/},
 * streaming HTTPS downloads with mirror fallback, and local {@code .tzf}/{@code .tzf.gz}
 * file imports.
 */
public final class TinyAsrModelStorage {
    // ===== CONFIGURATION =====
    private static final String TAG = "PixelBoardTinyASR";
    private static final String STORAGE_DIR_NAME = "tinyasr";
    private static final String ASSET_PREFIX = "tinyasr/";
    private static final String BUNDLED_MARKER_FILE = ".bundled_manifest_v1";
    private static final String META_SUFFIX = ".meta.json";
    private static final int IO_BUFFER_SIZE = 32 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final long MIN_TZF_BYTES = 1024 * 1024L;
    private static final long MAX_IMPORT_BYTES = 256L * 1024L * 1024L;

    // ===== TYPES =====
    public interface ProgressListener {
        void onProgress(int percent, String statusMessage);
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

    // ===== STATE =====
    private static final Object EXTRACT_LOCK = new Object();
    private static final Set<String> ACTIVE_DOWNLOADS = ConcurrentHashMap.newKeySet();

    private TinyAsrModelStorage() {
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

    // ===== ASSET EXTRACTION =====
    /**
     * Ensures bundled assets ({@code silero_vad.onnx}, {@code tinypar.tpar}, and
     * default {@code fa.tzf}) are extracted into internal storage. Safe to call
     * repeatedly from a background thread.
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
                return vad.isFile() && defaultAsr.isFile();
            }

            String bundledManifestSignature = readAssetStringQuietly(assets, ASSET_PREFIX + "manifest.json");
            boolean alreadyExtracted = marker.isFile() && vad.isFile();
            if (alreadyExtracted && bundledManifestSignature != null) {
                String installedSig = readTextFileQuietly(marker);
                if (bundledManifestSignature.equals(installedSig)) {
                    return true;
                }
            } else if (alreadyExtracted && defaultAsr.isFile()) {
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
            return vad.isFile();
        }
    }

    // ===== INVENTORY & LOOKUP =====
    public static List<InstalledModel> listInstalledModels(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        File dir = storageDir(context);
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return Collections.emptyList();
        }
        Map<String, InstalledModel> byName = new LinkedHashMap<>();
        // Present catalog models in catalog order first.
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
                        spec.bundledByDefault,
                        false));
            }
        }
        // Then include any custom imported .tzf files.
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
        String normalized = TinyAsrModelCatalog.normalizeLanguageCode(rawLanguageTag);
        if (normalized == null || context == null) {
            return null;
        }
        List<InstalledModel> installed = listInstalledModels(context);
        // Exact match pass first.
        for (InstalledModel model : installed) {
            for (String lang : model.languages) {
                if (lang.equalsIgnoreCase(normalized)) {
                    return new ResolvedModel(model, lang);
                }
            }
        }
        // Base subtag fallback pass.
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
        AssetManager assets = context.getAssets();
        return assets != null && assetExists(assets, ASSET_PREFIX + fileName + ".gz");
    }

    public static boolean isDownloadInProgress(String fileName) {
        return fileName != null && ACTIVE_DOWNLOADS.contains(fileName);
    }

    // ===== DOWNLOADER =====
    public static InstalledModel downloadCatalogModel(
            Context context,
            TinyAsrModelCatalog.ModelSpec spec,
            ProgressListener progressListener,
            AtomicBoolean cancelled) throws IOException {
        if (context == null || spec == null) {
            throw new IllegalArgumentException("Context and ModelSpec are required");
        }
        if (!ACTIVE_DOWNLOADS.add(spec.fileName)) {
            throw new IOException("Download already in progress for " + spec.fileName);
        }
        try {
            File dir = storageDir(context);
            // Also ensure Silero VAD is available if not extracted from assets.
            File vad = vadFile(context);
            if (!vad.isFile()) {
                ensureBundledAssetsExtracted(context);
            }
            if (!vad.isFile()) {
                downloadGzipAssetWithFallback(
                        context,
                        TinyAsrModelCatalog.VAD_GZ_NAME,
                        vad,
                        null,
                        2L * 1024L * 1024L,
                        null,
                        cancelled);
            }

            File target = new File(dir, spec.fileName);
            long expectedBytes = (long) (spec.downloadMb * 1024f * 1024f);
            downloadGzipAssetWithFallback(
                    context,
                    spec.gzFileName(),
                    target,
                    "TZF",
                    expectedBytes,
                    progressListener,
                    cancelled);

            List<String> languages = probeModelLanguagesOrDefault(target, vad, spec.languageCodes);
            writeModelMetadata(dir, spec.fileName, languages, spec.bundledByDefault, false);

            return new InstalledModel(
                    target,
                    spec.fileName,
                    spec.displayName,
                    languages,
                    target.length(),
                    spec.bundledByDefault,
                    false);
        } finally {
            ACTIVE_DOWNLOADS.remove(spec.fileName);
        }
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
            progressListener.onProgress(5, "Reading file...");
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
            progressListener.onProgress(85, "Validating model...");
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

        if (progressListener != null) {
            progressListener.onProgress(100, "Imported");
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

    private static void downloadGzipAssetWithFallback(
            Context context,
            String gzFileName,
            File targetFile,
            String expectedMagic,
            long fallbackTotalBytes,
            ProgressListener progressListener,
            AtomicBoolean cancelled) throws IOException {
        String customMirror = TinyAsrSettings.getCustomMirrorUrl(context);
        List<String> urls = TinyAsrModelCatalog.downloadUrlsForAsset(gzFileName, customMirror);
        IOException lastError = null;
        File dir = targetFile.getParentFile();
        File gzTmp = new File(dir, "." + gzFileName + ".dl.tmp");
        File outTmp = new File(dir, "." + targetFile.getName() + ".unpacked.tmp");

        for (String urlStr : urls) {
            if (cancelled != null && cancelled.get()) {
                throw new IOException("Download cancelled");
            }
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", "PixelBoard-TinyASR/1.0");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + " from " + urlStr);
                }
                long total = conn.getContentLengthLong();
                if (total <= 0) {
                    total = fallbackTotalBytes;
                }
                long downloaded = 0;
                int lastReported = -1;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), IO_BUFFER_SIZE);
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(gzTmp), IO_BUFFER_SIZE)) {
                    byte[] buf = new byte[IO_BUFFER_SIZE];
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        if (cancelled != null && cancelled.get()) {
                            throw new IOException("Download cancelled");
                        }
                        out.write(buf, 0, read);
                        downloaded += read;
                        if (progressListener != null && total > 0) {
                            int pct = (int) Math.min(85L, (downloaded * 85L) / total);
                            if (pct != lastReported) {
                                lastReported = pct;
                                progressListener.onProgress(pct, String.format(
                                        Locale.US, "%.1f / %.1f MB",
                                        downloaded / (1024f * 1024f),
                                        total / (1024f * 1024f)));
                            }
                        }
                    }
                }
                if (progressListener != null) {
                    progressListener.onProgress(90, "Unpacking...");
                }
                try (InputStream raw = new BufferedInputStream(new FileInputStream(gzTmp), IO_BUFFER_SIZE)) {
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
                gzTmp.delete();
                if (progressListener != null) {
                    progressListener.onProgress(100, "Done");
                }
                return;
            } catch (IOException err) {
                lastError = err;
                Log.w(TAG, "Download attempt failed from " + urlStr + ": " + err.getMessage());
                //noinspection ResultOfMethodCallIgnored
                gzTmp.delete();
                //noinspection ResultOfMethodCallIgnored
                outTmp.delete();
                if (cancelled != null && cancelled.get()) {
                    throw err;
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw lastError != null ? lastError : new IOException("No download URL succeeded for " + gzFileName);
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
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        atomicReplace(tmp, target);
    }
}
