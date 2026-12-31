/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Parses UTF-8 JSON event arrays produced by {@code tinyasr_session_push} and
 * {@code tinyasr_session_finish} and formats word sequences identically to
 * upstream {@code tinyasr} (handling {@code join=true} and {@code tinypar}
 * paragraph line-break tokens).
 */
public final class TinyAsrEventParser {

    // ===== TYPES =====
    public static final class WordToken {
        public final String text;
        public final boolean join;

        public WordToken(String text, boolean join) {
            this.text = text == null ? "" : text;
            this.join = join;
        }
    }

    public static final class ParsedBatch {
        public final List<WordToken> committedWords;
        public final List<WordToken> replacedWords;
        public final boolean hasReplace;
        public final List<WordToken> partialOpen;
        public final List<WordToken> partialTail;
        public final boolean hasPartial;
        public final boolean hasEou;
        public final float eouProbability;

        public ParsedBatch(
                List<WordToken> committedWords,
                List<WordToken> replacedWords,
                boolean hasReplace,
                List<WordToken> partialOpen,
                List<WordToken> partialTail,
                boolean hasPartial,
                boolean hasEou,
                float eouProbability) {
            this.committedWords = Collections.unmodifiableList(committedWords);
            this.replacedWords = Collections.unmodifiableList(replacedWords);
            this.hasReplace = hasReplace;
            this.partialOpen = Collections.unmodifiableList(partialOpen);
            this.partialTail = Collections.unmodifiableList(partialTail);
            this.hasPartial = hasPartial;
            this.hasEou = hasEou;
            this.eouProbability = eouProbability;
        }

        public boolean hasSpeechActivity() {
            return !committedWords.isEmpty() || hasReplace
                    || !partialOpen.isEmpty() || !partialTail.isEmpty();
        }
    }

    private TinyAsrEventParser() {
    }

    // ===== CORE LOGIC =====
    public static ParsedBatch parse(String json) {
        List<WordToken> committed = new ArrayList<>();
        List<WordToken> replaced = new ArrayList<>();
        boolean hasReplace = false;
        List<WordToken> partialOpen = new ArrayList<>();
        List<WordToken> partialTail = new ArrayList<>();
        boolean hasPartial = false;
        boolean hasEou = false;
        float eouProb = 0f;

        if (json == null || json.trim().isEmpty()) {
            return new ParsedBatch(committed, replaced, false, partialOpen, partialTail, false, false, 0f);
        }

        try {
            JSONArray events = new JSONArray(json);
            for (int i = 0; i < events.length(); i++) {
                JSONObject ev = events.optJSONObject(i);
                if (ev == null) {
                    continue;
                }
                String type = ev.optString("type", "");
                if ("commit".equals(type)) {
                    readWords(ev.optJSONArray("words"), committed);
                    // Commit supersedes any prior partial in this batch.
                    partialOpen.clear();
                    partialTail.clear();
                    hasPartial = false;
                } else if ("replace".equals(type)) {
                    replaced.clear();
                    readWords(ev.optJSONArray("words"), replaced);
                    hasReplace = true;
                    committed.clear();
                    partialOpen.clear();
                    partialTail.clear();
                    hasPartial = false;
                } else if ("partial".equals(type)) {
                    partialOpen.clear();
                    partialTail.clear();
                    readWords(ev.optJSONArray("open"), partialOpen);
                    readWords(ev.optJSONArray("tail"), partialTail);
                    hasPartial = true;
                } else if ("eou".equals(type)) {
                    hasEou = true;
                    eouProb = (float) ev.optDouble("p", 0.0);
                }
            }
        } catch (JSONException ignored) {
            // Malformed native event payloads must never crash the IME process.
        }

        return new ParsedBatch(
                committed,
                replaced,
                hasReplace,
                partialOpen,
                partialTail,
                hasPartial,
                hasEou,
                eouProb);
    }

    /**
     * Joins a list of {@link WordToken} items into display/editor text.
     *
     * @param words tokens to format
     * @param prependSpaceIfUnjoined when true, inserts a leading space before the first token
     *                               if it is neither a newline nor {@code join=true}
     */
    public static String formatWords(List<WordToken> words, boolean prependSpaceIfUnjoined) {
        if (words == null || words.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean needsBoundaryCheck = prependSpaceIfUnjoined;
        boolean prevEndedWithWhitespace = false;

        for (int i = 0; i < words.size(); i++) {
            WordToken token = words.get(i);
            String text = token.text;
            if (text.isEmpty()) {
                continue;
            }
            if ("\n".equals(text) || "\n\n".equals(text)) {
                sb.append(text);
                needsBoundaryCheck = false;
                prevEndedWithWhitespace = true;
                continue;
            }
            boolean hasPrior = sb.length() > 0 || needsBoundaryCheck;
            if (hasPrior && !token.join && !prevEndedWithWhitespace) {
                sb.append(' ');
            }
            sb.append(text);
            needsBoundaryCheck = false;
            char lastChar = text.charAt(text.length() - 1);
            prevEndedWithWhitespace = Character.isWhitespace(lastChar);
        }
        return sb.toString();
    }

    public static String formatPartial(
            List<WordToken> open,
            List<WordToken> tail,
            boolean hasExistingPriorText) {
        List<WordToken> combined = new ArrayList<>(
                (open == null ? 0 : open.size()) + (tail == null ? 0 : tail.size()));
        if (open != null) {
            combined.addAll(open);
        }
        if (tail != null) {
            combined.addAll(tail);
        }
        return formatWords(combined, hasExistingPriorText);
    }

    // ===== HELPERS =====
    private static void readWords(JSONArray array, List<WordToken> out) {
        if (array == null) {
            return;
        }
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            String text = obj.optString("text", "");
            boolean join = obj.optBoolean("join", false);
            if (!text.isEmpty()) {
                out.add(new WordToken(text, join));
            }
        }
    }
}
