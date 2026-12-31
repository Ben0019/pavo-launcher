package com.ben.pavo;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Side quick-controls panel. It lives in an overlay, so it can be pulled over a
 * running game without pausing it. It uses the launcher's glass card, section
 * cards, uppercase labels, preset colours and slim accent sliders.
 */
final class QuickPanelView extends FrameLayout {

    interface Listener {
        void onDismiss();
    }

    private static final int FAN_OFF = PerfTuner.FAN_OFF;
    private static final int FAN_SMART = PerfTuner.FAN_SMART;
    private static final int FAN_HIGH = PerfTuner.FAN_HIGH;
    private static final int FAN_SMALL = FanProfile.MODE_SMALL;
    private static final int FAN_MEDIUM = FanProfile.MODE_MEDIUM;
    private static final int FAN_LARGE = FanProfile.MODE_LARGE;
    private static final int FAN_HOLD = FanProfile.MODE_HOLD;
    private static final int FAN_CUSTOM = FanProfile.MODE_CUSTOM;

    private static final int[] FAN_MODES = {
            FAN_OFF, FAN_SMART, FAN_HIGH
    };

    private static final int[] FAN_PRESETS = {
            FAN_SMALL, FAN_MEDIUM, FAN_LARGE, FAN_HOLD
    };

    private static final int CARD_FILL = 0x0FFFFFFF;
    private static final int CARD_EDGE = 0x1AFFFFFF;
    private static final int TEXT = 0xE6FFFFFF;
    private static final int LABEL = 0x8CFFFFFF;

    private final Context context;
    private final Prefs prefs;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private final List<TextView> perfChips = new ArrayList<>();
    private final List<String> perfNames = new ArrayList<>();
    private final List<TextView> fanChips = new ArrayList<>();
    private final List<Integer> fanValues = new ArrayList<>();
    private final List<TextView> autoFanChips = new ArrayList<>();
    private final List<String> autoFanBiases = new ArrayList<>();
    private final List<TextView> refreshChips = new ArrayList<>();
    private final List<Integer> refreshValues = new ArrayList<>();
    private int refreshSelection = -1;
    private TextView autoPerfChip;
    private TextView fanHeader;
    private LinearLayout fanManualRow1;
    private LinearLayout fanManualRow2;
    private LinearLayout fanAutoRow;

    private FrameLayout card;
    private GlassPanel glass;
    private boolean entered;
    private ScrollView scroll;
    private int cardW;
    private int topInset;
    private int edge;
    private boolean closing;
    private TextView brightnessValue;
    private TextView volumeValue;
    private final ArrayList<View> navItems = new ArrayList<>();
    private FocusRingDrawable navRing;
    private final java.util.HashMap<View, Float> navRadii = new java.util.HashMap<>();
    private View navFocus;
    private boolean navLongFired;
    private final Runnable navLongPress = new Runnable() {
        @Override
        public void run() {
            if (navFocus == null) return;
            navLongFired = true;
            Haptics.longPress(navFocus);
            navFocus.performLongClick();
        }
    };
    private PanelVerticalSlider brightnessSlider;
    private PanelVerticalSlider volumeSlider;
    private PanelVerticalSlider lastSlider;
    private long lastStickAdjust;
    private int lastBrightnessPercent = -1;
    private long lastBrightnessAt;
    private int lastVolumePercent = -1;
    private long lastVolumeAt;

    QuickPanelView(Context c, Backdrop backdrop, Listener listener) {
        super(c);
        this.context = c;
        this.listener = listener;
        this.prefs = new Prefs(c);
        ThemeColors.initialize(c);

        edge = Ui.dp(c, 10);
        topInset = edge + statusBarHeight(c);
        cardW = Ui.dp(c, 250);

        setClickable(true);
        View outside = new View(c);
        outside.setBackgroundColor(0x00000000);
        outside.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissAnimated();
            }
        });
        addView(outside, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        card = new RoundedClipFrameLayout(c);
        ((RoundedClipFrameLayout) card).setRadiusDp(26);
        card.setClickable(true);
        card.setClipChildren(true);

        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(Ui.dp(c, 16), Ui.dp(c, 10), Ui.dp(c, 16), Ui.dp(c, 12));

        panel.addView(buildHeader(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(c);
        scroll.setOnScrollChangeListener(new OnScrollChangeListener() {
            @Override
            public void onScrollChange(View v, int sx, int sy, int ox, int oy) {
                updateRingBounds();
            }
        });
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout content = new LinearLayout(c);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, 0, 0, Ui.dp(c, 6));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        buildTopRow(content);
        buildAutoPerfRow(content);
        buildPerfRow(content);
        buildFanRow(content);
        buildScreenshot(content);
        glass = new GlassPanel(c, backdrop, accent(), 0x4D0B0E14, 26, true);
        glass.setBackdropScreenAnchored(true);
        glass.setClearGlass(true);
        glass.setClearBodyAlpha(0);
        glass.setSurfaceAlpha(prefs.drawerOverlayAlpha() / 100f);
        glass.setBackdropSaturation(prefs.popupDrawerSaturation() / 100f);
        glass.setBackdropDarkness(prefs.popupDrawerBackdropDarkness() / 100f);
        glass.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(glass, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                cardW, ViewGroup.LayoutParams.MATCH_PARENT);
        cardLp.rightMargin = edge;
        cardLp.topMargin = topInset;
        cardLp.bottomMargin = edge;
        cardLp.gravity = Gravity.END;
        addView(card, cardLp);
        card.setTranslationX(cardW + Ui.dp(c, 30));
        // Wait for layout and freeze the glass backdrop crop at the resting
        // position before sliding. Without this the live glass rebuilds its
        // RenderEffect + backdrop crop on every translation frame, which makes
        // the slide visibly laggy.
        card.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                if (entered || r - l <= 0 || b - t <= 0) return;
                entered = true;
                card.removeOnLayoutChangeListener(this);
                card.setTranslationX(0f);
                if (glass != null) {
                    glass.freezeForScale();
                    glass.setLiquidPaused(true);
                }
                card.setTranslationX(cardW + Ui.dp(context, 30));
                card.animate().translationX(0f).setDuration(180)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator(2f))
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                if (glass != null && !closing) {
                                    glass.unfreezeFromScale();
                                    glass.setLiquidPaused(false);
                                }
                            }
                        })
                        .start();
            }
        });

        syncChips();
    }

    // ------------------------------------------------------------------
    // Sections
    // ------------------------------------------------------------------

    private View buildHeader() {
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(context, 4), Ui.dp(context, 0),
                Ui.dp(context, 2), Ui.dp(context, 2));

        TextView title = new LTextView(context);
        title.setText(Loc.s(context, "Quick Controls"));
        title.setTextColor(0xFFF2F4F8);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        title.setTypeface(Fonts.display());
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = new LTextView(context);
        close.setText("\u00d7");
        close.setContentDescription(Loc.s(context, "Close"));
        close.setTextColor(0xCCFFFFFF);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        close.setGravity(Gravity.CENTER);
        close.setIncludeFontPadding(false);
        close.setPadding(Ui.dp(context, 10), 0, Ui.dp(context, 10), 0);
        close.setBackground(Ui.rounded(0x12FFFFFF, Ui.dpf(context, 12)));
        close.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                dismissAnimated();
            }
        });
        header.addView(close);
        LinearLayout wrap = new LinearLayout(context);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(header);
        TextView hint = new LTextView(context);
        hint.setText(Loc.s(context, "Changes apply instantly."));
        hint.setTextColor(0x80FFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f);
        hint.setPadding(Ui.dp(context, 4), 0, 0, Ui.dp(context, 2));
        wrap.addView(hint);
        return wrap;
    }

    private void buildTopRow(LinearLayout content) {
        content.addView(sectionHeader(Loc.s(context, "Display & sound")));
        LinearLayout cols = new LinearLayout(context);
        cols.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 100));
        content.addView(cols, rowLp);

        int brightness = readBrightnessPercent();
        brightnessValue = valueLabel();
        brightnessValue.setText(brightness + "%");
        brightnessValue.setGravity(Gravity.CENTER);
        cols.addView(sliderColumn(Loc.s(context, "Brightness"),
                brightnessValue, brightness, new PanelVerticalSlider.Listener() {
                    @Override
                    public void onProgress(int percent, boolean released) {
                        brightnessValue.setText(percent + "%");
                        long now = SystemClock.uptimeMillis();
                        if (!released && percent == lastBrightnessPercent) return;
                        if (!released && now - lastBrightnessAt < 50) return;
                        lastBrightnessPercent = percent;
                        lastBrightnessAt = now;
                        DisplayTuner.setBrightness(percent);
                    }
                }), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        brightnessSlider = lastSlider;

        View gap = new View(context);
        cols.addView(gap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 6)));

        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        int max = 15;
        int cur = 8;
        if (audio != null) {
            max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            cur = Math.max(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        }
        final int volumeMax = max;
        int volumePercent = Math.round(cur * 100f / max);
        volumeValue = valueLabel();
        volumeValue.setText(volumePercent + "%");
        volumeValue.setGravity(Gravity.CENTER);
        cols.addView(sliderColumn(Loc.s(context, "Volume"),
                volumeValue, volumePercent, new PanelVerticalSlider.Listener() {
                    @Override
                    public void onProgress(int percent, boolean released) {
                        volumeValue.setText(percent + "%");
                        long now = SystemClock.uptimeMillis();
                        if (!released && percent == lastVolumePercent) return;
                        if (!released && now - lastVolumeAt < 50) return;
                        lastVolumePercent = percent;
                        lastVolumeAt = now;
                        AudioManager am = (AudioManager) context
                                .getSystemService(Context.AUDIO_SERVICE);
                        if (am == null) return;
                        try {
                            am.setStreamVolume(AudioManager.STREAM_MUSIC,
                                    Math.round(percent * volumeMax / 100f), 0);
                        } catch (Throwable ignored) {
                        }
                    }
                }), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        volumeSlider = lastSlider;
    }


    private void buildAutoPerfRow(LinearLayout content) {
        content.addView(sectionHeader(Loc.s(context, "Auto") + " · "
                + Loc.s(context, "Performance")));
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        content.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 30)));
        TextView chip = chip("", true);
        chip.setMinHeight(0);
        chip.setPadding(Ui.dp(context, 1), 0, Ui.dp(context, 1), 0);
        chip.setAutoSizeTextTypeUniformWithConfiguration(
                7, 9, 1, TypedValue.COMPLEX_UNIT_SP);
        chip.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                AutoPerfMode.setEnabled(context, !prefs.autoPerfEnabled());
                syncChips();
            }
        });
        row.addView(chip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerNav(chip);
        autoPerfChip = chip;
        styleAutoPerfChip(prefs.autoPerfEnabled());
    }

    private void styleAutoPerfChip(boolean selected) {
        if (autoPerfChip == null) return;
        autoPerfChip.setText(Loc.s(context, "AUTO") + " "
                + Loc.s(context, selected ? "ON" : "OFF"));
        autoPerfChip.setTypeface(selected ? Fonts.uiBold() : Fonts.uiMedium());
        if (selected) {
            autoPerfChip.setTextColor(0xFF071018);
            autoPerfChip.setBackground(Ui.rounded(accent(), Ui.dpf(context, 11),
                    0xFFFFFFFF, Ui.dpf(context, 2)));
        } else {
            autoPerfChip.setTextColor(TEXT);
            autoPerfChip.setBackground(Ui.rounded(0x12FFFFFF, Ui.dpf(context, 10),
                    0x26FFFFFF, Ui.dpf(context, 1)));
        }
    }

    private void buildPerfRow(LinearLayout content) {
        content.addView(sectionHeader(Loc.s(context, "Performance")));
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        content.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 30)));

        String selected = currentPerf();
        String[] presets = PerfProfiles.PRESETS;
        for (int i = 0; i < presets.length; i++) {
            final String profile = presets[i];
            TextView chip = chip(Loc.s(context, profile), true);
            chip.setMinHeight(0);
            chip.setPadding(Ui.dp(context, 1), 0, Ui.dp(context, 1), 0);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setAutoSizeTextTypeUniformWithConfiguration(
                    6, 9, 1, TypedValue.COMPLEX_UNIT_SP);
            chip.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    Haptics.click(v);
                    applyPerformance(profile);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i < presets.length - 1) lp.rightMargin = Ui.dp(context, 5);
            row.addView(chip, lp);
            registerNav(chip);
            perfChips.add(chip);
            perfNames.add(profile);
            styleProfileChip(chip, profile, profile.equals(selected));
        }
    }


    private void buildFanRow(LinearLayout content) {
        fanHeader = sectionHeader(Loc.s(context, "Fan"));
        content.addView(fanHeader);
        int[] fanAll = new int[]{
                FAN_SMALL, FAN_MEDIUM, FAN_LARGE, FAN_HOLD,
                FAN_OFF, FAN_SMART, FAN_HIGH, FAN_CUSTOM
        };
        int fanSelected = prefs.fanAppMode();
        for (int r = 0; r < 2; r++) {
            LinearLayout gridRow = new LinearLayout(context);
            gridRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams gridRowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 26));
            if (r == 0) gridRowLp.bottomMargin = Ui.dp(context, 6);
            content.addView(gridRow, gridRowLp);
            if (r == 0) fanManualRow1 = gridRow;
            else fanManualRow2 = gridRow;
            for (int c = 0; c < 4; c++) {
                int idx = r * 4 + c;
                if (idx >= fanAll.length) break;
                final int fanMode = fanAll[idx];
                TextView chip = chip(Loc.s(context, fanName(fanMode)), true);
                chip.setMinHeight(0);
                chip.setPadding(Ui.dp(context, 1), 0, Ui.dp(context, 1), 0);
                chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
                chip.setAutoSizeTextTypeUniformWithConfiguration(
                        6, 9, 1, TypedValue.COMPLEX_UNIT_SP);
                chip.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        Haptics.click(v);
                        applyFan(fanMode);
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c < 3) lp.rightMargin = Ui.dp(context, 5);
                gridRow.addView(chip, lp);
                registerNav(chip);
                fanChips.add(chip);
                fanValues.add(fanMode);
                styleFanChip(chip, fanMode, fanMode == fanSelected);
            }
        }

        fanAutoRow = new LinearLayout(context);
        fanAutoRow.setOrientation(LinearLayout.HORIZONTAL);
        fanAutoRow.setVisibility(GONE);
        content.addView(fanAutoRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 26)));
        String autoBias = prefs.autoPerfFanBias();
        for (int i = 0; i < AutoPerfTuner.FAN_BIAS_IDS.length; i++) {
            final String bias = AutoPerfTuner.FAN_BIAS_IDS[i];
            TextView chip = chip(AutoPerfMode.fanBiasLabel(context, bias), true);
            chip.setMinHeight(0);
            chip.setPadding(Ui.dp(context, 1), 0, Ui.dp(context, 1), 0);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setAutoSizeTextTypeUniformWithConfiguration(
                    6, 9, 1, TypedValue.COMPLEX_UNIT_SP);
            chip.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    Haptics.click(v);
                    applyAutoFanBias(bias);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i < AutoPerfTuner.FAN_BIAS_IDS.length - 1) lp.rightMargin = Ui.dp(context, 5);
            fanAutoRow.addView(chip, lp);
            registerNav(chip);
            autoFanChips.add(chip);
            autoFanBiases.add(bias);
            styleAutoFanChip(chip, bias, bias.equals(autoBias));
        }

        content.addView(sectionHeader(Loc.s(context, "Refresh rate")));
        LinearLayout refreshRow = new LinearLayout(context);
        refreshRow.setOrientation(LinearLayout.HORIZONTAL);
        content.addView(refreshRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 30)));

        DisplayTuner.Snapshot snapshot = null;
        try {
            snapshot = DisplayTuner.read(context);
        } catch (Throwable ignored) {
        }
        int current = 0;
        int[] rates = new int[]{60, 120};
        if (snapshot != null) {
            rates = snapshot.refreshRates;
            current = snapshot.minRefresh <= 0 ? 0 : snapshot.minRefresh;
        }
        addRefreshChip(refreshRow, Loc.s(context, "Auto"), 0, current == 0);
        for (int hz : rates) {
            if (hz < 30) continue;
            addRefreshChip(refreshRow, hz + " Hz", hz, hz == current);
        }
    }

    private TextView sectionHeader(String text) {
        TextView header = new LTextView(context);
        header.setText(text);
        header.setAllCaps(true);
        header.setTextColor(0x99FFFFFF);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        header.setLetterSpacing(0.14f);
        header.setTypeface(Fonts.uiMedium());
        header.setPadding(Ui.dp(context, 4), Ui.dp(context, 7), 0, Ui.dp(context, 3));
        return header;
    }


    private View sliderColumn(String title, TextView value, int percent,
                              PanelVerticalSlider.Listener listener) {
        LinearLayout column = sectionCard();
        column.setPadding(Ui.dp(context, 10), Ui.dp(context, 7),
                Ui.dp(context, 10), Ui.dp(context, 6));
        column.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = sectionLabel(title);
        label.setGravity(Gravity.START);
        label.setPadding(0, 0, 0, 0);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f);
        head.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        value.setTextColor(0xFFFFFFFF);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        value.setGravity(Gravity.END);
        head.addView(value, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        PanelVerticalSlider slider = new PanelVerticalSlider(context);
        slider.setHorizontal(true);
        lastSlider = slider;
        registerNav(slider, 11f);
        slider.setProgress(percent);
        slider.setListener(listener);
        column.addView(slider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return column;
    }

    // ------------------------------------------------------------------
    // Controller navigation
    // ------------------------------------------------------------------

    private void registerNav(View v) {
        registerNav(v, 10f);
    }

    /** @param radiusDp corner radius of the control; the ring follows it. */
    private void registerNav(View v, float radiusDp) {
        if (v == null || navItems.contains(v)) return;
        navItems.add(v);
        navRadii.put(v, radiusDp);
    }

    private int[] centerOf(View v) {
        int[] p = new int[2];
        v.getLocationOnScreen(p);
        return new int[]{p[0] + v.getWidth() / 2, p[1] + v.getHeight() / 2};
    }

    private static String navLabel(View v) {
        if (v == null) return "none";
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            return "chip:" + (t == null ? "?" : t);
        }
        if (v instanceof PanelVerticalSlider) return "slider";
        return v.getClass().getSimpleName();
    }

    private void focusItem(View v) {
        if (v == navFocus) return;
        navFocus = v;
        if (v == null) {
            if (navRing != null) navRing.setBounds(0, 0, 0, 0);
            return;
        }
        if (navRing == null) {
            navRing = new FocusRingDrawable(context, ThemeColors.accent());
            getOverlay().add(navRing);
        }
        Float radius = navRadii.get(v);
        navRing.setRingRadius(Ui.dpf(context, radius == null ? 10f : radius));
        updateRingBounds();
        ensureVisible(v);
    }

    private void updateRingBounds() {
        if (navRing == null || navFocus == null) return;
        int[] loc = new int[2];
        int[] self = new int[2];
        navFocus.getLocationOnScreen(loc);
        getLocationOnScreen(self);
        int left = loc[0] - self[0];
        int top = loc[1] - self[1];
        navRing.setBounds(left, top, left + navFocus.getWidth(),
                top + navFocus.getHeight());
    }

    /** The row (direct child of the scrolled content) that holds a control. */
    private View rowOf(View v) {
        if (scroll == null || v == null) return null;
        View content = scroll.getChildAt(0);
        if (content == null) return null;
        View cur = v;
        while (cur != null && cur.getParent() != null
                && cur.getParent() != content) {
            if (!(cur.getParent() instanceof View)) return null;
            cur = (View) cur.getParent();
        }
        return cur != null && cur.getParent() == content ? cur : null;
    }

    private void ensureVisible(View v) {
        if (scroll == null || v == null) return;
        View row = rowOf(v);
        View target = row != null ? row : v;
        int[] item = new int[2];
        int[] host = new int[2];
        target.getLocationOnScreen(item);
        scroll.getLocationOnScreen(host);
        int top = item[1] - host[1];
        int bottom = top + target.getHeight();
        int viewport = scroll.getHeight();
        int pad = Ui.dp(context, 10);
        if (bottom - top <= viewport - pad * 2) {
            // The whole row fits: show all of it, so card titles stay visible.
            if (top < pad) scroll.scrollBy(0, top - pad);
            else if (bottom > viewport - pad) scroll.scrollBy(0, bottom - viewport + pad);
        } else {
            int[] f = new int[2];
            v.getLocationOnScreen(f);
            int vTop = f[1] - host[1];
            int vBottom = vTop + v.getHeight();
            if (vTop < pad) scroll.scrollBy(0, vTop - pad);
            else if (vBottom > viewport - pad) scroll.scrollBy(0, vBottom - viewport + pad);
        }
        updateRingBounds();
    }

    private final Runnable ringRefresh = new Runnable() {
        @Override
        public void run() {
            updateRingBounds();
        }
    };

    private void moveFocus(int dx, int dy) {
        if (navItems.isEmpty()) return;
        if (navFocus == null) {
            focusItem(navItems.get(0));
            return;
        }
        int[] c = centerOf(navFocus);
        int minStep = Ui.dp(context, 14);
        View focusRow = rowOf(navFocus);
        View best = null;
        double bestScore = Double.MAX_VALUE;
        // Horizontal moves prefer the same row first, so left/right walks the
        // cards or the button row instead of jumping diagonally.
        for (int pass = 0; pass < 2 && best == null; pass++) {
            for (View v : navItems) {
                if (v == navFocus || v.getVisibility() != View.VISIBLE || !v.isShown()) continue;
                if (dx != 0 && pass == 0 && rowOf(v) != focusRow) continue;
                int[] p = centerOf(v);
                int vx = p[0] - c[0];
                int vy = p[1] - c[1];
                if (dx != 0 && Integer.signum(vx) != dx) continue;
                if (dy != 0 && Integer.signum(vy) != dy) continue;
                // Centred chips differ by a pixel or two, so a pure vertical
                // neighbour could otherwise count as "left" and win.
                if (dx != 0 && Math.abs(vx) < minStep) continue;
                if (dy != 0 && Math.abs(vy) < minStep) continue;
                double primary = dx != 0 ? Math.abs(vx) : Math.abs(vy);
                double perp = dx != 0 ? Math.abs(vy) : Math.abs(vx);
                if (primary < 1) continue;
                double score = primary + perp * 1.8;
                if (score < bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
        }
        if (best != null) focusItem(best);
    }

    /** @return true when the key was consumed. */
    boolean handleControllerKey(String key, boolean down, boolean repeat) {
        if ("BTN_SOUTH".equals(key) || "BTN_GAMEPAD".equals(key)
                || "KEY_ENTER".equals(key)) {
            if (down) {
                navLongFired = false;
                main.removeCallbacks(navLongPress);
                main.postDelayed(navLongPress,
                        android.view.ViewConfiguration.getLongPressTimeout());
            } else if (!repeat) {
                main.removeCallbacks(navLongPress);
                if (!navLongFired && navFocus != null) navFocus.performClick();
            }
            return true;
        }
        if (!down && !repeat) return true;
        if (navFocus == null) {
            focusItem(navItems.isEmpty() ? null : navItems.get(0));
            if (!repeat) return true;
        }
        switch (key) {
            case "BTN_DPAD_UP":
                moveFocus(0, -1);
                return true;
            case "BTN_DPAD_DOWN":
                moveFocus(0, 1);
                return true;
            case "BTN_DPAD_LEFT":
                moveFocus(-1, 0);
                return true;
            case "BTN_DPAD_RIGHT":
                moveFocus(1, 0);
                return true;
            case "BTN_EAST":
            case "KEY_BACK":
                dismissAnimated();
                return true;
            default:
                return false;
        }
    }

    private int stickNavDir = -1;
    private long lastStickNav;
    private PanelVerticalSlider stickAdjustSlider;
    private int stickAdjustSign;

    private final Runnable stickNavRepeat = new Runnable() {
        @Override
        public void run() {
            if (stickNavDir < 0) return;
            stepFocus(stickNavDir);
            main.postDelayed(this, 180L);
        }
    };

    private final Runnable stickAdjustRepeat = new Runnable() {
        @Override
        public void run() {
            if (stickAdjustSlider == null || stickAdjustSign == 0) return;
            stickAdjustSlider.nudge(stickAdjustSign * 2);
            main.postDelayed(this, 90L);
        }
    };

    private void stepFocus(int dir) {
        if (dir == 0) moveFocus(-1, 0);
        else if (dir == 1) moveFocus(1, 0);
        else if (dir == 2) moveFocus(0, -1);
        else moveFocus(0, 1);
    }

    /** Left stick: one focus step per deflection, fast repeat while held. */
    boolean handleControllerStick(float x, float y) {
        float ax = Math.abs(x);
        float ay = Math.abs(y);
        if (Math.max(ax, ay) < 0.5f) {
            stickNavDir = -1;
            main.removeCallbacks(stickNavRepeat);
            return true;
        }
        int dir = ax >= ay ? (x < 0 ? 0 : 1) : (y < 0 ? 2 : 3);
        if (navFocus == null) {
            focusItem(navItems.isEmpty() ? null : navItems.get(0));
            return true;
        }
        if (dir != stickNavDir) {
            stickNavDir = dir;
            stepFocus(dir);
            main.removeCallbacks(stickNavRepeat);
            main.postDelayed(stickNavRepeat, 340L);
        }
        return true;
    }

    /**
     * The right stick is reserved for the sliders: it adjusts the last slider the
     * D-pad touched (brightness by default) and never moves focus.
     */
    boolean handleControllerAxis(int code, float value) {
        // Only the slider under the ring responds. If nothing is focused yet,
        // the first stick movement focuses brightness and starts there.
        if (navFocus == null) focusItem(brightnessSlider);
        if (!(navFocus instanceof PanelVerticalSlider)) return true;
        PanelVerticalSlider slider = (PanelVerticalSlider) navFocus;
        if (Math.abs(value) < 0.5f) {
            stickAdjustSlider = null;
            stickAdjustSign = 0;
            main.removeCallbacks(stickAdjustRepeat);
            return true;
        }
        // ABS_RZ reports stick-up as a negative value; flip it so up increases.
        float dir = -value;
        int sign = dir > 0 ? 1 : -1;
        if (slider != stickAdjustSlider || sign != stickAdjustSign) {
            long now = SystemClock.uptimeMillis();
            if (now - lastStickAdjust < 80) return true;
            lastStickAdjust = now;
            stickAdjustSlider = slider;
            stickAdjustSign = sign;
            slider.nudge(sign * 3);
            main.removeCallbacks(stickAdjustRepeat);
            main.postDelayed(stickAdjustRepeat, 300L);
        }
        return true;
    }

    private void buildScreenshot(LinearLayout content) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        content.addView(sectionHeader(Loc.s(context, "Tools")));
        content.addView(row, rowLp);

        TextView shot = actionButton("Screenshot");
        shot.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                takeScreenshot();
            }
        });
        shot.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                Haptics.longPress(v);
                startRegionCapture();
                return true;
            }
        });
        LinearLayout.LayoutParams shotLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        shotLp.rightMargin = Ui.dp(context, 4);
        row.addView(shot, shotLp);
        registerNav(shot, 14f);

        TextView record = actionButton("Record");
        record.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                startRecording(false);
            }
        });
        record.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                Haptics.longPress(v);
                startRecording(true);
                return true;
            }
        });
        LinearLayout.LayoutParams recordLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        recordLp.rightMargin = Ui.dp(context, 4);
        row.addView(record, recordLp);
        registerNav(record, 14f);

        TextView mapper = actionButton("Map");
        mapper.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                openTouchMapperOverlay();
            }
        });
        row.addView(mapper, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        registerNav(mapper, 14f);
    }

    /**
     * Opens the in-game Touch Mapper overlay, never the Touch Mapper app. When the
     * app behind the panel has no touch map yet, the mapper is enabled for that
     * app only, so every edit made from here is stored against it.
     */
    private void openTouchMapperOverlay() {
        TouchMapStore store = new TouchMapStore(context);
        String target = ForegroundApp.read(context);
        boolean usable = target != null && !target.isEmpty()
                && !target.equals(context.getPackageName())
                && !target.equals("com.android.systemui")
                && !target.equals("android");
        if (usable && !store.isAppEnabled(target)) {
            // Bind the mapper (and every later edit) to the app behind the panel.
            store.setTarget(target);
            store.setAppEnabled(target, true);
        } else if (usable) {
            store.setTarget(target);
        } else if (!store.enabled()) {
            toast(Loc.s(context, "Touch Mapper is off"));
            return;
        }
        dismissAnimated();
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                TouchMapService.start(context);
                TouchMapService.refresh(context);
            }
        }, 150L);
    }

    private TextView actionButton(String label) {
        TextView button = new LTextView(context);
        button.setText(Loc.s(context, label));
        button.setSingleLine(true);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        button.setTypeface(Fonts.uiMedium());
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(Ui.dp(context, 38));
        button.setEllipsize(android.text.TextUtils.TruncateAt.END);
        button.setPadding(Ui.dp(context, 2), 0, Ui.dp(context, 2), 0);
        button.setBackground(Ui.rounded(0x12FFFFFF, Ui.dpf(context, 13),
                0x26FFFFFF, Ui.dpf(context, 1)));
        return button;
    }

    /**
     * Opens the launcher's screen recorder and starts a capture without showing
     * its UI. Long press limits the capture to the app chosen in the system prompt.
     */
    private void startRecording(final boolean singleApp) {
        dismissAnimated();
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                Intent intent = new Intent(context, ScreenRecorderActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (!ScreenRecorderService.isRecording()
                        && !ScreenRecorderService.isSaving()) {
                    // Invisible start: the recorder UI never appears.
                    if (singleApp) {
                        intent.putExtra(ScreenRecorderActivity.EXTRA_QUICK_START_SINGLE_APP,
                                true);
                    } else {
                        intent.putExtra(ScreenRecorderActivity.EXTRA_QUICK_START, true);
                    }
                }
                try {
                    context.startActivity(intent);
                } catch (Throwable t) {
                    toast(Loc.s(context, "Could not start recording."));
                }
            }
        }, 140L);
    }

    private void addRefreshChip(LinearLayout card, String label, int hz, final boolean selected) {
        TextView chip = chip(label, true);
        chip.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                DisplayTuner.setRefresh(context, hz, hz == 0);
                refreshSelection = hz;
                styleRefreshChips();
            }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rlp.rightMargin = Ui.dp(context, 5);
        card.addView(chip, rlp);
        registerNav(chip);
        refreshChips.add(chip);
        refreshValues.add(hz);
        styleChip(chip, selected);
    }

    private void styleRefreshChips() {
        for (int i = 0; i < refreshChips.size(); i++) {
            styleChip(refreshChips.get(i), refreshValues.get(i) == refreshSelection);
        }
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void applyPerformance(final String name) {
        for (int i = 0; i < perfChips.size(); i++) {
            styleProfileChip(perfChips.get(i), perfNames.get(i),
                    perfNames.get(i).equals(name));
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    AutoPerfMode.stopForManual(context);
                    PerfTuner.State state = PerfTuner.readState(context);
                    boolean custom = PerfProfiles.CUSTOM.equals(name);
                    TuneStore store = new TuneStore(context);
                    if (PerfProfiles.STOCK.equals(name)) {
                        // STOCK hands CPU/GPU/clocks/governors back to the system.
                        PerfTuner.releaseClocksToSystem(context);
                        TuneConfig old = store.global();
                        TuneConfig cfg = state != null
                                ? TuneConfig.systemDefaults(state,
                                        old != null ? old.fanMode : prefs.fanAppMode(),
                                        old != null ? old.fanPct : prefs.fanManualPercent(),
                                        old != null ? old.performanceMode : 0,
                                        PerfProfiles.STOCK)
                                : (old != null ? old : new TuneConfig());
                        cfg.profile = PerfProfiles.STOCK;
                        if (old != null) cfg.fanSpeed = old.fanSpeed;
                        store.setGlobal(cfg);
                        prefs.setPerfHoldEnabled(false);
                        prefs.clearTuneTargets();
                        PerfTuneService.stop(context);
                        main.post(new Runnable() {
                            @Override public void run() { syncChips(); }
                        });
                        toast(name + " " + Loc.s(context, "APPLIED"));
                        return;
                    }
                    TuneConfig stored;
                    if (custom) {
                        stored = store.custom();
                        if (stored == null) {
                            // First use starts from whichever tuning is active.
                            stored = store.global();
                        }
                        if (stored == null && state != null) {
                            stored = TuneConfig.fromState(state);
                        }
                    } else {
                        stored = store.preset(name);
                    }
                    PerfProfiles.Spec factory = PerfProfiles.get(
                            custom ? PerfProfiles.MEDIUM : name, state);
                    int p0Max = stored != null && stored.p0Max > 0
                            ? stored.p0Max : factory.p0Max;
                    int p0Min = stored != null ? stored.p0Min : factory.p0Min;
                    int p6Max = stored != null && stored.p6Max > 0
                            ? stored.p6Max : factory.p6Max;
                    int p6Min = stored != null ? stored.p6Min : factory.p6Min;
                    int gpuMax = stored != null && stored.gpuMax > 0
                            ? stored.gpuMax : factory.gpuMax;
                    int gpuMin = stored != null ? stored.gpuMin : factory.gpuMin;
                    String gov = stored != null && stored.p0Gov != null
                            && !stored.p0Gov.isEmpty() ? stored.p0Gov : factory.governor;
                    PerfTuner.Root.ensure();
                    PerfTuner.setCpu(state.efficiency, p0Max, p0Min, gov);
                    PerfTuner.setCpu(state.performance, p6Max, p6Min, gov);
                    PerfTuner.setGpu(state.gpu, gpuMax, gpuMin);

                    prefs.setTuneTargets(p0Max, p0Min, gov, p6Max, p6Min, gov, gpuMax, gpuMin);
                    prefs.setPerfHoldEnabled(true);
                    // Applying a preset from Quick Controls is an explicit opt-in
                    // to the background tuner services.
                    prefs.setTunerServicesEnabled(true);
                    prefs.setHoldMode(PerfTuner.currentMode(context));
                    TuneConfig cfg = store.global();
                    if (cfg == null) cfg = new TuneConfig();
                    cfg.p0Max = p0Max;
                    cfg.p0Min = p0Min;
                    cfg.p6Max = p6Max;
                    cfg.p6Min = p6Min;
                    cfg.gpuMax = gpuMax;
                    cfg.gpuMin = gpuMin;
                    cfg.p0Gov = gov;
                    cfg.p6Gov = gov;
                    if (custom && stored != null) {
                        cfg.performanceMode = stored.performanceMode;
                    }
                    cfg.profile = name;
                    store.setGlobal(cfg);
                    PerfTuneService.start(context);
                    if (store.hasOverrides()) PerAppTuneService.start(context);
                    main.post(new Runnable() {
                        @Override public void run() { syncChips(); }
                    });
                    toast(name + " " + Loc.s(context, "APPLIED"));
                } catch (Throwable t) {
                    toast(Loc.s(context, "Could not apply the preset"));
                }
            }
        });
    }

    private void applyFan(final int mode) {
        for (int i = 0; i < fanChips.size(); i++) {
            styleFanChip(fanChips.get(i), fanValues.get(i), fanValues.get(i) == mode);
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    AutoPerfMode.stopForManualFan(context);
                    new FanProfile(mode, prefs.fanManualPercent(), prefs.fanCurve())
                            .saveToPrefs(prefs);
                    if (mode == FAN_SMART && !prefs.hasFanStockCurve()) {
                        // Untouched STOCK = system controls the fan.
                        FanControl.handBack(context);
                    } else {
                        boolean managed = FanProfile.isLoopMode(prefs, mode);
                        if (managed) {
                            // Picking a Pavo fan mode is an explicit opt-in.
                            prefs.setFanControlEnabled(true);
                            FanControl.start(context);
                        } else {
                            FanControl.stop(context);
                            if (mode == FAN_OFF && prefs.fanControlEnabled()) PerfTuner.setFanOff(context);
                        }
                        if (mode == FAN_HOLD) {
                            prefs.setPerfHoldEnabled(true);
                            prefs.setTunerServicesEnabled(true);
                            PerfTuneService.start(context);
                        }
                    }
                    main.post(new Runnable() {
                        @Override public void run() { syncChips(); }
                    });
                    toast(Loc.s(context, fanName(mode)));
                } catch (Throwable t) {
                    toast(Loc.s(context, "Could not apply the fan preset"));
                }
            }
        });
    }

    private void applyAutoFanBias(final String bias) {
        if (!prefs.autoPerfEnabled()) return;
        AutoPerfMode.setFanBias(context, bias);
        styleAutoFanChips();
        toast(Loc.s(context, "AUTO") + " · " + AutoPerfMode.fanBiasLabel(context, bias));
    }

    /** Long press: free the screen, drag a rectangle, save that crop. */
    private void startRegionCapture() {
        dismissAnimated();
        QuickPanelEdgeHandle.hide();
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                RegionCapture.start(context);
            }
        }, 220L);
    }

    private void takeScreenshot() {
        dismissAnimated();
        QuickPanelEdgeHandle.hide();
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                final File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "Pavo Screenshots");
                final String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss",
                        Locale.US).format(new Date());
                final File file = new File(dir, "Aurora_" + stamp + ".png");
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean ok = false;
                        try {
                            if (!dir.exists()) dir.mkdirs();
                            ok = PServer.available() && PServer.run("screencap -p "
                                    + shellQuote(file.getAbsolutePath()));
                        } catch (Throwable ignored) {
                        }
                        try {
                            Thread.sleep(700L);
                        } catch (InterruptedException ignored) {
                        }
                        final boolean captured = ok && file.isFile() && file.length() > 0;
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                QuickPanelEdgeHandle.show();
                            }
                        });
                        if (captured) {
                            MediaScannerConnection.scanFile(context,
                                    new String[]{file.getAbsolutePath()},
                                    new String[]{"image/png"}, null);
                            toast(Loc.s(context, "Screenshot saved"));
                        } else {
                            toast(Loc.s(context, "Screenshot needs PServer/root"));
                        }
                    }
                });
            }
        }, 140L);
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    private String currentPerf() {
        try {
            TuneStore store = new TuneStore(context);
            TuneConfig global = store.global();
            if (global != null && global.profile != null) {
                String profile = global.profile.toUpperCase(Locale.US);
                if (PerfProfiles.isPreset(profile)) return profile;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void syncChips() {
        boolean auto = prefs.autoPerfEnabled();
        styleAutoPerfChip(auto);
        String perf = currentPerf();
        for (int i = 0; i < perfChips.size(); i++) {
            styleProfileChip(perfChips.get(i), perfNames.get(i),
                    perfNames.get(i).equals(perf));
        }
        if (fanHeader != null) {
            fanHeader.setText(auto
                    ? Loc.s(context, "Fan") + " · " + Loc.s(context, "Auto")
                    : Loc.s(context, "Fan"));
        }
        if (fanManualRow1 != null) fanManualRow1.setVisibility(auto ? GONE : VISIBLE);
        if (fanManualRow2 != null) fanManualRow2.setVisibility(auto ? GONE : VISIBLE);
        if (fanAutoRow != null) fanAutoRow.setVisibility(auto ? VISIBLE : GONE);
        int fan = prefs.fanAppMode();
        for (int i = 0; i < fanChips.size(); i++) {
            styleFanChip(fanChips.get(i), fanValues.get(i), fanValues.get(i) == fan);
        }
        styleAutoFanChips();
        if (navFocus != null && !navFocus.isShown()) navFocus = null;
    }

    private void styleAutoFanChips() {
        String bias = prefs.autoPerfFanBias();
        for (int i = 0; i < autoFanChips.size() && i < autoFanBiases.size(); i++) {
            styleAutoFanChip(autoFanChips.get(i), autoFanBiases.get(i),
                    autoFanBiases.get(i).equals(bias));
        }
    }

    private static String fanName(int mode) {
        switch (mode) {
            case FAN_OFF:
                return "OFF";
            case FAN_SMART:
                return "STOCK";
            case FAN_HIGH:
                return "HIGH";
            case FAN_SMALL:
                return "SMALL";
            case FAN_MEDIUM:
                return "MEDIUM";
            case FAN_LARGE:
                return "LARGE";
            case FAN_HOLD:
                return "HOLD";
            case FAN_CUSTOM:
                return "CUSTOM";
            default:
                return "STOCK";
        }
    }

    // ------------------------------------------------------------------
    // UI helpers
    // ------------------------------------------------------------------

    private LinearLayout sectionCard() {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(Ui.dp(context, 12), Ui.dp(context, 8),
                Ui.dp(context, 12), Ui.dp(context, 10));
        card.setBackground(Ui.rounded(CARD_FILL, Ui.dpf(context, 14),
                CARD_EDGE, Ui.dpf(context, 1)));
        return card;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(context, 8);
        return lp;
    }

    private LinearLayout chipRow() {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView sectionLabel(String text) {
        TextView label = new LTextView(context);
        label.setText(text);
        label.setAllCaps(true);
        label.setTextColor(LABEL);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
        label.setLetterSpacing(0.12f);
        label.setTypeface(Fonts.uiMedium());
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, 0, 0, Ui.dp(context, 6));
        return label;
    }

    private LinearLayout sliderHead(String title, TextView value) {
        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(sectionLabel(title),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(value);
        return head;
    }

    private TextView valueLabel() {
        TextView value = new LTextView(context);
        value.setTextColor(accent());
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        value.setTypeface(Fonts.uiMedium());
        value.setGravity(Gravity.END);
        return value;
    }

    private TextView chip(String label, boolean small) {
        TextView chip = new LTextView(context);
        chip.setText(sentenceCase(label));
        chip.setTag(sentenceCase(label));
        chip.setAllCaps(false);
        chip.setTextColor(TEXT);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, small ? 7.5f : 8.5f);
        chip.setLetterSpacing(0f);
        chip.setTypeface(Fonts.uiMedium());
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setMinHeight(Ui.dp(context, small ? 24 : 34));
        chip.setPadding(Ui.dp(context, 7), Ui.dp(context, 2),
                Ui.dp(context, 7), Ui.dp(context, 2));
        chip.setBackground(Ui.rounded(0x12FFFFFF, Ui.dpf(context, 10),
                0x26FFFFFF, Ui.dpf(context, 1)));
        return chip;
    }

    /** "MEDIUM" becomes "Medium"; strings without upper-case letters are left alone. */
    private static String sentenceCase(String text) {
        if (text == null || text.isEmpty() || !text.equals(text.toUpperCase(Locale.ROOT))
                || text.equals(text.toLowerCase(Locale.ROOT))) {
            return text;
        }
        String lower = text.toLowerCase(Locale.getDefault());
        return lower.substring(0, 1).toUpperCase(Locale.getDefault()) + lower.substring(1);
    }

    /** Selected chips get a tick, bold type, a white edge and a soft coloured glow. */
    private void markSelected(TextView chip, boolean selected, int glowColor) {
        markSelected(chip, selected, glowColor, true);
    }

    /** @param tick false where the label already fills the chip and a tick would crop it. */
    private void markSelected(TextView chip, boolean selected, int glowColor, boolean tick) {
        Object base = chip.getTag();
        if (base instanceof String) {
            chip.setText(selected && tick ? base + " \u2713" : (String) base);
        }
        chip.setTypeface(selected ? Fonts.uiBold() : Fonts.uiMedium());
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            chip.setElevation(selected ? Ui.dpf(context, 6) : 0f);
            chip.setOutlineSpotShadowColor(glowColor);
            chip.setOutlineAmbientShadowColor(glowColor);
        }
    }

    private LinearLayout.LayoutParams stackedChipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 0, 1f);
        lp.bottomMargin = Ui.dp(context, 4);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        return lp;
    }

    private LinearLayout.LayoutParams chipWrapLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(context, 4);
        return lp;
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = Ui.dp(context, 4);
        return lp;
    }

    private void styleChip(TextView chip, boolean selected) {
        if (chip == null) return;
        markSelected(chip, selected, accent());
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(Ui.rounded(accent(), Ui.dpf(context, 11),
                    0xFFFFFFFF, Ui.dpf(context, 2)));
        } else {
            chip.setTextColor(TEXT);
            chip.setBackground(Ui.rounded(0x12FFFFFF, Ui.dpf(context, 10),
                    0x26FFFFFF, Ui.dpf(context, 1)));
        }
    }

    /** Fan chips keep the Fan Control app's per-mode colour. */
    private void styleFanChip(TextView chip, int mode, boolean selected) {
        if (chip == null) return;
        int color = fanModeColor(mode);
        markSelected(chip, selected, color);
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(Ui.rounded(color, Ui.dpf(context, 11),
                    0xFFFFFFFF, Ui.dpf(context, 2)));
        } else {
            chip.setTextColor(HeatColor.mixColor(color, 0xFFFFFFFF, 0.38f));
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x1C),
                    Ui.dpf(context, 10), HeatColor.withAlpha(color, 0x77),
                    Ui.dpf(context, 1)));
        }
    }

    private void styleAutoFanChip(TextView chip, String bias, boolean selected) {
        if (chip == null) return;
        int color = AutoPerfMode.fanBiasColor(bias);
        markSelected(chip, selected, color);
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(Ui.rounded(color, Ui.dpf(context, 11),
                    0xFFFFFFFF, Ui.dpf(context, 2)));
        } else {
            chip.setTextColor(HeatColor.mixColor(color, 0xFFFFFFFF, 0.38f));
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x1C),
                    Ui.dpf(context, 10), HeatColor.withAlpha(color, 0x77),
                    Ui.dpf(context, 1)));
        }
    }

    private static int fanModeColor(int mode) {
        // Mirrors FanActivity.presetColor so the panel matches Fan Control.
        if (mode == FAN_SMALL) return HeatColor.ramp(1f);
        if (mode == FAN_MEDIUM) return HeatColor.ramp(1f / 3f);
        if (mode == FAN_LARGE) return HeatColor.ramp(0f);
        if (mode == FAN_HOLD) return 0xFF4DD0E1;
        if (mode == FAN_OFF) return 0xFF8C98A4;
        if (mode == FAN_SMART) return 0xFF5FB8FF;
        if (mode == FAN_HIGH) return 0xFFFF9F43;
        if (mode == FAN_CUSTOM) return 0xFFB98CFF;
        return 0xFFB98CFF;
    }

    /** Same colours and chip shape as the Performance Tuner's preset buttons. */
    private void styleProfileChip(TextView chip, String profile, boolean selected) {
        if (chip == null) return;
        int color = PerformanceTunerActivity.profileColor(profile);
        int light = PerformanceTunerActivity.lighten(color, 0.36f);
        chip.setTextColor(selected ? PerformanceTunerActivity.DARK_TEXT : light);
        markSelected(chip, selected, color, false);
        if (selected) {
            chip.setBackground(Ui.rounded(color, Ui.dpf(context, 13),
                    0xFFFFFFFF, Ui.dpf(context, 2)));
        } else {
            chip.setBackground(Ui.rounded(
                    PerformanceTunerActivity.withAlpha(color, 0x2C), Ui.dpf(context, 13),
                    PerformanceTunerActivity.withAlpha(color, 0x88), Ui.dpf(context, 1)));
        }
    }

    private static int accent() {
        return ThemeColors.accent();
    }

    private int readBrightnessPercent() {
        try {
            int raw = Settings.System.getInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, 128);
            return Math.max(1, Math.min(100, Math.round(raw * 100f / 255f)));
        } catch (Throwable ignored) {
            return 50;
        }
    }

    private void toast(final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                LToast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static int statusBarHeight(Context c) {
        try {
            int id = c.getResources().getIdentifier(
                    "status_bar_height", "dimen", "android");
            if (id > 0) return c.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) {
        }
        return Ui.dp(c, 24);
    }

    /** Space the card occupies at the right edge, for overlays that dodge it. */
    int occupiedWidthPx() {
        return cardW + edge;
    }

    private void cancelControllerCallbacks() {
        main.removeCallbacks(navLongPress);
        main.removeCallbacks(stickNavRepeat);
        main.removeCallbacks(stickAdjustRepeat);
        stickNavDir = -1;
        stickAdjustSlider = null;
        navFocus = null;
    }

    void dismissAnimated() {
        if (closing) return;
        closing = true;
        cancelControllerCallbacks();
        if (card == null) {
            listener.onDismiss();
            return;
        }
        // Freeze the live-glass crop once for the exit slide as well; otherwise
        // every frame re-records the RenderNode and rebuilds its blur effect.
        if (glass != null) {
            if (!glass.isFrozenForScale()) glass.freezeForScale();
            glass.setLiquidPaused(true);
        }
        card.animate()
                .translationX(cardW + Ui.dp(context, 30))
                .alpha(0.4f)
                .setDuration(160)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(2f))
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (glass != null) {
                            glass.unfreezeFromScale();
                            glass.setLiquidPaused(false);
                        }
                        listener.onDismiss();
                    }
                })
                .start();
    }

    void closeNow() {
        closing = true;
        cancelControllerCallbacks();
        if (io != null) io.shutdownNow();
    }

}
