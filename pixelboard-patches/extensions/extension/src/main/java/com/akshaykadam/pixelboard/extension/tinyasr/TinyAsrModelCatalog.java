/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Authoritative catalog of TinyASR models (75 languages) and support assets
 * ({@code silero_vad.onnx}, {@code tinypar.tpar}), matching upstream
 * {@code dkaraush/tinyasr}.
 */
public final class TinyAsrModelCatalog {
    // ===== CONFIGURATION =====
    public static final String VAD_FILE_NAME = "silero_vad.onnx";
    public static final String VAD_GZ_NAME = "silero_vad.onnx.gz";
    public static final String PARA_FILE_NAME = "tinypar.tpar";
    public static final String PARA_GZ_NAME = "tinypar.tpar.gz";
    public static final String DEFAULT_BUNDLED_MODEL_FILE = "fa.tzf";
    public static final String DEFAULT_BUNDLED_LANG_CODE = "fa";

    private static final String GITHUB_RAW_BASE =
            "https://raw.githubusercontent.com/dkaraush/tinyasr/main/models/";
    private static final String HUGGINGFACE_BASE =
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/";

    // ===== TYPES =====
    public static final class ModelSpec {
        public final String fileName;
        public final String displayName;
        public final List<String> languageCodes;
        public final float downloadMb;
        public final boolean bundledByDefault;

        public ModelSpec(
                String fileName,
                String displayName,
                List<String> languageCodes,
                float downloadMb,
                boolean bundledByDefault) {
            this.fileName = fileName;
            this.displayName = displayName;
            this.languageCodes = Collections.unmodifiableList(new ArrayList<>(languageCodes));
            this.downloadMb = downloadMb;
            this.bundledByDefault = bundledByDefault;
        }

        public String gzFileName() {
            return fileName + ".gz";
        }

        public String primaryLanguageCode() {
            return languageCodes.isEmpty() ? "" : languageCodes.get(0);
        }

        public String matchLanguageCode(String normalizedCode) {
            if (normalizedCode == null || normalizedCode.isEmpty()) {
                return null;
            }
            for (String code : languageCodes) {
                if (code.equalsIgnoreCase(normalizedCode)) {
                    return code;
                }
            }
            String base = baseSubtag(normalizedCode);
            for (String code : languageCodes) {
                if (baseSubtag(code).equalsIgnoreCase(base)) {
                    return code;
                }
            }
            return null;
        }
    }

    // ===== CATALOG =====
    private static final List<ModelSpec> MODELS = buildCatalog();
    private static final Map<String, String> LANGUAGE_DISPLAY_NAMES = buildLanguageNames();

    private TinyAsrModelCatalog() {
    }

    private static List<ModelSpec> buildCatalog() {
        List<ModelSpec> list = new ArrayList<>();
        // Default bundled Persian v2 model (ZWNJ-preserving, colloquial + English code-switching)
        list.add(spec("fa.tzf", "فارسی / Persian (v2)", 35.8f, true, "fa"));
        list.add(spec("en-ru-uk.tzf", "English, Russian, Ukrainian", 33.4f, false, "en", "ru", "uk"));
        list.add(spec("ar.tzf", "العربية / Arabic (Standard + 11 dialects)", 31.3f, false,
                "ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA",
                "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR"));
        list.add(spec("tr-az.tzf", "Türkçe, Azərbaycan / Turkish, Azerbaijani", 31.3f, false, "tr", "az"));
        list.add(spec("fr-de.tzf", "Français, Deutsch / French, German", 32.3f, false, "fr", "de"));
        list.add(spec("en-es-it-pt.tzf", "Español, Italiano, Português", 32.2f, false, "es", "it", "pt"));
        list.add(spec("ku.tzf", "کوردی / Kurdish (Sorani, Kurmanji)", 35.1f, false, "ku-Sorani", "ku-Kurmanji"));
        list.add(spec("zh.tzf", "中文 / Chinese (Simplified, Traditional)", 37.2f, false, "zh-Hans", "zh-Hant"));
        list.add(spec("ja.tzf", "日本語 / Japanese", 37.0f, false, "ja", "ja-Hira", "ja-Kana"));
        list.add(spec("ko.tzf", "한국어 / Korean", 36.0f, false, "ko"));
        list.add(spec("hi-mr-ur.tzf", "हिन्दी, मराठी, اردو / Hindi, Marathi, Urdu", 31.8f, false,
                "hi", "hi-Deva", "mr", "mr-Deva", "ur"));
        list.add(spec("id-ms.tzf", "Indonesian, Malay", 31.3f, false, "id", "ms"));
        list.add(spec("pl-cs-sk.tzf", "Polish, Czech, Slovak", 31.8f, false, "pl", "cs", "sk"));
        list.add(spec("nl-sv-no-da-is-af.tzf", "Dutch, Swedish, Norwegian, Danish, Icelandic, Afrikaans", 36.5f, false,
                "nl", "sv", "no-Bokmål", "no-Nynorsk", "da", "is", "af"));
        list.add(spec("bg-sr-hr-bs-sl-mk.tzf", "Bulgarian, Serbian, Croatian, Bosnian, Slovenian, Macedonian", 35.8f, false,
                "bg", "sr", "sr_latn", "hr", "bs", "sl", "mk"));
        list.add(spec("uz.tzf", "Oʻzbekcha / Uzbek", 34.2f, false, "uz-Latn", "uz-Latin-Russian", "uz-Cyrl"));
        list.add(spec("vi.tzf", "Tiếng Việt / Vietnamese", 35.1f, false, "vi"));
        list.add(spec("he.tzf", "עברית / Hebrew", 36.1f, false, "he"));
        list.add(spec("el.tzf", "Ελληνικά / Greek", 34.2f, false, "el"));
        list.add(spec("hu-fi-et.tzf", "Hungarian, Finnish, Estonian", 36.2f, false, "hu", "fi", "et"));
        list.add(spec("ro-sq.tzf", "Romanian, Albanian", 35.1f, false, "ro", "sq"));
        list.add(spec("kk-ky.tzf", "Kazakh, Kyrgyz", 36.0f, false, "kk", "ky"));
        list.add(spec("th-lo.tzf", "Thai, Lao", 35.1f, false, "th", "lo"));
        list.add(spec("ka-hy.tzf", "Georgian, Armenian", 35.1f, false, "ka", "hy"));
        list.add(spec("gu-bn-pa-si-or-as.tzf", "Gujarati, Bengali, Punjabi, Sinhala, Odia, Assamese", 36.5f, false,
                "gu", "bn", "pa", "si", "or", "as"));
        list.add(spec("ta-te-kn-ml.tzf", "Tamil, Telugu, Kannada, Malayalam", 37.0f, false,
                "ta", "te", "kn", "ml"));
        list.add(spec("bn.tzf", "বাংলা / Bengali (Dedicated)", 34.2f, false, "bn"));
        list.add(spec("yue.tzf", "廣東話 / Cantonese", 37.9f, false, "yue"));
        list.add(spec("lt-lv.tzf", "Lithuanian, Latvian", 35.1f, false, "lt", "lv"));
        list.add(spec("tt-ba.tzf", "Tatar, Bashkir", 36.0f, false, "tt", "ba"));
        list.add(spec("mn.tzf", "Mongolian", 35.0f, false, "mn"));
        list.add(spec("tg.tzf", "Тоҷикӣ / Tajik", 35.0f, false, "tg"));
        list.add(spec("tk.tzf", "Türkmençe / Turkmen", 35.0f, false, "tk"));
        list.add(spec("am.tzf", "Amharic", 35.0f, false, "am"));
        list.add(spec("be.tzf", "Belarusian", 35.1f, false, "be"));
        list.add(spec("my.tzf", "Burmese", 34.2f, false, "my"));
        list.add(spec("en-km.tzf", "Khmer", 30.1f, false, "km"));
        return Collections.unmodifiableList(list);
    }

    private static ModelSpec spec(
            String fileName,
            String displayName,
            float downloadMb,
            boolean bundled,
            String... codes) {
        return new ModelSpec(fileName, displayName, Arrays.asList(codes), downloadMb, bundled);
    }

    private static Map<String, String> buildLanguageNames() {
        Map<String, String> m = new HashMap<>();
        m.put("fa", "فارسی");
        m.put("en", "English");
        m.put("ar", "العربية");
        m.put("ru", "Русский");
        m.put("uk", "Українська");
        m.put("tr", "Türkçe");
        m.put("az", "Azərbaycan");
        m.put("fr", "Français");
        m.put("de", "Deutsch");
        m.put("es", "Español");
        m.put("it", "Italiano");
        m.put("pt", "Português");
        m.put("ku-sorani", "کوردی سۆرانی");
        m.put("ku-kurmanji", "Kurmancî");
        m.put("zh-hans", "中文 (简体)");
        m.put("zh-hant", "中文 (繁體)");
        m.put("ja", "日本語");
        m.put("ko", "한국어");
        m.put("hi", "हिन्दी");
        m.put("ur", "اردو");
        m.put("mr", "मराठी");
        m.put("id", "Indonesia");
        m.put("ms", "Melayu");
        m.put("pl", "Polski");
        m.put("cs", "Čeština");
        m.put("sk", "Slovenčina");
        m.put("nl", "Nederlands");
        m.put("sv", "Svenska");
        m.put("da", "Dansk");
        m.put("no-bokmål", "Norsk");
        m.put("no-nynorsk", "Nynorsk");
        m.put("he", "עברית");
        m.put("el", "Ελληνικά");
        m.put("vi", "Tiếng Việt");
        m.put("th", "ไทย");
        m.put("tg", "Тоҷикӣ");
        m.put("tk", "Türkmençe");
        m.put("uz-latn", "Oʻzbek");
        m.put("uz-cyrl", "Ўзбек");
        m.put("kk", "Қазақша");
        m.put("ky", "Кыргызча");
        m.put("hy", "Հայերեն");
        m.put("ka", "ქართული");
        m.put("hu", "Magyar");
        m.put("fi", "Suomi");
        m.put("et", "Eesti");
        m.put("ro", "Română");
        m.put("sq", "Shqip");
        m.put("bg", "Български");
        m.put("sr", "Српски");
        m.put("sr_latn", "Srpski");
        m.put("hr", "Hrvatski");
        m.put("bs", "Bosanski");
        m.put("sl", "Slovenščina");
        m.put("mk", "Македонски");
        m.put("be", "Беларуская");
        m.put("bn", "বাংলা");
        return Collections.unmodifiableMap(m);
    }

    // ===== QUERIES =====
    public static List<ModelSpec> allModels() {
        return MODELS;
    }

    public static ModelSpec findByFileName(String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) {
            return null;
        }
        String normalized = fileName.trim();
        if (normalized.endsWith(".gz")) {
            normalized = normalized.substring(0, normalized.length() - 3);
        }
        for (ModelSpec spec : MODELS) {
            if (spec.fileName.equalsIgnoreCase(normalized)) {
                return spec;
            }
        }
        return null;
    }

    public static ModelSpec findBestSpecForLanguage(String rawLanguageTag) {
        String normalized = normalizeLanguageCode(rawLanguageTag);
        if (normalized == null) {
            return null;
        }
        // Prefer exact match first.
        for (ModelSpec spec : MODELS) {
            for (String code : spec.languageCodes) {
                if (code.equalsIgnoreCase(normalized)) {
                    return spec;
                }
            }
        }
        // Then match by base language subtag.
        String base = baseSubtag(normalized);
        for (ModelSpec spec : MODELS) {
            for (String code : spec.languageCodes) {
                if (baseSubtag(code).equalsIgnoreCase(base)) {
                    return spec;
                }
            }
        }
        return null;
    }

    /**
     * Normalizes Android/Gboard BCP-47 language tags (e.g. {@code fa-IR}, {@code en_US},
     * {@code zh-Hant-TW}, {@code ckb}, {@code in-ID}) to TinyASR model language codes.
     */
    public static String normalizeLanguageCode(String rawTag) {
        if (rawTag == null) {
            return null;
        }
        String cleaned = rawTag.trim().replace('_', '-');
        if (cleaned.isEmpty()) {
            return null;
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.equals("iw") || lower.startsWith("iw-")) {
            return "he";
        }
        if (lower.equals("in") || lower.startsWith("in-")) {
            return "id";
        }
        if (lower.equals("ckb") || lower.startsWith("ckb-") || lower.startsWith("ku-arab")
                || lower.equals("ku-sorani") || lower.startsWith("ku-iq") || lower.startsWith("ku-ir")) {
            return "ku-Sorani";
        }
        if (lower.equals("kmr") || lower.startsWith("kmr-") || lower.startsWith("ku-latn")
                || lower.equals("ku-kurmanji") || lower.equals("ku")) {
            return "ku-Kurmanji";
        }
        if (lower.startsWith("zh")) {
            if (lower.contains("hant") || lower.contains("-tw") || lower.contains("-hk") || lower.contains("-mo")) {
                return "zh-Hant";
            }
            return "zh-Hans";
        }
        if (lower.equals("nb") || lower.startsWith("nb-") || lower.equals("no") || lower.startsWith("no-bok")) {
            return "no-Bokmål";
        }
        if (lower.equals("nn") || lower.startsWith("nn-") || lower.startsWith("no-nyn")) {
            return "no-Nynorsk";
        }
        if (lower.equals("sr-latn") || lower.startsWith("sr-latn-") || lower.equals("sr_latn")) {
            return "sr_latn";
        }
        if (lower.startsWith("uz")) {
            if (lower.contains("cyrl")) {
                return "uz-Cyrl";
            }
            return "uz-Latn";
        }
        if (lower.startsWith("ar-")) {
            if (lower.startsWith("ar-eg")) return "ar-EG";
            if (lower.startsWith("ar-iq")) return "ar-IQ";
            if (lower.startsWith("ar-ma")) return "ar-MA";
            if (lower.startsWith("ar-dz")) return "ar-DZ";
            if (lower.startsWith("ar-tn")) return "ar-TN";
            if (lower.startsWith("ar-ly")) return "ar-LY";
            if (lower.startsWith("ar-sd")) return "ar-SD";
            if (lower.startsWith("ar-ye")) return "ar-YE";
            if (lower.startsWith("ar-mr")) return "ar-MR";
            if (lower.startsWith("ar-sa") || lower.startsWith("ar-ae")
                    || lower.startsWith("ar-kw") || lower.startsWith("ar-qa")
                    || lower.startsWith("ar-bh") || lower.startsWith("ar-om")) {
                return "ar-Gulf";
            }
            if (lower.startsWith("ar-lb") || lower.startsWith("ar-sy")
                    || lower.startsWith("ar-jo") || lower.startsWith("ar-ps")) {
                return "ar-Levantine";
            }
            return "ar";
        }
        if (lower.equals("pes") || lower.equals("prs") || lower.startsWith("fa-")) {
            return "fa";
        }
        int dash = lower.indexOf('-');
        return dash > 0 ? lower.substring(0, dash) : lower;
    }

    public static String baseSubtag(String code) {
        if (code == null) {
            return "";
        }
        String lower = code.trim().toLowerCase(Locale.ROOT);
        int sep = lower.indexOf('-');
        int under = lower.indexOf('_');
        if (sep < 0 || (under >= 0 && under < sep)) {
            sep = under;
        }
        return sep > 0 ? lower.substring(0, sep) : lower;
    }

    public static String displayNameForLanguage(String langCode) {
        if (langCode == null || langCode.isEmpty()) {
            return "";
        }
        String lower = langCode.toLowerCase(Locale.ROOT);
        String mapped = LANGUAGE_DISPLAY_NAMES.get(lower);
        if (mapped != null) {
            return mapped;
        }
        String baseMapped = LANGUAGE_DISPLAY_NAMES.get(baseSubtag(lower));
        if (baseMapped != null) {
            return baseMapped + " (" + langCode + ")";
        }
        return langCode.toUpperCase(Locale.ROOT);
    }

    public static List<String> downloadUrlsForAsset(String gzFileName, String customMirrorBaseUrl) {
        List<String> urls = new ArrayList<>(3);
        if (customMirrorBaseUrl != null && !customMirrorBaseUrl.trim().isEmpty()) {
            String trimmed = customMirrorBaseUrl.trim();
            if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
                if (!trimmed.endsWith("/")) {
                    trimmed = trimmed + "/";
                }
                urls.add(trimmed + gzFileName);
            }
        }
        urls.add(GITHUB_RAW_BASE + gzFileName);
        urls.add(HUGGINGFACE_BASE + gzFileName);
        return Collections.unmodifiableList(urls);
    }
}
