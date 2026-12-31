/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Authoritative catalog of TinyASR models (75 languages) and support assets
 * ({@code silero_vad.onnx}, {@code tinypar.tpar}, {@code tinylid.bin}), pinned
 * to upstream {@code dkaraush/tinyasr} commit {@value #UPSTREAM_COMMIT} with
 * dual-source cryptographic integrity digests (HuggingFace SHA-256 and GitHub
 * pinned Git Blob SHA-1).
 */
public final class TinyAsrModelCatalog {
    // ===== CONFIGURATION =====
    public static final String UPSTREAM_COMMIT = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84";
    public static final String VAD_FILE_NAME = "silero_vad.onnx";
    public static final String VAD_GZ_NAME = "silero_vad.onnx.gz";
    public static final String PARA_FILE_NAME = "tinypar.tpar";
    public static final String PARA_GZ_NAME = "tinypar.tpar.gz";
    public static final String TINYLID_FILE_NAME = "tinylid.bin";
    public static final String TINYLID_GZ_NAME = "tinylid.bin.gz";
    public static final float TINYLID_DOWNLOAD_MB = 3.7f;
    public static final String DEFAULT_BUNDLED_MODEL_FILE = "fa.tzf";
    public static final String DEFAULT_BUNDLED_LANG_CODE = "fa";

    private static final String GITHUB_RAW_BASE =
            "https://raw.githubusercontent.com/dkaraush/tinyasr/" + UPSTREAM_COMMIT + "/models/";
    private static final String GITHUB_MEDIA_BASE =
            "https://media.githubusercontent.com/media/dkaraush/tinyasr/" + UPSTREAM_COMMIT + "/models/";
    private static final String HUGGINGFACE_BASE =
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/";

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

    /**
     * Pinned integrity metadata for an upstream compressed {@code .gz} model asset.
     * Supports verifying downloads from either HuggingFace (LFS SHA-256) or pinned
     * GitHub commit {@value #UPSTREAM_COMMIT} (Git Blob SHA-1), accounting for minor
     * gzip header filename differences on some upstream mirrors.
     */
    public static final class AssetIntegrity {
        public final String gzFileName;
        public final long hfBytes;
        public final String hfSha256;
        public final long ghBytes;
        public final String gitBlobSha1;

        public AssetIntegrity(
                String gzFileName,
                long hfBytes,
                String hfSha256,
                long ghBytes,
                String gitBlobSha1) {
            this.gzFileName = gzFileName;
            this.hfBytes = hfBytes;
            this.hfSha256 = hfSha256;
            this.ghBytes = ghBytes;
            this.gitBlobSha1 = gitBlobSha1;
        }

        public boolean matches(long fileBytes, String actualSha256, String actualGitBlobSha1) {
            if (hfSha256 != null && !hfSha256.isEmpty()
                    && hfBytes == fileBytes
                    && hfSha256.equalsIgnoreCase(actualSha256)) {
                return true;
            }
            return gitBlobSha1 != null && !gitBlobSha1.isEmpty()
                    && ghBytes == fileBytes
                    && gitBlobSha1.equalsIgnoreCase(actualGitBlobSha1);
        }
    }

    // ===== CATALOG =====
    private static final List<ModelSpec> MODELS = buildCatalog();
    private static final Map<String, String> LANGUAGE_DISPLAY_NAMES = buildLanguageNames();
    private static final Map<String, AssetIntegrity> ASSET_INTEGRITY = buildIntegrityMap();

    private TinyAsrModelCatalog() {
    }

    private static List<ModelSpec> buildCatalog() {
        List<ModelSpec> list = new ArrayList<>();
        // Default bundled Persian v2 model (ZWNJ-preserving, colloquial + English code-switching)
        list.add(spec("fa.tzf", "فارسی / Persian (v2)", 34.2f, true, "fa"));
        list.add(spec("en-ru-uk.tzf", "English, Russian, Ukrainian", 31.9f, false, "en", "ru", "uk"));
        list.add(spec("ar.tzf", "العربية / Arabic (Standard + 11 dialects)", 29.8f, false,
                "ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA",
                "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR"));
        list.add(spec("tr-az.tzf", "Türkçe, Azərbaycan / Turkish, Azerbaijani", 29.9f, false, "tr", "az"));
        list.add(spec("fr-de.tzf", "Français, Deutsch / French, German", 30.8f, false, "fr", "de"));
        list.add(spec("en-es-it-pt.tzf", "Español, Italiano, Português", 30.7f, false, "es", "it", "pt"));
        list.add(spec("ku.tzf", "کوردی / Kurdish (Sorani, Kurmanji)", 35.1f, false, "ku-Sorani", "ku-Kurmanji"));
        list.add(spec("zh.tzf", "中文 / Chinese (Simplified, Traditional)", 35.5f, false, "zh-Hans", "zh-Hant"));
        list.add(spec("ja.tzf", "日本語 / Japanese", 37.0f, false, "ja", "ja-Hira", "ja-Kana"));
        list.add(spec("ko.tzf", "한국어 / Korean", 36.0f, false, "ko"));
        list.add(spec("hi-mr-ur.tzf", "हिन्दी, मराठी, اردو / Hindi, Marathi, Urdu", 30.4f, false,
                "hi", "hi-Deva", "mr", "mr-Deva", "ur"));
        list.add(spec("id-ms.tzf", "Indonesian, Malay", 29.9f, false, "id", "ms"));
        list.add(spec("pl-cs-sk.tzf", "Polish, Czech, Slovak", 30.3f, false, "pl", "cs", "sk"));
        list.add(spec("nl-sv-no-da-is-af.tzf", "Dutch, Swedish, Norwegian, Danish, Icelandic, Afrikaans", 36.5f, false,
                "nl", "sv", "no-Bokmål", "no-Nynorsk", "da", "is", "af"));
        list.add(spec("bg-sr-hr-bs-sl-mk.tzf", "Bulgarian, Serbian, Croatian, Bosnian, Slovenian, Macedonian", 35.1f, false,
                "bg", "sr", "sr_latn", "hr", "bs", "sl", "mk"));
        list.add(spec("uz.tzf", "Oʻzbekcha / Uzbek", 32.6f, false, "uz-Latn", "uz-Latin-Russian", "uz-Cyrl"));
        list.add(spec("vi.tzf", "Tiếng Việt / Vietnamese", 35.1f, false, "vi"));
        list.add(spec("he.tzf", "עברית / Hebrew", 36.0f, false, "he"));
        list.add(spec("el.tzf", "Ελληνικά / Greek", 34.2f, false, "el"));
        list.add(spec("hu-fi-et.tzf", "Hungarian, Finnish, Estonian", 36.0f, false, "hu", "fi", "et"));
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
        list.add(spec("tk.tzf", "Türkmençe / Turkmen", 35.1f, false, "tk"));
        list.add(spec("am.tzf", "Amharic", 35.0f, false, "am"));
        list.add(spec("be.tzf", "Belarusian", 35.1f, false, "be"));
        list.add(spec("my.tzf", "Burmese", 34.2f, false, "my"));
        list.add(spec("en-km.tzf", "Khmer", 28.7f, false, "km"));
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

    private static Map<String, AssetIntegrity> buildIntegrityMap() {
        Map<String, AssetIntegrity> m = new HashMap<>(64);
        putIntegrity(m, "am.tzf.gz", 36730123L, "51a75b6df8bdc1b1d220015c5a9849499dfe63b8e1c59b7e9d4fa5777f6bb827", 36730123L, "16a7dd25be899759c681947841406842d7687f32");
        putIntegrity(m, "ar.tzf.gz", 31288180L, "ab77dcb6a17fd2b4b0d0ecf1534f6b1147ab28dbabcd6e5a4c4340bdd5eeb4e3", 31288207L, "e5b5af55e1ffcb6a8810ac80c3f84070c519e02d");
        putIntegrity(m, "be.tzf.gz", 36771925L, "550c75a2e67f7d9a8f9a294a30d174ea3d4e6823035ce7905581f034c406f744", 36771925L, "4511fad2161cfce94c09f848f9a7ce9930f0c2af");
        putIntegrity(m, "bg-sr-hr-bs-sl-mk.tzf.gz", 36792910L, "5a0818f88129b4ca15a6e5684901329a056661d9b8b8025d69ac8bb242d9d189", 36792926L, "b9ac452fb4267758da0232cb4420d6fa2fa7e804");
        putIntegrity(m, "bn.tzf.gz", 35834382L, "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791", 35834382L, "ee34ebaeaf5d2688142e9a1fb9daab21744f19a0");
        putIntegrity(m, "el.tzf.gz", 35845004L, "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361", 35845004L, "5818dac493899ecc51719473660717419e3ff072");
        putIntegrity(m, "en-es-it-pt.tzf.gz", 32201841L, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20", 32201841L, "fa7fd4dd5521159511303a93b307cef17dfbd7b7");
        putIntegrity(m, "en-fa.tzf.gz", 30111631L, "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411", 30111631L, "7e05ada18689b74815f301c02157c898bbd855a5");
        putIntegrity(m, "en-km.tzf.gz", 30127841L, "3c967ecf85208ef859f8610084df306b844f01a82f072aeda1413f960774d590", 30127841L, "d27d2c9df9ecf6fdb60a7a4f5a08e22a402c2264");
        putIntegrity(m, "en-ru-uk.tzf.gz", 33400935L, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53", 33400935L, "b3c9fc7d8f0270eaeae847dfb85d43e81450308f");
        putIntegrity(m, "fa.tzf.gz", 35815690L, "88dce8f9af55e337f325834222808017fe5764a35e5a8ac52375b4779808e71f", 35815700L, "548616f1c77cf1bc24e23b851b1d4f83310f2871");
        putIntegrity(m, "fr-de.tzf.gz", 32274593L, "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226", 32274593L, "12ade73014b8d33d2b7b12fa23b8e8fd5e9180e0");
        putIntegrity(m, "gu-bn-pa-si-or-as.tzf.gz", 38290793L, "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d", 38290793L, "55dd275c1bdfaf5ed1d01f5681bac8d145a0c1f2");
        putIntegrity(m, "he.tzf.gz", 37799563L, "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365", 37799563L, "31950e1a4d12af7f8964f91aefaf7d0b8449eb45");
        putIntegrity(m, "hi-mr-ur.tzf.gz", 31845582L, "e3e961db0dfb0fc7508b70015280a1e7aae97d5a458840ca08b7d475e59a94ed", 31845599L, "27176a4e7ca0cb5f1b4fe709a5c60c257c372aeb");
        putIntegrity(m, "hu-fi-et.tzf.gz", 37774766L, "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353", 37774766L, "06470ed242f8447ce4fbd9ff5474ab6a1bc18161");
        putIntegrity(m, "id-ms.tzf.gz", 31307736L, "5f4dc3a9a59b4ffbac3dfcef3cbd487c1859cb3967f38c1400e7a85230ae7eac", 31307751L, "e62b09365ba24bfeb475a8704dd6c37104669bf6");
        putIntegrity(m, "ja.tzf.gz", 38764152L, "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7", 38764152L, "72c82e4d2acc91d8a00adabec8f50d2e7c1266e4");
        putIntegrity(m, "ka-hy.tzf.gz", 36813389L, "28977ea8f4dae34968e1bc8f717dc8c34773fdbad97e5991c4fa369e22e5d73b", 36813389L, "912d07579523bce90740b97f6c34507873ecd3dd");
        putIntegrity(m, "kk-ky.tzf.gz", 37766858L, "9af0bc3bb49824d7c5e02a9f81118b19d5d8984af75479a8ab18e8e0ccc7bd12", 37766871L, "2c7ee4f5d434a94861f4b47bc2fa406a59605ee1");
        putIntegrity(m, "ko.tzf.gz", 37771646L, "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0", 37771646L, "f9bdfb76ffc02fc10a2ae16b1b759f62f5679b08");
        putIntegrity(m, "ku.tzf.gz", 36787158L, "142e1985f19571e75761fecd7d40d27d67f6c21090e4245cdebbb28205b08ae8", 36787172L, "de6b8d4792a4e1aaaba0ccf8cc228ff0fa72f65a");
        putIntegrity(m, "lt-lv.tzf.gz", 36807639L, "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991", 36807639L, "86b59bf69fd4cba0d93dbf651f8c6f20320f57d8");
        putIntegrity(m, "mn.tzf.gz", 36715471L, "4ad0c074a4996f2e7de27a96504b5967fb53dc218b1c701c7c7b34d87f50f295", 36715471L, "a41a44c3da359041fa0ba9e0a9220cd4bd11a799");
        putIntegrity(m, "my.tzf.gz", 35838550L, "d0deec7b8c745e5f66424c3b98e745d300b0c5f881372a040216dfcbdffda7ce", 35838550L, "43675ed1906ef782fd3e6638925d9512b7a50d9a");
        putIntegrity(m, "nl-sv-no-da-is-af.tzf.gz", 38278216L, "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234", 38278216L, "3899856af968762647f00c6d296a93497e87b93b");
        putIntegrity(m, "pl-cs-sk.tzf.gz", 31813763L, "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd", 31813790L, "793fdfaa21522e330f0e2d62b8bd8154be4d40df");
        putIntegrity(m, "ro-sq.tzf.gz", 36809390L, "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91", 36809390L, "46092b338d97dc2892daa5025f33ea5ce5cccf6c");
        putIntegrity(m, "silero_vad.onnx.gz", 1936861L, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13", 1936861L, "a7c248644718ed29544de783889463a292995045");
        putIntegrity(m, "ta-te-kn-ml.tzf.gz", 38749394L, "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853", 38749394L, "023013fca051f4992c716fc187a42eb3ffd15deb");
        putIntegrity(m, "tg.tzf.gz", 36742394L, "362f72d70df36b7c7dfeb78b440165d2c3035468dcb39eed0997aa371ebe2f69", 36742404L, "4890e8659d226ac50c34392eb592f522c1387aa7");
        putIntegrity(m, "th-lo.tzf.gz", 36804870L, "0293cfe94a3a344c308365e348570427d6436f7bcc737da961d69eedc4c2b7d8", 36804890L, "63c26a1290c918b402e7cb198f3a9e934bc73ff5");
        putIntegrity(m, "tinylid.bin.gz", 3877996L, "40237963d6012b31ac8a62a3efe887f0a1a1a07ed6dd99bf0b3e48b739029876", 3878012L, "80dfd7679551ab9c2e8e4319e77810aeadea3dd8");
        putIntegrity(m, "tinypar.tpar.gz", 714826L, "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50", 714848L, "32979b5bb15f2d83da7d5de3a78cd2c402d41011");
        putIntegrity(m, "tk.tzf.gz", 36778359L, "17c8a03f92f6a80f3d20536fea81b685b8fe801f7b2226c767cf0f27fb27c967", 36778359L, "4747052681da3087fc354083ac8924fad98e2e24");
        putIntegrity(m, "tr-az.tzf.gz", 31313496L, "8c24de3262e4615cb0734a32be7ebf9e48eaddf60d9a9bfd4f95d16bb0691a78", 31313514L, "1aaa2c366bd33dc6d269f126d5704a2b4aecc2c7");
        putIntegrity(m, "tt-ba.tzf.gz", 37754681L, "3417ec872ce7cd9fff0935534a01d788d05b66d5c3e1b6c84f2b46d020442052", 37754690L, "a1416247f9cfb009222f5ae4fe6ee2463b132fdb");
        putIntegrity(m, "uz.tzf.gz", 34192838L, "28593eb4d94907077162a508c3953913e25ee1ae7e1c49888812e86e4a955546", 34192850L, "c401f86636f691edb358866ac1deafed68cc812f");
        putIntegrity(m, "vi.tzf.gz", 36794068L, "57435cb0ccc03aabd571b15fe550dcb5474f7abc75d4e7f541aaa7d5cf6d25fe", 36794081L, "eeb9ddeb0ea627bf6e808eb1381d3c5a2d6fd790");
        putIntegrity(m, "yue.tzf.gz", 39728127L, "8e7cce5aed5c546930259bb7f0eb5073b72194c2a403775b5b30e00c32fec29e", 39728127L, "072482a3ba57013df0d1028769ff7af8dfa1e42d");
        putIntegrity(m, "zh.tzf.gz", 37248428L, "533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59", 37248441L, "ba43ae0609a817720c61a403bf7f7dd3039740b4");
        return Collections.unmodifiableMap(m);
    }

    private static void putIntegrity(
            Map<String, AssetIntegrity> map,
            String gzFileName,
            long hfBytes,
            String hfSha256,
            long ghBytes,
            String gitBlobSha1) {
        map.put(gzFileName.toLowerCase(Locale.ROOT),
                new AssetIntegrity(gzFileName, hfBytes, hfSha256, ghBytes, gitBlobSha1));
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

    public static AssetIntegrity integrityForAsset(String gzFileName) {
        if (gzFileName == null) {
            return null;
        }
        return ASSET_INTEGRITY.get(gzFileName.trim().toLowerCase(Locale.ROOT));
    }

    public static List<ModelSpec> searchModels(String query) {
        if (query == null || query.trim().isEmpty()) {
            return MODELS;
        }
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<ModelSpec> matched = new ArrayList<>();
        for (ModelSpec spec : MODELS) {
            if (spec.displayName.toLowerCase(Locale.ROOT).contains(needle)
                    || spec.fileName.toLowerCase(Locale.ROOT).contains(needle)) {
                matched.add(spec);
                continue;
            }
            for (String code : spec.languageCodes) {
                if (code.toLowerCase(Locale.ROOT).contains(needle)
                        || displayNameForLanguage(code).toLowerCase(Locale.ROOT).contains(needle)) {
                    matched.add(spec);
                    break;
                }
            }
        }
        return Collections.unmodifiableList(matched);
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
        for (ModelSpec spec : MODELS) {
            for (String code : spec.languageCodes) {
                if (code.equalsIgnoreCase(normalized)) {
                    return spec;
                }
            }
        }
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

    // ===== SECURITY & DOWNLOAD URLS =====
    /**
     * Enforces HTTPS for public mirrors while allowing cleartext HTTP strictly for
     * local loopback / RFC-1918 LAN hosts (e.g. {@code http://192.168.1.10:8080/models/}).
     */
    public static boolean isAllowedMirrorUrl(String url) {
        if (url == null) {
            return false;
        }
        String trimmed = url.trim();
        if (trimmed.isEmpty() || trimmed.length() > 512) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return false;
            }
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) {
                return false;
            }
            String schemeLower = scheme.toLowerCase(Locale.ROOT);
            if ("https".equals(schemeLower)) {
                return true;
            }
            if ("http".equals(schemeLower)) {
                return isLocalLanHost(host);
            }
            return false;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    static boolean isLocalLanHost(String rawHost) {
        if (rawHost == null || rawHost.isEmpty()) {
            return false;
        }
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if ("localhost".equals(host)
                || "::1".equals(host)
                || host.endsWith(".local")
                || host.endsWith(".lan")) {
            return true;
        }
        String[] parts = host.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) {
                return false;
            }
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) {
                    return false;
                }
                octets[i] = v;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        // 127.0.0.0/8 (loopback), 10.0.0.0/8, 192.168.0.0/16, 172.16.0.0/12
        if (octets[0] == 127 || octets[0] == 10) {
            return true;
        }
        if (octets[0] == 192 && octets[1] == 168) {
            return true;
        }
        return octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31;
    }

    public static List<String> downloadUrlsForAsset(String gzFileName, String customMirrorBaseUrl) {
        List<String> urls = new ArrayList<>(4);
        if (isAllowedMirrorUrl(customMirrorBaseUrl)) {
            String trimmed = customMirrorBaseUrl.trim();
            if (!trimmed.endsWith("/")) {
                trimmed = trimmed + "/";
            }
            urls.add(trimmed + gzFileName);
        }
        urls.add(GITHUB_RAW_BASE + gzFileName);
        urls.add(HUGGINGFACE_BASE + gzFileName);
        urls.add(GITHUB_MEDIA_BASE + gzFileName);
        return Collections.unmodifiableList(urls);
    }
}
