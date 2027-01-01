/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.util.Log;
import android.view.inputmethod.InputConnection;

/**
 * Manages live dictation text updates inside an Android {@link InputConnection}
 * using verified common-prefix diffing ({@code deleteSurroundingText} + {@code commitText})
 * instead of fragile multi-word {@code setComposingText} spans.
 *
 * <p>Many Android rich-text editors (e.g., Telegram, Samsung Notes, WebViews) and Gboard's
 * own selection observer prematurely drop composing spans whenever spaces or punctuation are
 * inserted, causing repeated {@code setComposingText} calls to append duplicate sentences.
 * Tracking the exact live tail and replacing only the diverging suffix eliminates duplication
 * across all Android editors while keeping live streaming preview flicker-free.</p>
 */
final class TinyAsrEditorSession {
    private static final String TAG = "PixelBoardTinyASR";

    private final StringBuilder sessionCommitted = new StringBuilder();
    private String activePartial = "";
    private String lastDictatedText = "";

    private boolean sessionStarted;
    private boolean sessionLeadingSpaceComputed;
    private boolean sessionNeedsLeadingSpace;
    private boolean segmentLeadingSpaceComputed;
    private boolean segmentNeedsLeadingSpace;
    private boolean livePartialFallbackOnly;

    void resetForNewSession() {
        sessionCommitted.setLength(0);
        activePartial = "";
        sessionStarted = false;
        sessionLeadingSpaceComputed = false;
        sessionNeedsLeadingSpace = false;
        segmentLeadingSpaceComputed = false;
        segmentNeedsLeadingSpace = false;
        livePartialFallbackOnly = false;
    }

    String getLastDictatedText() {
        return lastDictatedText;
    }

    boolean hasUndoableText() {
        return sessionCommitted.length() > 0 || !lastDictatedText.isEmpty();
    }

    boolean isLivePartialFallbackOnly() {
        return livePartialFallbackOnly;
    }

    /**
     * Applies a parsed TinyASR event batch to the active editor.
     *
     * @return the latest human-readable preview snippet for the floating voice overlay, or null
     */
    String applyBatch(InputConnection ic, TinyAsrEventParser.ParsedBatch batch, boolean isFinal) {
        if (ic == null || batch == null) {
            return null;
        }
        String previewForOverlay = null;
        try {
            ic.beginBatchEdit();
            if (!sessionStarted) {
                ic.finishComposingText();
                sessionStarted = true;
            }
            if (!sessionLeadingSpaceComputed) {
                sessionNeedsLeadingSpace = needsSpaceBeforeCursor(ic);
                sessionLeadingSpaceComputed = true;
            }

            if (batch.hasReplace) {
                // Full-context paragraphing replace emitted by tinypar on finish.
                // Diff against the combined committed + active partial text in one single operation.
                String currentInEditor = sessionCommitted.toString() + activePartial;
                String fullFormatted = TinyAsrEventParser.formatWords(
                        batch.replacedWords, sessionNeedsLeadingSpace);
                if (replaceTailSafely(ic, currentInEditor, fullFormatted)) {
                    sessionCommitted.setLength(0);
                    sessionCommitted.append(fullFormatted);
                    lastDictatedText = sessionCommitted.toString();
                    activePartial = "";
                } else if (currentInEditor.isEmpty() && !fullFormatted.isEmpty()) {
                    ic.commitText(fullFormatted, 1);
                    sessionCommitted.append(fullFormatted);
                    lastDictatedText = sessionCommitted.toString();
                    activePartial = "";
                }
                segmentLeadingSpaceComputed = false;
                livePartialFallbackOnly = false;
                previewForOverlay = fullFormatted.trim();
                return previewForOverlay.isEmpty() ? null : previewForOverlay;
            }

            if (!batch.committedWords.isEmpty()) {
                ensureSegmentLeadingSpace(ic);
                String committed = TinyAsrEventParser.formatWords(
                        batch.committedWords, segmentNeedsLeadingSpace);
                if (!committed.isEmpty()) {
                    if (activePartial.isEmpty()) {
                        ic.commitText(committed, 1);
                    } else if (!replaceTailSafely(ic, activePartial, committed)) {
                        // Cursor moved or editor rejected tail verification; commit only what is not already typed.
                        if (!committed.equals(activePartial)) {
                            ic.commitText(committed, 1);
                        }
                    }
                    sessionCommitted.append(committed);
                    lastDictatedText = sessionCommitted.toString();
                    previewForOverlay = committed.trim();
                } else {
                    clearActivePartialInternal(ic);
                }
                activePartial = "";
                segmentLeadingSpaceComputed = false;
                livePartialFallbackOnly = false;
            }

            if (batch.hasPartial && !isFinal) {
                ensureSegmentLeadingSpace(ic);
                String desiredPartial = TinyAsrEventParser.formatPartial(
                        batch.partialOpen, batch.partialTail, segmentNeedsLeadingSpace);
                if (!desiredPartial.isEmpty()) {
                    previewForOverlay = desiredPartial.trim();
                    if (!livePartialFallbackOnly) {
                        if (replaceTailSafely(ic, activePartial, desiredPartial)) {
                            activePartial = desiredPartial;
                        } else {
                            // Editor did not return matching text before cursor; avoid ever duplicating text.
                            livePartialFallbackOnly = true;
                        }
                    }
                } else {
                    clearActivePartialInternal(ic);
                }
            } else if (isFinal) {
                // If session finished with an un-committed partial still sitting in editor, keep it cleanly
                // tracked as committed rather than leaving orphaned state.
                if (!activePartial.isEmpty()) {
                    sessionCommitted.append(activePartial);
                    lastDictatedText = sessionCommitted.toString();
                    activePartial = "";
                }
                segmentLeadingSpaceComputed = false;
                livePartialFallbackOnly = false;
            }
        } catch (Throwable throwable) {
            Log.w(TAG, "Failed applying TinyASR editor update", throwable);
        } finally {
            try {
                ic.endBatchEdit();
            } catch (Throwable ignored) {
            }
        }
        return (previewForOverlay != null && !previewForOverlay.isEmpty()) ? previewForOverlay : null;
    }

    /** Removes any in-progress uncommitted partial text when the user cancels dictation. */
    void cancelAndClearPartial(InputConnection ic) {
        if (ic == null || activePartial.isEmpty()) {
            activePartial = "";
            segmentLeadingSpaceComputed = false;
            livePartialFallbackOnly = false;
            return;
        }
        try {
            ic.beginBatchEdit();
            clearActivePartialInternal(ic);
        } catch (Throwable ignored) {
        } finally {
            try {
                ic.endBatchEdit();
            } catch (Throwable ignored) {
            }
        }
        segmentLeadingSpaceComputed = false;
        livePartialFallbackOnly = false;
    }

    /** Undoes the text inserted during the current or most recent dictation session. */
    boolean undoLastDictation(InputConnection ic) {
        if (ic == null) {
            return false;
        }
        try {
            ic.beginBatchEdit();
            clearActivePartialInternal(ic);
            String target = sessionCommitted.length() > 0
                    ? sessionCommitted.toString() : lastDictatedText;
            if (target == null || target.isEmpty()) {
                return false;
            }
            if (matchesTextBeforeCursor(ic, target)) {
                ic.deleteSurroundingText(target.length(), 0);
                sessionCommitted.setLength(0);
                lastDictatedText = "";
                segmentLeadingSpaceComputed = false;
                return true;
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                ic.endBatchEdit();
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    // ===== INTERNAL DIFFING HELPERS =====
    private void ensureSegmentLeadingSpace(InputConnection ic) {
        if (!segmentLeadingSpaceComputed) {
            segmentNeedsLeadingSpace = needsSpaceBeforeCursor(ic);
            segmentLeadingSpaceComputed = true;
        }
    }

    private void clearActivePartialInternal(InputConnection ic) {
        if (activePartial.isEmpty()) {
            return;
        }
        if (matchesTextBeforeCursor(ic, activePartial)) {
            ic.deleteSurroundingText(activePartial.length(), 0);
        }
        activePartial = "";
    }

    private static boolean replaceTailSafely(
            InputConnection ic, String expectedCurrent, String desiredNext) {
        if (expectedCurrent.equals(desiredNext)) {
            return true;
        }
        int prefixLen = commonPrefixLength(expectedCurrent, desiredNext);
        int deleteCount = expectedCurrent.length() - prefixLen;
        String suffixToInsert = desiredNext.substring(prefixLen);

        if (deleteCount > 0) {
            String expectedTail = expectedCurrent.substring(prefixLen);
            if (!matchesTextBeforeCursor(ic, expectedTail)) {
                return false;
            }
            if (!ic.deleteSurroundingText(deleteCount, 0)) {
                return false;
            }
        }
        if (!suffixToInsert.isEmpty()) {
            ic.commitText(suffixToInsert, 1);
        }
        return true;
    }

    static int commonPrefixLength(String a, String b) {
        int limit = Math.min(a.length(), b.length());
        int i = 0;
        while (i < limit && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        // Never split a UTF-16 surrogate pair.
        if (i > 0 && i < a.length() && Character.isHighSurrogate(a.charAt(i - 1))) {
            i--;
        }
        return i;
    }

    private static boolean matchesTextBeforeCursor(InputConnection ic, String expected) {
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        try {
            CharSequence actual = ic.getTextBeforeCursor(expected.length(), 0);
            return actual != null && expected.contentEquals(actual);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean needsSpaceBeforeCursor(InputConnection ic) {
        try {
            CharSequence before = ic.getTextBeforeCursor(2, 0);
            if (before == null || before.length() == 0) {
                return false;
            }
            char last = before.charAt(before.length() - 1);
            return !Character.isWhitespace(last) && last != '(' && last != '[' && last != '{'
                    && last != '"' && last != '«' && last != '\u200C';
        } catch (Throwable ignored) {
            return false;
        }
    }
}
