/**
 * PixelBoard - Gboard Enhancement Mod (TinyASR Offline Voice Integration)
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.akshaykadam.pixelboard.extension.tinyasr;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.keyboard.KeyboardThemeColors;
import com.akshaykadam.pixelboard.extension.settings.GboardExpressiveLookSettings;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.util.Locale;

/**
 * Seamless single-row offline dictation bar rendered flush over Gboard's own
 * keyboard header toolbar ({@code keyboard_header_view_holder}) so the host
 * app's text input field above the keyboard stays completely unobstructed while
 * all keyboard keys below remain interactive.
 *
 * <p>Adapts directly to the active keyboard theme and top rounded corners,
 * displays a live 4-bar audio equalizer with concise status text, provides
 * one-tap Done, Cancel, compact Language switch, conditional Undo, and an
 * in-place More ({@code ⋮}) mode for Gboard voice fallback and TinyASR settings.</p>
 */
final class TinyAsrVoiceOverlay {

    static final String HEADER_HOLDER_ID = "keyboard_header_view_holder";
    private static final String ACTION_KEY_ID = "key_pos_ime_action";
    private static final int MIN_HEADER_HEIGHT_DP = 44;
    private static final int MAX_HEADER_HEIGHT_DP = 64;
    private static final int FALLBACK_HEADER_HEIGHT_DP = 48;
    private static final long ANIM_DURATION_MS = 140L;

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
    private View trackedTarget;
    private View.OnLayoutChangeListener targetLayoutListener;

    private FrameLayout rootFrame;
    private LinearLayout primaryRow;
    private LinearLayout secondaryRow;
    private AudioEqualizerView equalizerView;
    private TextView statusLabel;
    private TextView languageChip;
    private ImageView undoButton;
    private TextView stopButton;
    private boolean secondaryModeActive;
    private boolean fallbackPreviewActive;

    TinyAsrVoiceOverlay(Context context, Callbacks callbacks) {
        this.context = context;
        this.callbacks = callbacks;
    }

    boolean isShowing() {
        return popup != null && popup.isShowing();
    }

    boolean isSecondaryModeActive() {
        return secondaryModeActive;
    }

    boolean isFallbackPreviewActive() {
        return fallbackPreviewActive;
    }

    boolean show(View anchorView, String activeLangCode, boolean canUndo) {
        if (anchorView == null || !anchorView.isAttachedToWindow()) {
            return false;
        }
        dismiss();

        View targetHeader = resolveHeaderTarget(anchorView);
        Palette palette = resolvePalette(targetHeader);
        int topCornerRadiusPx = resolveTopCornerRadiusPx(targetHeader);

        Placement placement = computePlacement(
                targetHeader.getWidth() > 0 ? targetHeader.getWidth() : targetHeader.getRootView().getWidth(),
                targetHeader.getHeight(),
                dp(MIN_HEADER_HEIGHT_DP),
                dp(MAX_HEADER_HEIGHT_DP),
                dp(FALLBACK_HEADER_HEIGHT_DP));

        float clampedTopRadius = Math.min(topCornerRadiusPx, placement.height * 0.5f);

        rootFrame = new FrameLayout(context);
        rootFrame.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        rootFrame.setBackground(createHeaderBackground(palette.barBg, clampedTopRadius));
        rootFrame.setClipToPadding(false);

        int padH = dp(12);
        int padV = dp(4);
        primaryRow = buildPrimaryRow(palette, activeLangCode, canUndo, padH, padV);
        secondaryRow = buildSecondaryRow(palette, padH, padV);
        secondaryRow.setVisibility(View.GONE);
        secondaryModeActive = false;
        fallbackPreviewActive = false;

        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        rootFrame.addView(primaryRow, rowLp);
        rootFrame.addView(secondaryRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        popup = new PopupWindow(rootFrame, placement.width, placement.height, false);
        popup.setOutsideTouchable(false);
        popup.setTouchable(true);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        popup.setClippingEnabled(false);

        try {
            rootFrame.setAlpha(0f);
            if (targetHeader.getHeight() > 0) {
                // Anchor flush at targetHeader.top (anchor.bottom + yOff == anchor.top),
                // guaranteeing the bar never rises above the keyboard's top edge.
                popup.showAsDropDown(targetHeader, 0, placement.yOffset, Gravity.START);
            } else {
                popup.showAtLocation(targetHeader, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0);
            }
            rootFrame.animate().alpha(1f).setDuration(ANIM_DURATION_MS).start();
            attachTargetLayoutTracker(targetHeader);
            return true;
        } catch (Throwable ignored) {
            cleanupViews();
            return false;
        }
    }

    private LinearLayout buildPrimaryRow(
            Palette palette, String activeLangCode, boolean canUndo, int padH, int padV) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        row.setPadding(padH, padV, padH, padV);

        equalizerView = new AudioEqualizerView(context, palette.accent);
        LinearLayout.LayoutParams eqLp = new LinearLayout.LayoutParams(dp(20), dp(18));
        eqLp.setMarginEnd(dp(8));
        row.addView(equalizerView, eqLp);

        statusLabel = new TextView(context);
        statusLabel.setTextColor(palette.onBar);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        statusLabel.setSingleLine(true);
        statusLabel.setMaxLines(1);
        statusLabel.setEllipsize(TextUtils.TruncateAt.END);
        statusLabel.setText(GboardSettingsText.get(
                context, R.string.gboard_patches_tinyasr_header_status_loading));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(statusLabel, statusLp);

        languageChip = createCompactPill(
                formatCompactLanguageCode(activeLangCode, isPersianContext(context)),
                palette.chipBg,
                palette.onChip,
                palette.ripple,
                true,
                dp(8),
                dp(34));
        languageChip.setContentDescription(formatFullLanguageDescription(activeLangCode));
        languageChip.setOnClickListener(v -> callbacks.onSwitchLanguageRequested());
        LinearLayout.LayoutParams langLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        langLp.setMarginStart(dp(6));
        row.addView(languageChip, langLp);

        undoButton = createIconButton(
                IconType.UNDO,
                palette.chipBg,
                palette.onChip,
                palette.ripple,
                dp(32),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_undo));
        undoButton.setVisibility(canUndo ? View.VISIBLE : View.GONE);
        undoButton.setOnClickListener(v -> callbacks.onUndoRequested());
        LinearLayout.LayoutParams undoLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        undoLp.setMarginStart(dp(4));
        row.addView(undoButton, undoLp);

        ImageView moreBtn = createIconButton(
                IconType.MORE,
                Color.TRANSPARENT,
                palette.secondaryOnBar,
                palette.ripple,
                dp(32),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_more));
        moreBtn.setOnClickListener(v -> setSecondaryMode(true));
        LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(dp(30), dp(32));
        moreLp.setMarginStart(dp(2));
        row.addView(moreBtn, moreLp);

        stopButton = createCompactPill(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_done),
                palette.accent,
                palette.onAccent,
                palette.rippleOnAccent,
                true,
                dp(12),
                dp(48));
        stopButton.setContentDescription(
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_done));
        stopButton.setOnClickListener(v -> callbacks.onStopRequested());
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        stopLp.setMarginStart(dp(4));
        row.addView(stopButton, stopLp);

        ImageView cancelBtn = createIconButton(
                IconType.CLOSE,
                palette.chipBg,
                palette.onChip,
                palette.ripple,
                dp(32),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_cancel));
        cancelBtn.setOnClickListener(v -> callbacks.onCancelRequested());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        cancelLp.setMarginStart(dp(4));
        row.addView(cancelBtn, cancelLp);

        return row;
    }

    private LinearLayout buildSecondaryRow(Palette palette, int padH, int padV) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        row.setPadding(padH, padV, padH, padV);

        ImageView backBtn = createIconButton(
                IconType.BACK,
                palette.chipBg,
                palette.onChip,
                palette.ripple,
                dp(32),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_back));
        backBtn.setOnClickListener(v -> setSecondaryMode(false));
        row.addView(backBtn, new LinearLayout.LayoutParams(dp(32), dp(32)));

        LinearLayout gboardBtn = createIconTextPill(
                IconType.MIC,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_switch_gboard_full),
                palette.chipBg,
                palette.onChip,
                palette.ripple);
        gboardBtn.setOnClickListener(v -> callbacks.onSwitchToGboardRequested());
        LinearLayout.LayoutParams gbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        gbLp.setMarginStart(dp(8));
        row.addView(gboardBtn, gbLp);

        LinearLayout settingsBtn = createIconTextPill(
                IconType.SETTINGS,
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_settings),
                palette.chipBg,
                palette.onChip,
                palette.ripple);
        settingsBtn.setOnClickListener(v -> callbacks.onOpenSettingsRequested());
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        setLp.setMarginStart(dp(8));
        row.addView(settingsBtn, setLp);

        View spacer = new View(context);
        row.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        ImageView cancelBtn = createIconButton(
                IconType.CLOSE,
                palette.chipBg,
                palette.onChip,
                palette.ripple,
                dp(32),
                GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_cancel));
        cancelBtn.setOnClickListener(v -> callbacks.onCancelRequested());
        row.addView(cancelBtn, new LinearLayout.LayoutParams(dp(32), dp(32)));

        return row;
    }

    void setSecondaryMode(boolean showSecondary) {
        if (primaryRow == null || secondaryRow == null || secondaryModeActive == showSecondary) {
            return;
        }
        secondaryModeActive = showSecondary;
        View outgoing = showSecondary ? primaryRow : secondaryRow;
        View incoming = showSecondary ? secondaryRow : primaryRow;
        outgoing.animate().cancel();
        incoming.animate().cancel();
        outgoing.setVisibility(View.GONE);
        outgoing.setAlpha(1f);
        incoming.setAlpha(0f);
        incoming.setVisibility(View.VISIBLE);
        incoming.animate().alpha(1f).setDuration(ANIM_DURATION_MS).start();
    }

    void updateStatus(String text) {
        if (statusLabel != null && text != null) {
            if (fallbackPreviewActive) {
                fallbackPreviewActive = false;
                statusLabel.setEllipsize(TextUtils.TruncateAt.END);
            }
            statusLabel.setText(text);
        }
    }

    /**
     * Only invoked when the host editor rejects live in-place partial updates
     * ({@code livePartialFallbackOnly}), so the user still sees live words.
     */
    void updateFallbackPreview(String text) {
        if (statusLabel != null && text != null && !text.trim().isEmpty()) {
            if (!fallbackPreviewActive) {
                fallbackPreviewActive = true;
                statusLabel.setEllipsize(TextUtils.TruncateAt.START);
            }
            statusLabel.setText(text.trim());
        }
    }

    void updateLanguage(String langCode) {
        if (languageChip != null) {
            languageChip.setText(formatCompactLanguageCode(langCode, isPersianContext(context)));
            languageChip.setContentDescription(formatFullLanguageDescription(langCode));
        }
    }

    void updateUndoVisible(boolean visible) {
        if (undoButton != null) {
            undoButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    void updateAudioLevel(float level) {
        if (equalizerView != null) {
            equalizerView.setAudioLevel(level);
        }
    }

    void setBusyState(boolean busy) {
        if (stopButton != null) {
            stopButton.setEnabled(!busy);
            stopButton.setAlpha(busy ? 0.55f : 1.0f);
        }
        if (equalizerView != null) {
            equalizerView.setBusy(busy);
        }
        if (busy && secondaryModeActive) {
            setSecondaryMode(false);
        }
    }

    void dismiss() {
        PopupWindow p = popup;
        cleanupViews();
        if (p != null) {
            try {
                if (p.isShowing()) {
                    p.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void cleanupViews() {
        detachTargetLayoutTracker();
        popup = null;
        rootFrame = null;
        primaryRow = null;
        secondaryRow = null;
        equalizerView = null;
        statusLabel = null;
        languageChip = null;
        undoButton = null;
        stopButton = null;
        secondaryModeActive = false;
        fallbackPreviewActive = false;
    }

    private void attachTargetLayoutTracker(View targetHeader) {
        detachTargetLayoutTracker();
        trackedTarget = targetHeader;
        targetLayoutListener = (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            PopupWindow p = popup;
            if (p == null || !p.isShowing() || !v.isAttachedToWindow()) {
                return;
            }
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) {
                return;
            }
            Placement next = computePlacement(
                    w, h, dp(MIN_HEADER_HEIGHT_DP), dp(MAX_HEADER_HEIGHT_DP), dp(FALLBACK_HEADER_HEIGHT_DP));
            try {
                p.update(v, 0, next.yOffset, next.width, next.height);
            } catch (Throwable ignored) {
            }
        };
        targetHeader.addOnLayoutChangeListener(targetLayoutListener);
    }

    private void detachTargetLayoutTracker() {
        if (trackedTarget != null && targetLayoutListener != null) {
            try {
                trackedTarget.removeOnLayoutChangeListener(targetLayoutListener);
            } catch (Throwable ignored) {
            }
        }
        trackedTarget = null;
        targetLayoutListener = null;
    }

    // ===== PLACEMENT & LANGUAGE FORMATTING (Package-private for JVM unit tests) =====

    static final class Placement {
        final int width;
        final int height;
        final int yOffset;

        Placement(int width, int height, int yOffset) {
            this.width = width;
            this.height = height;
            this.yOffset = yOffset;
        }
    }

    /**
     * Computes flush-over-header placement so {@code popup.top == targetHeader.top}
     * ({@code yOffset == -headerHeight}) and the overlay never rises above the
     * keyboard's top edge into the host app's text input field.
     */
    static Placement computePlacement(
            int headerWidth, int headerHeight, int minHeightPx, int maxHeightPx, int fallbackHeightPx) {
        int safeWidth = Math.max(1, headerWidth);
        int clampedHeight;
        int yOffset;
        if (headerHeight > 0) {
            if (headerHeight <= maxHeightPx) {
                clampedHeight = Math.max(minHeightPx, headerHeight);
            } else {
                // Anchor view was taller than a normal header strip (e.g., full keyboard view):
                // stay pinned to its top edge at compact header height.
                clampedHeight = Math.max(minHeightPx, Math.min(maxHeightPx, fallbackHeightPx));
            }
            yOffset = -headerHeight;
        } else {
            clampedHeight = Math.max(minHeightPx, Math.min(maxHeightPx, fallbackHeightPx));
            yOffset = 0;
        }
        return new Placement(safeWidth, clampedHeight, yOffset);
    }

    static String formatCompactLanguageCode(String langCode, boolean persianUi) {
        if (langCode == null || langCode.trim().isEmpty()
                || "auto".equalsIgnoreCase(langCode.trim())) {
            return persianUi ? "خودکار" : "Auto";
        }
        String norm = TinyAsrModelCatalog.normalizeLanguageCode(langCode);
        String base = norm != null ? norm : langCode.trim();
        String lower = base.toLowerCase(Locale.ROOT);
        if (persianUi) {
            if ("fa".equals(lower)) {
                return "فا";
            }
            if ("ar".equals(lower) || lower.startsWith("ar-")) {
                return "ع";
            }
            if ("ku-sorani".equals(lower) || "ku-kurmanji".equals(lower) || "ku".equals(lower)) {
                return "کُ";
            }
            if ("ur".equals(lower)) {
                return "ار";
            }
            if ("ps".equals(lower)) {
                return "پش";
            }
        }
        int sep = base.indexOf('-');
        String shortTag = sep > 0 ? base.substring(0, sep) : base;
        if (shortTag.length() > 3) {
            shortTag = shortTag.substring(0, 3);
        }
        return shortTag.toUpperCase(Locale.ROOT);
    }

    private String formatFullLanguageDescription(String langCode) {
        if (langCode == null || langCode.trim().isEmpty() || "auto".equalsIgnoreCase(langCode.trim())) {
            return GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_lang_auto_short);
        }
        String name = TinyAsrModelCatalog.displayNameForLanguage(langCode);
        return name.isEmpty() ? langCode : name;
    }

    private static boolean isPersianContext(Context context) {
        if (context == null) {
            return false;
        }
        try {
            Configuration cfg = context.getResources().getConfiguration();
            Locale locale = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                    ? cfg.getLocales().get(0) : cfg.locale;
            if (locale != null && "fa".equalsIgnoreCase(locale.getLanguage())) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        String done = GboardSettingsText.get(context, R.string.gboard_patches_tinyasr_overlay_done);
        return done != null && done.contains("پایان");
    }

    // ===== VIEW HIERARCHY & THEME RESOLUTION =====

    private static View resolveHeaderTarget(View anchorView) {
        View root = anchorView.getRootView();
        if (root != null) {
            View holder = findShownViewByIdName(root, HEADER_HOLDER_ID);
            if (holder != null && holder.isAttachedToWindow()
                    && holder.getWidth() > 0 && holder.getHeight() > 0) {
                return holder;
            }
        }
        return anchorView;
    }

    private static View findShownViewByIdName(View root, String idName) {
        if (root == null || idName == null || root.getContext() == null) {
            return null;
        }
        int id = root.getResources().getIdentifier(idName, "id", root.getContext().getPackageName());
        if (id == 0) {
            return null;
        }
        View found = root.findViewById(id);
        return found != null && found.isShown() ? found : null;
    }

    private int resolveTopCornerRadiusPx(View targetHeader) {
        try {
            if (!GboardExpressiveLookSettings.isEnabled(context)) {
                return 0;
            }
            SharedPreferences prefs = GboardExpressiveLookSettings.preferences(context);
            if (prefs != null && prefs.getBoolean(
                    GboardExpressiveLookSettings.PREF_KEY_INVERT_TOP_CORNERS, false)) {
                return 0;
            }
            return Math.round((float) GboardExpressiveLookSettings.TOP_CORNER_RADIUS_DP
                    * targetHeader.getResources().getDisplayMetrics().density);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private Drawable createHeaderBackground(int color, float topCornerRadiusPx) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        if (topCornerRadiusPx > 0f) {
            bg.setCornerRadii(new float[]{
                    topCornerRadiusPx, topCornerRadiusPx,
                    topCornerRadiusPx, topCornerRadiusPx,
                    0f, 0f,
                    0f, 0f
            });
        }
        return bg;
    }

    private TextView createCompactPill(
            String text,
            int bgColor,
            int textColor,
            int rippleColor,
            boolean bold,
            int padH,
            int minWidth) {
        TextView btn = new TextView(context);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btn.setSingleLine(true);
        if (bold) {
            btn.setTypeface(Typeface.DEFAULT_BOLD);
        }
        btn.setGravity(Gravity.CENTER);
        btn.setMinWidth(minWidth);
        btn.setPadding(padH, 0, padH, 0);
        btn.setBackground(createPillDrawable(bgColor, rippleColor, dp(16)));
        return btn;
    }

    private ImageView createIconButton(
            IconType iconType,
            int bgColor,
            int iconColor,
            int rippleColor,
            int sizePx,
            String contentDescription) {
        ImageView btn = new ImageView(context);
        btn.setScaleType(ImageView.ScaleType.CENTER);
        btn.setContentDescription(contentDescription);
        btn.setBackground(createPillDrawable(bgColor, rippleColor, sizePx * 0.5f));
        btn.setImageDrawable(new VectorIconDrawable(iconType, iconColor, dp(18)));
        return btn;
    }

    private LinearLayout createIconTextPill(
            IconType iconType,
            String label,
            int bgColor,
            int fgColor,
            int rippleColor) {
        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        pill.setPadding(dp(10), 0, dp(12), 0);
        pill.setBackground(createPillDrawable(bgColor, rippleColor, dp(16)));

        ImageView icon = new ImageView(context);
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setImageDrawable(new VectorIconDrawable(iconType, fgColor, dp(16)));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        iconLp.setMarginEnd(dp(6));
        pill.addView(icon, iconLp);

        TextView text = new TextView(context);
        text.setText(label);
        text.setTextColor(fgColor);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setSingleLine(true);
        pill.addView(text);
        return pill;
    }

    private static Drawable createPillDrawable(int bgColor, int rippleColor, float cornerRadiusPx) {
        GradientDrawable content = new GradientDrawable();
        content.setColor(bgColor);
        content.setCornerRadius(cornerRadiusPx);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(cornerRadiusPx);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    private Palette resolvePalette(View targetHeader) {
        View root = targetHeader.getRootView();
        int sampledBg = 0;
        int sampledFg = 0;
        int sampledAccent = 0;
        try {
            sampledBg = KeyboardThemeColors.extractKeyboardBackgroundColor(root);
            sampledFg = KeyboardThemeColors.extractForegroundColor(targetHeader);
            View actionKey = findShownViewByIdName(root, ACTION_KEY_ID);
            if (actionKey != null) {
                sampledAccent = KeyboardThemeColors.extractKeyFillColor(actionKey, sampledBg);
            }
        } catch (Throwable ignored) {
        }

        boolean isDark;
        if (sampledBg != 0) {
            isDark = KeyboardThemeColors.isDark(sampledBg);
        } else {
            int uiMode = context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            isDark = uiMode == Configuration.UI_MODE_NIGHT_YES;
        }

        int barBg = sampledBg != 0 ? (sampledBg | 0xFF000000) : (isDark ? 0xFF1F2329 : 0xFFF2F4F8);
        int onBar = KeyboardThemeColors.ensureContrastingIcon(barBg, sampledFg);
        int secondaryOnBar = KeyboardThemeColors.blendColors(barBg, onBar, 0.74f);
        int chipBg = KeyboardThemeColors.deriveSurfaceColor(barBg, onBar, isDark ? 0.14f : 0.08f);
        int onChip = KeyboardThemeColors.ensureContrastingIcon(chipBg, onBar);

        int accent = resolveAccentColor(barBg, chipBg, sampledAccent, isDark);
        int onAccent = KeyboardThemeColors.ensureContrastingIcon(accent, 0);
        int ripple = isDark ? 0x33FFFFFF : 0x1F000000;
        int rippleOnAccent = KeyboardThemeColors.isDark(accent) ? 0x38FFFFFF : 0x24000000;

        return new Palette(barBg, onBar, secondaryOnBar, chipBg, onChip, accent, onAccent, ripple, rippleOnAccent);
    }

    private int resolveAccentColor(int barBg, int chipBg, int sampledActionKey, boolean isDark) {
        if (sampledActionKey != 0
                && KeyboardThemeColors.colorDistance(sampledActionKey, barBg) >= 36
                && KeyboardThemeColors.colorDistance(sampledActionKey, chipBg) >= 22) {
            return sampledActionKey | 0xFF000000;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                int resId = isDark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_600;
                int dyn = context.getColor(resId);
                if (KeyboardThemeColors.colorDistance(dyn, barBg) >= 36) {
                    return dyn | 0xFF000000;
                }
            } catch (Throwable ignored) {
            }
        }
        return isDark ? 0xFF8AB4F8 : 0xFF1A73E8;
    }

    // ===== LIVE 4-BAR AUDIO EQUALIZER =====

    private static final class AudioEqualizerView extends View {
        private static final float[] BAR_WEIGHTS = {0.58f, 1.00f, 0.78f, 0.48f};
        private static final float[] IDLE_PHASE = {0.0f, 1.2f, 2.5f, 3.8f};

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();
        private final float[] levels = {0.22f, 0.34f, 0.28f, 0.20f};
        private float targetLevel = 0.08f;
        private boolean busy;
        private long phaseStep;

        AudioEqualizerView(Context context, int color) {
            super(context);
            paint.setColor(color);
            paint.setStyle(Paint.Style.FILL);
        }

        void setAudioLevel(float normalizedLevel) {
            targetLevel = Math.max(0f, Math.min(1f, normalizedLevel));
            phaseStep++;
            for (int i = 0; i < levels.length; i++) {
                float wave = 0.5f + 0.5f * (float) Math.sin(phaseStep * 0.45f + IDLE_PHASE[i]);
                float desired = busy
                        ? (0.20f + 0.14f * wave)
                        : Math.max(0.18f, Math.min(1f,
                                0.16f + targetLevel * BAR_WEIGHTS[i] * (0.72f + 0.38f * wave)));
                float smooth = desired > levels[i] ? 0.52f : 0.26f;
                levels[i] = levels[i] + (desired - levels[i]) * smooth;
            }
            invalidate();
        }

        void setBusy(boolean busy) {
            this.busy = busy;
            paint.setAlpha(busy ? 150 : 255);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            int count = levels.length;
            float gap = w * 0.12f;
            float barW = Math.max(2f, (w - gap * (count - 1)) / count);
            float radius = barW * 0.5f;
            float centerY = h * 0.5f;
            for (int i = 0; i < count; i++) {
                float barH = Math.max(barW, h * levels[i]);
                float left = i * (barW + gap);
                barRect.set(left, centerY - barH * 0.5f, left + barW, centerY + barH * 0.5f);
                canvas.drawRoundRect(barRect, radius, radius, paint);
            }
        }
    }

    // ===== CRISP VECTOR ICON DRAWABLES (Zero emoji-font drift, RTL-aware) =====

    private enum IconType {
        UNDO, MORE, CLOSE, BACK, MIC, SETTINGS
    }

    private static final class VectorIconDrawable extends Drawable {
        private final IconType type;
        private final int sizePx;
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF oval = new RectF();

        VectorIconDrawable(IconType type, int color, int sizePx) {
            this.type = type;
            this.sizePx = sizePx;
            strokePaint.setColor(color);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            fillPaint.setColor(color);
            fillPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        public int getIntrinsicWidth() {
            return sizePx;
        }

        @Override
        public int getIntrinsicHeight() {
            return sizePx;
        }

        @Override
        public boolean isAutoMirrored() {
            return type == IconType.BACK || type == IconType.UNDO;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height());
            if (s <= 0f) {
                return;
            }
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float unit = s / 24f;
            strokePaint.setStrokeWidth(Math.max(1.5f, 2.0f * unit));

            canvas.save();
            canvas.translate(cx - 12f * unit, cy - 12f * unit);
            if (isAutoMirrored() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) {
                canvas.scale(-1f, 1f, 12f * unit, 12f * unit);
            }

            switch (type) {
                case CLOSE:
                    canvas.drawLine(7f * unit, 7f * unit, 17f * unit, 17f * unit, strokePaint);
                    canvas.drawLine(17f * unit, 7f * unit, 7f * unit, 17f * unit, strokePaint);
                    break;
                case MORE:
                    float r = 1.65f * unit;
                    canvas.drawCircle(12f * unit, 6.2f * unit, r, fillPaint);
                    canvas.drawCircle(12f * unit, 12f * unit, r, fillPaint);
                    canvas.drawCircle(12f * unit, 17.8f * unit, r, fillPaint);
                    break;
                case BACK:
                    path.reset();
                    path.moveTo(15f * unit, 6f * unit);
                    path.lineTo(9f * unit, 12f * unit);
                    path.lineTo(15f * unit, 18f * unit);
                    canvas.drawPath(path, strokePaint);
                    break;
                case UNDO:
                    path.reset();
                    path.moveTo(8.5f * unit, 6.5f * unit);
                    path.lineTo(4.8f * unit, 10.2f * unit);
                    path.lineTo(8.5f * unit, 13.9f * unit);
                    canvas.drawPath(path, strokePaint);
                    oval.set(9.8f * unit, 10.2f * unit, 18.8f * unit, 18.6f * unit);
                    path.reset();
                    path.moveTo(5.5f * unit, 10.2f * unit);
                    path.lineTo(14f * unit, 10.2f * unit);
                    path.arcTo(oval, -90f, 180f, false);
                    path.lineTo(12f * unit, 18.6f * unit);
                    canvas.drawPath(path, strokePaint);
                    break;
                case MIC:
                    oval.set(9.2f * unit, 4f * unit, 14.8f * unit, 13.2f * unit);
                    canvas.drawRoundRect(oval, 2.8f * unit, 2.8f * unit, strokePaint);
                    oval.set(6.4f * unit, 7.6f * unit, 17.6f * unit, 16.4f * unit);
                    canvas.drawArc(oval, 15f, 150f, false, strokePaint);
                    canvas.drawLine(12f * unit, 16.4f * unit, 12f * unit, 20f * unit, strokePaint);
                    canvas.drawLine(9.2f * unit, 20f * unit, 14.8f * unit, 20f * unit, strokePaint);
                    break;
                case SETTINGS:
                    canvas.drawCircle(12f * unit, 12f * unit, 3.2f * unit, strokePaint);
                    for (int i = 0; i < 6; i++) {
                        double angle = Math.toRadians(i * 60.0);
                        float x1 = 12f * unit + (float) Math.cos(angle) * 5.6f * unit;
                        float y1 = 12f * unit + (float) Math.sin(angle) * 5.6f * unit;
                        float x2 = 12f * unit + (float) Math.cos(angle) * 8.2f * unit;
                        float y2 = 12f * unit + (float) Math.sin(angle) * 8.2f * unit;
                        canvas.drawLine(x1, y1, x2, y2, strokePaint);
                    }
                    break;
            }
            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            strokePaint.setAlpha(alpha);
            fillPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            strokePaint.setColorFilter(colorFilter);
            fillPaint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static final class Palette {
        final int barBg;
        final int onBar;
        final int secondaryOnBar;
        final int chipBg;
        final int onChip;
        final int accent;
        final int onAccent;
        final int ripple;
        final int rippleOnAccent;

        Palette(int barBg, int onBar, int secondaryOnBar, int chipBg, int onChip,
                int accent, int onAccent, int ripple, int rippleOnAccent) {
            this.barBg = barBg;
            this.onBar = onBar;
            this.secondaryOnBar = secondaryOnBar;
            this.chipBg = chipBg;
            this.onChip = onChip;
            this.accent = accent;
            this.onAccent = onAccent;
            this.ripple = ripple;
            this.rippleOnAccent = rippleOnAccent;
        }
    }
}
