package com.ben.pavo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * Detailed, colour-coded performance monitor for the app the overlay is sampling.
 * The window is focusable so it can consume controller input while open, but it
 * stays a normal overlay above the game so the target app keeps drawing frames.
 */
final class PerfDetailView extends FrameLayout {
    private int accent = 0xFFA9BEFF;
    private static final int MUTED = 0x7AFFFFFF;
    private static final int TEXT = 0xF2FFFFFF;

    private final Runnable onClose;
    private final TextView appName;
    private final TextView packageName;
    private final TextView fpsBig;
    private final TextView fpsUnit;
    private final TextView avgFps;
    private final TextView minFps;
    private final TextView maxFps;
    private final TextView cpuTemp;
    private final TextView cpuLoad;
    private final TextView cpuClock;
    private final TextView gpuTemp;
    private final TextView gpuLoad;
    private final TextView gpuClock;
    private final TextView power;
    private final TextView peakPower;
    private final TextView throttle;
    private final TextView fan;
    private final TextView runtime;
    private final TextView batteryUsed;
    private final TextView batteryStartView;
    private final TextView appRam;
    private final TextView systemRam;
    private final FrameGraph graph;
    private final ScrollView scroll;
    private final TextView closeButton;
    private GlassPanel glass;
    private FrameLayout.LayoutParams cardLp;
    private long lastScrollAt;

    PerfDetailView(Context c, Runnable onClose) {
        super(c);
        ThemeColors.initialize(c);
        accent = ThemeColors.accent();
        this.onClose = onClose;
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);

        View scrim = new View(c);
        scrim.setBackgroundColor(0x66000000);
        scrim.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                close();
            }
        });
        addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int cardW = Math.max(dp(240), Math.min(dp(780), screenW - dp(28)));
        int cardH = Math.max(dp(240), screenH - dp(28));

        glass = new GlassPanel(c, null, accent, 0xE20B0E14, 26, true);
        glass.setClickable(true);
        cardLp = new FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER);
        addView(glass, cardLp);

        scroll = new ScrollView(c);
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(true);
        glass.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout content = new LinearLayout(c);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(18), dp(24), dp(22));
        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout header = new LinearLayout(c);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(Loc.s(c, "PERFORMANCE DETAILS"), 10f, accent, false);
        title.setLetterSpacing(0.14f);
        title.setTypeface(Fonts.uiMedium());
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        closeButton = text("\u00d7", 22f, 0xCCFFFFFF, false);
        closeButton.setGravity(Gravity.CENTER);
        closeButton.setIncludeFontPadding(false);
        closeButton.setMinWidth(dp(44));
        closeButton.setMinHeight(dp(44));
        closeButton.setPadding(dp(9), 0, dp(9), 0);
        closeButton.setContentDescription(Loc.s(c, "Close details"));
        closeButton.setFocusable(true);
        closeButton.setFocusableInTouchMode(true);
        closeButton.setDefaultFocusHighlightEnabled(false);
        closeButton.setOnFocusChangeListener(new OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus
                        ? Ui.focusRing(getContext(), dp(12)) : null);
                if (hasFocus) Haptics.tick(v);
            }
        });
        closeButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                close();
            }
        });
        header.addView(closeButton);
        content.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        appName = text("Waiting for an app", 24f, TEXT, false);
        appName.setTypeface(Fonts.display());
        appName.setPadding(0, dp(4), 0, 0);
        content.addView(appName);
        packageName = text("", 10f, MUTED, true);
        packageName.setPadding(0, dp(2), 0, dp(8));
        content.addView(packageName);

        LinearLayout fpsBlock = new LinearLayout(c);
        fpsBlock.setOrientation(LinearLayout.VERTICAL);
        LinearLayout fpsRow = new LinearLayout(c);
        fpsRow.setOrientation(LinearLayout.HORIZONTAL);
        fpsRow.setGravity(Gravity.BOTTOM);
        TextView fpsLabel = text("FPS", 9f, MUTED, false);
        fpsLabel.setLetterSpacing(0.12f);
        fpsLabel.setTypeface(Fonts.uiMedium());
        fpsLabel.setPadding(0, 0, 0, dp(5));
        fpsRow.addView(fpsLabel);
        fpsBig = text("\u2014", 46f, TEXT, true);
        fpsBig.setPadding(dp(10), 0, dp(4), 0);
        fpsRow.addView(fpsBig);
        fpsUnit = text(Loc.s(c, "fps"), 10f, MUTED, false);
        fpsUnit.setPadding(0, 0, 0, dp(7));
        fpsRow.addView(fpsUnit);
        fpsBlock.addView(fpsRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        WrapLayout chipWrap = new WrapLayout(c, dp(4), dp(4));
        chipWrap.setPadding(0, dp(4), 0, 0);
        avgFps = fpsChip(chipWrap, "AVG");
        minFps = fpsChip(chipWrap, "MIN");
        maxFps = fpsChip(chipWrap, "MAX");
        fpsBlock.addView(chipWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(fpsBlock, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        graph = new FrameGraph(c);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(128));
        glp.topMargin = dp(8);
        content.addView(graph, glp);

        addSection(content, "HARDWARE");
        LinearLayout hw = new LinearLayout(c);
        hw.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout cpuCard = metricCard(hw, "CPU");
        cpuTemp = metricValue(cpuCard);
        cpuLoad = metricValue(cpuCard);
        cpuClock = metricValue(cpuCard);
        hw.addView(new View(c), new LinearLayout.LayoutParams(dp(8), 1));
        LinearLayout gpuCard = metricCard(hw, "GPU");
        gpuTemp = metricValue(gpuCard);
        gpuLoad = metricValue(gpuCard);
        gpuClock = metricValue(gpuCard);
        content.addView(hw);

        addSection(content, "POWER & THERMAL");
        LinearLayout powerRow = row();
        power = statCell(powerRow, "Power draw");
        peakPower = statCell(powerRow, "Peak power");
        content.addView(powerRow);
        LinearLayout throttleRow = row();
        throttle = statCell(throttleRow, "Throttle");
        fan = statCell(throttleRow, "Fan");
        content.addView(throttleRow);

        addSection(content, "SESSION");
        LinearLayout session1 = row();
        runtime = statCell(session1, "Runtime");
        batteryUsed = statCell(session1, "Battery used");
        content.addView(session1);
        LinearLayout session2 = row();
        batteryStartView = statCell(session2, "Battery now");
        appRam = statCell(session2, "App RAM");
        content.addView(session2);
        LinearLayout session3 = row();
        systemRam = statCell(session3, "System RAM");
        content.addView(session3);

        setOnApplyWindowInsetsListener(new OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int l = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout()).left;
                int t = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout()).top;
                int r = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout()).right;
                int b = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout()).bottom;
                if (getPaddingLeft() != l || getPaddingTop() != t
                        || getPaddingRight() != r || getPaddingBottom() != b) {
                    setPadding(l, t, r, b);
                    updateCardSize();
                }
                return insets;
            }
        });
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateCardSize();
        closeButton.post(new Runnable() {
            @Override
            public void run() {
                if (isAttachedToWindow() && findFocus() == null) closeButton.requestFocus();
            }
        });
    }

    private void updateCardSize() {
        if (glass == null || cardLp == null) return;
        int sw = getResources().getDisplayMetrics().widthPixels;
        int sh = getResources().getDisplayMetrics().heightPixels;
        int availW = Math.max(dp(160), sw - getPaddingLeft() - getPaddingRight());
        int availH = Math.max(dp(160), sh - getPaddingTop() - getPaddingBottom());
        int cardW = Math.max(dp(220), Math.min(dp(780), availW - dp(28)));
        int cardH = Math.max(dp(200), availH - dp(28));
        if (cardLp.width != cardW || cardLp.height != cardH) {
            cardLp.width = cardW;
            cardLp.height = cardH;
            glass.setLayoutParams(cardLp);
        }
    }

    void close() {
        if (onClose != null) onClose.run();
    }

    void onConfigurationChangedGeometry() {
        updateCardSize();
        requestLayout();
    }

    void release() {
        animate().cancel();
        if (glass != null) glass.animate().cancel();
        if (scroll != null) scroll.animate().cancel();
    }

    /** Controller hook for hosts that route raw keys into the detail view. */
    boolean handleControllerKey(String key, boolean repeat) {
        if (key == null) return false;
        switch (key) {
            case "BTN_DPAD_UP":
            case "KEY_UP":
                if (!repeat) scrollBy(dp(60));
                return true;
            case "BTN_DPAD_DOWN":
            case "KEY_DOWN":
                if (!repeat) scrollBy(dp(90));
                return true;
            case "BTN_SOUTH":
            case "BTN_GAMEPAD":
            case "KEY_ENTER":
                if (!repeat) closeButton.performClick();
                return true;
            case "BTN_EAST":
            case "KEY_BACK":
                if (!repeat) close();
                return true;
            default:
                return false;
        }
    }

    private void scrollBy(int dy) {
        if (scroll == null) return;
        scroll.smoothScrollBy(0, dy);
        lastScrollAt = SystemClock.uptimeMillis();
        Haptics.tick(scroll);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
            if (down && event.getRepeatCount() == 0) close();
            return true;
        }
        if (code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (down && event.getRepeatCount() == 0) {
                if (closeButton.isFocused()) closeButton.performClick();
                else close();
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (event.getScanCode() == 0
                    && (event.getSource() & InputDevice.SOURCE_JOYSTICK) != 0) {
                return true;
            }
            if (down) {
                long now = SystemClock.uptimeMillis();
                if (event.getRepeatCount() == 0 || now - lastScrollAt >= 90L) {
                    scrollBy(code == KeyEvent.KEYCODE_DPAD_DOWN ? dp(72) : -dp(72));
                }
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        int source = event.getSource();
        boolean gamepad = (source & InputDevice.SOURCE_JOYSTICK) != 0
                || (source & InputDevice.SOURCE_GAMEPAD) != 0;
        if (!gamepad) return super.dispatchGenericMotionEvent(event);
        float y = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (Math.abs(y) < 0.45f) y = event.getAxisValue(MotionEvent.AXIS_Y);
        if (Math.abs(y) < 0.45f) y = StickScroll.rightY(event);
        long now = SystemClock.uptimeMillis();
        if (Math.abs(y) >= 0.42f && now - lastScrollAt >= 90L) {
            int dy = Math.round(y * dp(56));
            if (dy == 0) dy = y > 0 ? dp(24) : -dp(24);
            scrollBy(dy);
        }
        return true;
    }

    void update(PerfDetailData d) {
        if (d == null) return;
        Context c = getContext();
        appName.setText(d.appLabel == null || d.appLabel.isEmpty()
                ? Loc.s(c, "No foreground app") : d.appLabel);
        String pkgText = d.pkg == null ? "" : d.pkg;
        if (d.emulatorLabel != null && !d.emulatorLabel.isEmpty()) {
            pkgText = d.emulatorLabel + (pkgText.isEmpty() ? "" : " \u00b7 " + pkgText);
        }
        packageName.setText(pkgText);

        fpsBig.setText(d.fpsValid ? String.valueOf(d.fps) : "\u2014");
        fpsUnit.setText(Loc.s(c, "fps"));
        fpsBig.setTextColor(d.fpsValid ? PerfOverlayView.fpsColor(d.fps) : 0x55FFFFFF);
        if (d.maxFps <= 0) {
            avgFps.setText(Loc.s(c, "AVG \u2014"));
            minFps.setText(Loc.s(c, "MIN \u2014"));
            maxFps.setText(Loc.s(c, "MAX \u2014"));
            avgFps.setTextColor(MUTED);
            minFps.setTextColor(MUTED);
            maxFps.setTextColor(MUTED);
        } else {
            avgFps.setText(Loc.s(c, "AVG ").trim() + " " + d.avgFps);
            minFps.setText(Loc.s(c, "MIN ").trim() + " " + d.minFps);
            maxFps.setText(Loc.s(c, "MAX ").trim() + " " + d.maxFps);
            avgFps.setTextColor(PerfOverlayView.fpsColor(d.avgFps));
            minFps.setTextColor(PerfOverlayView.fpsColor(d.minFps));
            maxFps.setTextColor(PerfOverlayView.fpsColor(d.maxFps));
        }
        graph.setHistory(d.history);

        setMetric(cpuTemp, d.cpuTempC > 0f ? Math.round(d.cpuTempC) + "\u00b0" : "\u2014",
                d.cpuTempC > 0f ? PerfOverlayView.heat((d.cpuTempC - 32f) / 55f) : 0x55FFFFFF);
        setMetric(cpuLoad, d.cpuUsageKnown ? d.cpuUsage + "%" : "\u2014",
                d.cpuUsageKnown ? PerfOverlayView.heat(d.cpuUsage / 100f) : 0x55FFFFFF);
        setMetric(cpuClock, PerfOverlayView.fmtHz(d.cpuHz),
                d.cpuHz > 0 ? PerfOverlayView.heat(d.cpuMaxHz > 0
                        ? d.cpuHz / (float) d.cpuMaxHz : 0f) : 0x55FFFFFF);

        setMetric(gpuTemp, d.gpuTempC > 0f ? Math.round(d.gpuTempC) + "\u00b0" : "\u2014",
                d.gpuTempC > 0f ? PerfOverlayView.heat((d.gpuTempC - 32f) / 55f) : 0x55FFFFFF);
        setMetric(gpuLoad, d.gpuUsageKnown ? d.gpuUsage + "%" : "\u2014",
                d.gpuUsageKnown ? PerfOverlayView.heat(d.gpuUsage / 100f) : 0x55FFFFFF);
        setMetric(gpuClock, PerfOverlayView.fmtHz(d.gpuHz),
                d.gpuHz > 0 ? PerfOverlayView.heat(d.gpuMaxHz > 0
                        ? d.gpuHz / (float) d.gpuMaxHz : 0f) : 0x55FFFFFF);

        boolean powerKnown = d.powerW > 0f;
        power.setText(powerKnown ? String.format(Locale.US, "%.1f W", d.powerW) : "\u2014");
        power.setTextColor(powerKnown ? PerfOverlayView.powerHeat(d.powerW) : MUTED);
        boolean peakKnown = d.peakPowerW > 0f;
        peakPower.setText(peakKnown
                ? String.format(Locale.US, "%.1f W", d.peakPowerW) : "\u2014");
        peakPower.setTextColor(peakKnown
                ? PerfOverlayView.powerHeat(d.peakPowerW) : MUTED);

        throttle.setText(Loc.s(c, d.throttle == null ? "NONE" : d.throttle));
        if ("NONE".equals(d.throttle)) throttle.setTextColor(StatusColors.OK);
        else if ("THERMAL".equals(d.throttle)) throttle.setTextColor(0xFFFF5C6C);
        else throttle.setTextColor(StatusColors.WARN);
        if (d.fanPercent >= 0) {
            String mode = d.fanModeLabel == null ? "" : d.fanModeLabel;
            fan.setText(mode.isEmpty() ? d.fanPercent + "%"
                    : d.fanPercent + "%  " + mode);
            fan.setTextColor(PerfOverlayView.heat(d.fanPercent / 100f));
        } else {
            fan.setText("\u2014");
            fan.setTextColor(MUTED);
        }

        runtime.setText(formatDuration(d.runtimeMs));
        runtime.setTextColor(0xD9FFFFFF);

        boolean batteryKnown = d.battery >= 0 && d.batteryStart >= 0;
        if (batteryKnown) {
            String batteryText = String.format(Locale.US,
                    Loc.s(c, "Used %.1f%%"), d.batteryUsedPct);
            if (d.batteryUsedMah > 0) {
                batteryText += String.format(Locale.US,
                        Loc.s(c, " \u00b7 %.0f mAh"), d.batteryUsedMah);
            }
            batteryUsed.setText(batteryText);
            batteryUsed.setTextColor(PerfOverlayView.heat(
                    Math.min(1f, d.batteryUsedPct / 18f)));
        } else {
            batteryUsed.setText("\u2014");
            batteryUsed.setTextColor(MUTED);
        }
        batteryStartView.setText(d.battery >= 0 ? d.battery + "%" : "\u2014");
        batteryStartView.setTextColor(d.battery >= 0
                ? PerfOverlayView.batteryColor(d.battery) : 0x55FFFFFF);

        appRam.setText(fmtBytes(d.appRamKb * 1024L));
        appRam.setTextColor(d.appRamKb > 0 ? 0xE6FFFFFF : MUTED);
        if (d.memTotalKb > 0) {
            long usedKb = Math.max(0, d.memTotalKb - d.memAvailKb);
            systemRam.setText(d.memPercent + "%  " + fmtBytes(usedKb * 1024L)
                    + " / " + fmtBytes(d.memTotalKb * 1024L));
            systemRam.setTextColor(PerfOverlayView.heat(d.memPercent / 100f));
        } else {
            systemRam.setText("\u2014");
            systemRam.setTextColor(MUTED);
        }
    }

    private TextView fpsChip(ViewGroup parent, String name) {
        TextView t = text(Loc.s(getContext(), name + " \u2014"), 9.5f, MUTED, true);
        t.setPadding(dp(7), dp(3), dp(7), dp(3));
        t.setBackground(Ui.rounded(0x18FFFFFF, dp(8)));
        parent.addView(t);
        return t;
    }

    private LinearLayout metricCard(LinearLayout parent, String name) {
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(9), dp(12), dp(9));
        card.setBackground(Ui.rounded(0x14FFFFFF, dp(12), 0x1FFFFFFF, dp(1)));
        TextView title = text(Loc.s(getContext(), name), 9f, accent, false);
        title.setLetterSpacing(0.12f);
        title.setTypeface(Fonts.uiMedium());
        card.addView(title);
        parent.addView(card, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return card;
    }

    private TextView metricValue(LinearLayout card) {
        TextView v = text("\u2014", 15f, TEXT, true);
        v.setPadding(0, dp(3), 0, 0);
        card.addView(v);
        return v;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        return row;
    }

    private TextView statCell(LinearLayout row, String label) {
        LinearLayout cell = new LinearLayout(getContext());
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setPadding(0, dp(3), dp(16), dp(3));
        TextView name = text(Loc.s(getContext(), label), 10f, MUTED, false);
        cell.addView(name);
        TextView value = text("\u2014", 15f, TEXT, true);
        value.setPadding(0, dp(1), 0, 0);
        cell.addView(value);
        row.addView(cell, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return value;
    }

    private void addSection(LinearLayout parent, String title) {
        TextView t = text(Loc.s(getContext(), title), 9f, 0x66FFFFFF, false);
        t.setLetterSpacing(0.14f);
        t.setTypeface(Fonts.uiMedium());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        lp.bottomMargin = dp(4);
        parent.addView(t, lp);
    }

    private void setMetric(TextView v, String value, int color) {
        v.setText(value);
        v.setTextColor(color);
    }

    private static String fmtBytes(long bytes) {
        if (bytes <= 0) return "\u2014";
        if (bytes >= 1_000_000_000L) {
            return String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0);
        }
        return String.format(Locale.US, "%.0f MB", bytes / 1_000_000.0);
    }

    private static String formatDuration(long ms) {
        long total = Math.max(0, ms / 1000);
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.US, "%02d:%02d", m, s);
    }

    private TextView text(String value, float sp, int color, boolean mono) {
        TextView t = new LTextView(getContext());
        t.setText(value);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setTypeface(mono ? Typeface.MONOSPACE
                : Fonts.ui());
        return t;
    }

    private int dp(float v) {
        return Ui.dp(getContext(), v);
    }

    /** Frame-time line graph, colour-coded by the newest sample. */
    private static final class FrameGraph extends View {
        private static final int MAX_POINTS = 120;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Path fillPath = new Path();
        private final RectF box = new RectF();
        private final float density;
        private int[] values = new int[0];
        private LinearGradient fillGradient;
        private int fillGradientColor;
        private float fillGradientH;

        FrameGraph(Context c) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            setWillNotDraw(false);
            grid.setStrokeWidth(Math.max(1f, density));
            line.setStrokeWidth(Math.max(1.5f, density * 1.8f));
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeJoin(Paint.Join.ROUND);
            line.setStrokeCap(Paint.Cap.ROUND);
            fill.setStyle(Paint.Style.FILL);
        }

        void setHistory(int[] history) {
            values = history == null ? new int[0] : history;
            int count = Math.min(values.length, MAX_POINTS);
            if (count == 0) {
                setContentDescription(Loc.s(getContext(), "FPS GRAPH"));
            } else {
                long sum = 0;
                int min = Integer.MAX_VALUE;
                int max = 0;
                int from = values.length - count;
                for (int i = from; i < values.length; i++) {
                    int v = values[i];
                    sum += v;
                    min = Math.min(min, v);
                    max = Math.max(max, v);
                }
                setContentDescription(Loc.s(getContext(), "FPS GRAPH") + "  " + Loc.s(getContext(), "AVG ")
                        + " " + Math.round(sum / (float) count) + "  "
                        + Loc.s(getContext(), "MIN ").trim() + " " + min + "  "
                        + Loc.s(getContext(), "MAX ").trim() + " " + max);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 2 || h <= 2) return;
            float r = dp(12);
            box.set(0, 0, w, h);
            bg.setColor(0x33101820);
            canvas.drawRoundRect(box, r, r, bg);
            grid.setColor(0x22FFFFFF);
            for (int i = 1; i <= 4; i++) {
                float y = h * i / 5f;
                canvas.drawLine(dp(6), y, w - dp(6), y, grid);
            }
            int count = Math.min(values.length, MAX_POINTS);
            if (count < 2) return;
            int from = values.length - count;
            int max = 60;
            for (int i = from; i < values.length; i++) max = Math.max(max, values[i]);
            max = Math.max(30, Math.min(240, max));
            int last = values[values.length - 1];
            int color = PerfOverlayView.fpsColor(last);
            float step = w / (count - 1f);
            path.reset();
            fillPath.reset();
            for (int i = 0; i < count; i++) {
                float x = i * step;
                float y = h - Math.min(values[from + i], max) / (float) max
                        * (h - dp(8)) - dp(4);
                if (i == 0) {
                    path.moveTo(x, y);
                    fillPath.moveTo(x, h);
                    fillPath.lineTo(x, y);
                } else {
                    path.lineTo(x, y);
                    fillPath.lineTo(x, y);
                }
            }
            fillPath.lineTo(w, h);
            fillPath.close();
            if (fillGradient == null || fillGradientColor != color
                    || fillGradientH != h) {
                fillGradient = new LinearGradient(0, 0, 0, h,
                        (color & 0x00FFFFFF) | 0x55000000,
                        (color & 0x00FFFFFF) | 0x05000000,
                        Shader.TileMode.CLAMP);
                fillGradientColor = color;
                fillGradientH = h;
            }
            fill.setShader(fillGradient);
            canvas.drawPath(fillPath, fill);
            fill.setShader(null);
            line.setColor(color);
            canvas.drawPath(path, line);
            canvas.drawCircle(w, h - Math.min(last, max) / (float) max
                    * (h - dp(8)) - dp(4), Math.max(2f, density * 1.8f), line);
        }

        private float dp(float v) {
            return v * density;
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) Haptics.tick(this);
        return super.dispatchTouchEvent(event);
    }
}
