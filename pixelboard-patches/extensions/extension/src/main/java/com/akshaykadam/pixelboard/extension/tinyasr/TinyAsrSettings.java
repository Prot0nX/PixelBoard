/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.content.Context;
import android.content.SharedPreferences;

import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettings;

/**
 * Persistent configuration for TinyASR offline speech-to-text, stored in
 * PixelBoard's in-process {@link SharedPreferences} so changes take effect
 * immediately without restarting Gboard.
 */
public final class TinyAsrSettings {
    // ===== CONSTANTS =====
    public static final String ENGINE_TINYASR = "tinyasr";
    public static final String ENGINE_GBOARD = "gboard";
    public static final String LANG_AUTO = "auto";
    public static final String LANG_AUTO_AUDIO = "auto_audio";

    public static final String AUDIO_FOCUS_DUCK = "duck";
    public static final String AUDIO_FOCUS_PAUSE = "pause";
    public static final String AUDIO_FOCUS_OFF = "off";

    public static final int BEAM_ACCURATE = 4;
    public static final int BEAM_FAST = 1;
    public static final int DEFAULT_SILENCE_TIMEOUT_SEC = 8;
    public static final int MAX_SILENCE_TIMEOUT_SEC = 120;
    public static final int MAX_CUSTOM_VOCABULARY_LENGTH = 2000;

    static final String PREF_KEY_ENGINE = "tinyasr_voice_engine";
    static final String PREF_KEY_FALLBACK_TO_GBOARD = "tinyasr_fallback_to_gboard";
    static final String PREF_KEY_PREFERRED_LANGUAGE = "tinyasr_preferred_language";
    static final String PREF_KEY_SILENCE_TIMEOUT_SEC = "tinyasr_silence_timeout_sec";
    static final String PREF_KEY_BEAM_WIDTH = "tinyasr_beam_width";
    static final String PREF_KEY_PARAGRAPHING = "tinyasr_paragraphing_enabled";
    static final String PREF_KEY_LOW_CPU = "tinyasr_low_cpu_mode";
    static final String PREF_KEY_CUSTOM_MIRROR = "tinyasr_custom_mirror_url";
    static final String PREF_KEY_AUDIO_FOCUS_MODE = "tinyasr_audio_focus_mode";
    static final String PREF_KEY_NOISE_SUPPRESSION = "tinyasr_noise_suppression_enabled";
    static final String PREF_KEY_CUSTOM_VOCABULARY = "tinyasr_custom_vocabulary";

    private TinyAsrSettings() {
    }

    private static SharedPreferences prefs(Context context) {
        return context == null ? null : GboardPatchesSettings.preferences(context);
    }

    // ===== ENGINE =====
    public static String getVoiceEngine(Context context) {
        return getVoiceEngine(prefs(context));
    }

    public static String getVoiceEngine(SharedPreferences preferences) {
        if (preferences == null) {
            return ENGINE_TINYASR;
        }
        String raw = preferences.getString(PREF_KEY_ENGINE, ENGINE_TINYASR);
        return ENGINE_GBOARD.equals(raw) ? ENGINE_GBOARD : ENGINE_TINYASR;
    }

    public static boolean isTinyAsrEngineSelected(Context context) {
        return ENGINE_TINYASR.equals(getVoiceEngine(context));
    }

    public static void setVoiceEngine(Context context, String engine) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return;
        }
        String normalized = ENGINE_GBOARD.equals(engine) ? ENGINE_GBOARD : ENGINE_TINYASR;
        p.edit().putString(PREF_KEY_ENGINE, normalized).apply();
    }

    // ===== FALLBACK =====
    public static boolean isFallbackToGboardEnabled(Context context) {
        SharedPreferences p = prefs(context);
        return p == null || p.getBoolean(PREF_KEY_FALLBACK_TO_GBOARD, true);
    }

    public static void setFallbackToGboardEnabled(Context context, boolean enabled) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putBoolean(PREF_KEY_FALLBACK_TO_GBOARD, enabled).apply();
        }
    }

    // ===== LANGUAGE =====
    public static String getPreferredLanguage(Context context) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return LANG_AUTO;
        }
        String value = p.getString(PREF_KEY_PREFERRED_LANGUAGE, LANG_AUTO);
        return value == null || value.trim().isEmpty() ? LANG_AUTO : value.trim();
    }

    public static void setPreferredLanguage(Context context, String langCode) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return;
        }
        String cleaned = langCode == null || langCode.trim().isEmpty() ? LANG_AUTO : langCode.trim();
        p.edit().putString(PREF_KEY_PREFERRED_LANGUAGE, cleaned).apply();
    }

    public static boolean isAudioLanguageAutoDetectEnabled(Context context) {
        return LANG_AUTO_AUDIO.equals(getPreferredLanguage(context));
    }

    // ===== SILENCE TIMEOUT =====
    public static int getSilenceTimeoutSec(Context context) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return DEFAULT_SILENCE_TIMEOUT_SEC;
        }
        return clampSilenceTimeout(p.getInt(PREF_KEY_SILENCE_TIMEOUT_SEC, DEFAULT_SILENCE_TIMEOUT_SEC));
    }

    public static void setSilenceTimeoutSec(Context context, int seconds) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putInt(PREF_KEY_SILENCE_TIMEOUT_SEC, clampSilenceTimeout(seconds)).apply();
        }
    }

    static int clampSilenceTimeout(int seconds) {
        if (seconds < 0) {
            return 0;
        }
        return Math.min(seconds, MAX_SILENCE_TIMEOUT_SEC);
    }

    // ===== DECODING QUALITY =====
    public static int getBeamWidth(Context context) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return BEAM_ACCURATE;
        }
        int val = p.getInt(PREF_KEY_BEAM_WIDTH, BEAM_ACCURATE);
        return val == BEAM_FAST ? BEAM_FAST : BEAM_ACCURATE;
    }

    public static void setBeamWidth(Context context, int beam) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            int normalized = beam == BEAM_FAST ? BEAM_FAST : BEAM_ACCURATE;
            p.edit().putInt(PREF_KEY_BEAM_WIDTH, normalized).apply();
        }
    }

    public static boolean isParagraphingEnabled(Context context) {
        SharedPreferences p = prefs(context);
        return p == null || p.getBoolean(PREF_KEY_PARAGRAPHING, true);
    }

    public static void setParagraphingEnabled(Context context, boolean enabled) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putBoolean(PREF_KEY_PARAGRAPHING, enabled).apply();
        }
    }

    public static boolean isLowCpuModeEnabled(Context context) {
        SharedPreferences p = prefs(context);
        return p != null && p.getBoolean(PREF_KEY_LOW_CPU, false);
    }

    public static void setLowCpuModeEnabled(Context context, boolean enabled) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putBoolean(PREF_KEY_LOW_CPU, enabled).apply();
        }
    }

    // ===== AUDIO PIPELINE =====
    public static String getAudioFocusMode(Context context) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return AUDIO_FOCUS_DUCK;
        }
        return normalizeAudioFocusMode(p.getString(PREF_KEY_AUDIO_FOCUS_MODE, AUDIO_FOCUS_DUCK));
    }

    public static void setAudioFocusMode(Context context, String mode) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putString(PREF_KEY_AUDIO_FOCUS_MODE, normalizeAudioFocusMode(mode)).apply();
        }
    }

    static String normalizeAudioFocusMode(String raw) {
        if (AUDIO_FOCUS_PAUSE.equals(raw)) {
            return AUDIO_FOCUS_PAUSE;
        }
        if (AUDIO_FOCUS_OFF.equals(raw)) {
            return AUDIO_FOCUS_OFF;
        }
        return AUDIO_FOCUS_DUCK;
    }

    public static boolean isNoiseSuppressionEnabled(Context context) {
        SharedPreferences p = prefs(context);
        return p == null || p.getBoolean(PREF_KEY_NOISE_SUPPRESSION, true);
    }

    public static void setNoiseSuppressionEnabled(Context context, boolean enabled) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putBoolean(PREF_KEY_NOISE_SUPPRESSION, enabled).apply();
        }
    }

    // ===== CONTEXT BIASING VOCABULARY =====
    public static String getCustomVocabulary(Context context) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return "";
        }
        return sanitizeCustomVocabulary(p.getString(PREF_KEY_CUSTOM_VOCABULARY, ""));
    }

    public static void setCustomVocabulary(Context context, String vocabulary) {
        SharedPreferences p = prefs(context);
        if (p != null) {
            p.edit().putString(PREF_KEY_CUSTOM_VOCABULARY, sanitizeCustomVocabulary(vocabulary)).apply();
        }
    }

    static String sanitizeCustomVocabulary(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_CUSTOM_VOCABULARY_LENGTH) {
            trimmed = trimmed.substring(0, MAX_CUSTOM_VOCABULARY_LENGTH).trim();
        }
        return trimmed;
    }

    // ===== MIRROR =====
    public static String getCustomMirrorUrl(Context context) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return "";
        }
        String raw = p.getString(PREF_KEY_CUSTOM_MIRROR, "");
        return sanitizeMirrorUrl(raw);
    }

    public static boolean setCustomMirrorUrl(Context context, String url) {
        SharedPreferences p = prefs(context);
        if (p == null) {
            return false;
        }
        String trimmed = url == null ? "" : url.trim();
        if (trimmed.isEmpty()) {
            p.edit().putString(PREF_KEY_CUSTOM_MIRROR, "").apply();
            return true;
        }
        String sanitized = sanitizeMirrorUrl(trimmed);
        if (sanitized.isEmpty()) {
            return false;
        }
        p.edit().putString(PREF_KEY_CUSTOM_MIRROR, sanitized).apply();
        return true;
    }

    static String sanitizeMirrorUrl(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return TinyAsrModelCatalog.isAllowedMirrorUrl(trimmed) ? trimmed : "";
    }
}
