/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.keyboard.KeyboardThemeColors;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

/**
 * Material 3 Expressive floating voice dictation bar rendered inside the IME
 * window above the keyboard without stealing editor focus.
 *
 * <p>Adapts to the active keyboard theme (dark/light), supports RTL locales,
 * displays real-time audio level feedback, and provides one-tap Stop, Language
 * switcher, Undo, Cancel, and Switch-to-Gboard/Rambler actions.</p>
 */
final class TinyAsrVoiceOverlay {

    interface Callbacks {
        void onStopRequested();
        void onCancelRequested();
        void onSwitchLanguageRequested();
        void onSwitchToGboardRequested();
        void onUndoRequested();
        void onOpenSettingsRequested();
    }

    private final Context context;
    private final Callbacks callbacks;
    private PopupWindow popup;
    private View pulseDot;
    private TextView statusLabel;
    private TextView languageChip;
    private TextView undoButton;
    private TextView stopButton;
    private boolean darkSurface;

    TinyAsrVoiceOverlay(Context context, Callbacks callbacks) {
        this.context = context;
        this.callbacks = callbacks;
    }

    boolean isShowing() {
        return popup != null && popup.isShowing();
    }

    boolean show(View anchorView, String activeLangCode, boolean canUndo) {
        if (anchorView == null || !anchorView.isAttachedToWindow()) {
            return false;
        }
        dismiss();

        Palette palette = resolvePalette(anchorView);
        darkSurface = palette.dark;

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        int padH = dp(12);
        int padV = dp(8);
        container.setPadding(padH, padV, padH, padV);

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(palette.surface);
        cardBg.setCornerRadius(dp(20));
        cardBg.setStroke(dp(1), palette.outline);
        container.setBackground(cardBg);
        container.setElevation(dp(6));

        // Top row: pulse indicator + status/transcript preview + Stop/Done + Cancel
        LinearLayout topRow = new LinearLayout(context);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        pulseDot = new View(context);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(palette.accent);
        pulseDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(12), dp(12));
        dotLp.setMarginEnd(dp(10));
        topRow.addView(pulseDot, dotLp);

        statusLabel = new TextView(context);
        statusLabel.setTextColor(palette.onSurface);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        statusLabel.setMaxLines(2);
        statusLabel.setEllipsize(TextUtils.TruncateAt.START);
        statusLabel.setText(GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_status_loading));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topRow.addView(statusLabel, statusLp);

        stopButton = createPillButton(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_done),
                palette.accent,
                palette.onAccent,
                true);
        stopButton.setContentDescription(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_done));
        stopButton.setOnClickListener(v -> callbacks.onStopRequested());
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stopLp.setMarginStart(dp(8));
        topRow.addView(stopButton, stopLp);

        TextView cancelBtn = createPillButton("✕", palette.chipBg, palette.onChip, false);
        cancelBtn.setContentDescription(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_cancel));
        cancelBtn.setOnClickListener(v -> callbacks.onCancelRequested());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.setMarginStart(dp(6));
        topRow.addView(cancelBtn, cancelLp);

        container.addView(topRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Bottom row: Language chip + Switch to Gboard/Rambler + Undo
        LinearLayout actionsRow = new LinearLayout(context);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionsRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionsRowLp.topMargin = dp(6);

        languageChip = createPillButton(
                formatLanguageLabel(activeLangCode),
                palette.chipBg,
                palette.onChip,
                true);
        languageChip.setOnClickListener(v -> callbacks.onSwitchLanguageRequested());
        actionsRow.addView(languageChip);

        TextView gboardChip = createPillButton(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_switch_gboard),
                palette.chipBg,
                palette.onChip,
                false);
        gboardChip.setOnClickListener(v -> callbacks.onSwitchToGboardRequested());
        LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gbLp.setMarginStart(dp(6));
        actionsRow.addView(gboardChip, gbLp);

        TextView settingsChip = createPillButton("⚙", palette.chipBg, palette.onChip, false);
        settingsChip.setContentDescription(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_title));
        settingsChip.setOnClickListener(v -> callbacks.onOpenSettingsRequested());
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        setLp.setMarginStart(dp(6));
        actionsRow.addView(settingsChip, setLp);

        View spacer = new View(context);
        actionsRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        undoButton = createPillButton(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_undo),
                palette.chipBg,
                palette.onChip,
                false);
        undoButton.setVisibility(canUndo ? View.VISIBLE : View.GONE);
        undoButton.setOnClickListener(v -> callbacks.onUndoRequested());
        actionsRow.addView(undoButton);

        container.addView(actionsRow, actionsRowLp);

        int inset = dp(8);
        int anchorWidth = anchorView.getWidth() > 0
                ? anchorView.getWidth()
                : anchorView.getRootView().getWidth();
        int width = Math.max(dp(280), anchorWidth - inset * 2);
        int height = dp(92);

        popup = new PopupWindow(container, width, ViewGroup.LayoutParams.WRAP_CONTENT, false);
        popup.setOutsideTouchable(false);
        popup.setTouchable(true);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        popup.setClippingEnabled(false);

        try {
            // Measure actual height so the floating bar sits cleanly right above the keyboard header
            // using the same IME-safe showAsDropDown mechanism as GboardTranslateClipboardRuntime.
            container.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int measuredHeight = container.getMeasuredHeight();
            if (measuredHeight > 0) {
                height = measuredHeight;
            }
            if (anchorView.getHeight() > 0) {
                popup.showAsDropDown(anchorView, inset, -anchorView.getHeight() - height - inset, Gravity.START);
            } else {
                popup.showAtLocation(anchorView, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, dp(16));
            }
            return true;
        } catch (Throwable ignored) {
            popup = null;
            return false;
        }
    }

    void updateStatus(String text) {
        if (statusLabel != null && text != null) {
            statusLabel.setText(text);
        }
    }

    void updateLanguage(String langCode) {
        if (languageChip != null) {
            languageChip.setText(formatLanguageLabel(langCode));
        }
    }

    void updateUndoVisible(boolean visible) {
        if (undoButton != null) {
            undoButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    void updateAudioLevel(float level) {
        if (pulseDot == null) {
            return;
        }
        float clamped = Math.max(0f, Math.min(1f, level));
        float scale = 0.85f + clamped * 0.75f;
        pulseDot.setScaleX(scale);
        pulseDot.setScaleY(scale);
        pulseDot.setAlpha(0.60f + clamped * 0.40f);
    }

    void setBusyState(boolean busy) {
        if (stopButton != null) {
            stopButton.setEnabled(!busy);
            stopButton.setAlpha(busy ? 0.55f : 1.0f);
        }
    }

    void dismiss() {
        PopupWindow p = popup;
        popup = null;
        pulseDot = null;
        statusLabel = null;
        languageChip = null;
        undoButton = null;
        stopButton = null;
        if (p != null) {
            try {
                if (p.isShowing()) {
                    p.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private TextView createPillButton(String text, int bgColor, int textColor, boolean bold) {
        TextView btn = new TextView(context);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        if (bold) {
            btn.setTypeface(Typeface.DEFAULT_BOLD);
        }
        btn.setGravity(Gravity.CENTER);
        btn.setMinHeight(dp(32));
        btn.setPadding(dp(12), dp(5), dp(12), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(16));
        btn.setBackground(bg);
        return btn;
    }

    private String formatLanguageLabel(String langCode) {
        String name = TinyAsrModelCatalog.displayNameForLanguage(langCode);
        return (name.isEmpty() ? langCode : name) + " ▾";
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    private Palette resolvePalette(View anchorView) {
        int sampledBg = 0;
        try {
            sampledBg = KeyboardThemeColors.extractKeyboardBackgroundColor(anchorView.getRootView());
        } catch (Throwable ignored) {
        }
        boolean isDark;
        if (sampledBg != 0) {
            double lum = (0.299 * Color.red(sampledBg)
                    + 0.587 * Color.green(sampledBg)
                    + 0.114 * Color.blue(sampledBg)) / 255.0;
            isDark = lum < 0.5;
        } else {
            int uiMode = context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            isDark = uiMode == Configuration.UI_MODE_NIGHT_YES;
        }

        if (isDark) {
            int surface = sampledBg != 0 ? shiftColor(sampledBg, 14) : 0xFF1F2329;
            return new Palette(
                    true,
                    surface,
                    0xFFF1F3F6,
                    0xFF3A414B,
                    0xFF2D333B,
                    0xFFD7DCE4,
                    0xFF8AB4F8,
                    0xFF0A1E38);
        } else {
            int surface = sampledBg != 0 ? shiftColor(sampledBg, -6) : 0xFFF7F8FA;
            return new Palette(
                    false,
                    surface,
                    0xFF1B1F23,
                    0xFFD3D8E0,
                    0xFFE7EBF0,
                    0xFF24292F,
                    0xFF1A73E8,
                    0xFFFFFFFF);
        }
    }

    private static int shiftColor(int color, int delta) {
        int r = Math.max(0, Math.min(255, Color.red(color) + delta));
        int g = Math.max(0, Math.min(255, Color.green(color) + delta));
        int b = Math.max(0, Math.min(255, Color.blue(color) + delta));
        return Color.rgb(r, g, b);
    }

    private static final class Palette {
        final boolean dark;
        final int surface;
        final int onSurface;
        final int outline;
        final int chipBg;
        final int onChip;
        final int accent;
        final int onAccent;

        Palette(boolean dark, int surface, int onSurface, int outline,
                int chipBg, int onChip, int accent, int onAccent) {
            this.dark = dark;
            this.surface = surface;
            this.onSurface = onSurface;
            this.outline = outline;
            this.chipBg = chipBg;
            this.onChip = onChip;
            this.accent = accent;
            this.onAccent = onAccent;
        }
    }
}
