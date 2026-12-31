package com.ben.pavo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Unified canvas performance HUD renderer for both Square (Fusion Tiles) and
 * Horizontal Strip (Option A — Fusion Pill) modes.
 *
 * <p>Both modes share the same frosted liquid-glass surface, solid preset pill,
 * glowing colored metric dots, monospace bold values, inline frametime
 * sparkline, and bottom-right resize grip.
 */
final class FusionHudRenderer {

    private static final int COL_GPU = 0xFF5EE08A;
    private static final int COL_CPU = 0xFF58A6FF;
    private static final int COL_RAM = 0xFFFF7BC0;
    private static final int COL_BAT = 0xFFFFAB5E;
    private static final int COL_FPS = 0xFF5EE08A;
    private static final int COL_GRAPH = 0xFF5EE08A;
    private static final int COL_VALUE = 0xFFF2F5F9;
    private static final int COL_SUB = 0xFFB8C2D0;
    private static final int COL_DIM = 0xFF9AA4B2;
    private static final int COL_LOCK = 0xFFFFD27F;
    private static final int COL_FAN = 0xFF4DD0E1;
    private static final int COL_POWER = 0xFFFFD166;
    private static final int COL_DARK_TEXT = 0xFF061015;

    private static final int GRAPH_CAP = 60;
    private static final int HISTORY_CAP = 180;

    private static final class Span {
        final String text;
        final int color;
        final float size;

        Span(String text, int color, float size) {
            this.text = text;
            this.color = color;
            this.size = size;
        }
    }

    private static final class Glyph {
        final float x;
        final float baseline;
        final float size;
        final String text;
        final int color;

        Glyph(float x, float baseline, String text, int color, float size) {
            this.x = x;
            this.baseline = baseline;
            this.text = text;
            this.color = color;
            this.size = size;
        }
    }

    private static final class RoundBox {
        final RectF rect;
        final float radius;
        final int fill;
        final int stroke;
        final float strokeW;

        RoundBox(RectF rect, float radius, int fill, int stroke, float strokeW) {
            this.rect = rect;
            this.radius = radius;
            this.fill = fill;
            this.stroke = stroke;
            this.strokeW = strokeW;
        }
    }

    private static final class Dot {
        final float cx;
        final float cy;
        final float r;
        final int color;

        Dot(float cx, float cy, float r, int color) {
            this.cx = cx;
            this.cy = cy;
            this.r = r;
            this.color = color;
        }
    }

    private static final class TileModule {
        final String key;
        final int color;
        final List<Span> topRight;
        final List<Span> primary;
        final List<Span> secondary;
        final float level;

        TileModule(String key, int color, List<Span> topRight,
                   List<Span> primary, List<Span> secondary, float level) {
            this.key = key;
            this.color = color;
            this.topRight = topRight;
            this.primary = primary;
            this.secondary = secondary;
            this.level = level;
        }
    }

    private final Context ctx;
    private final float density;
    private final Paint measurePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint drawPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint graphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint graphFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gripPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path graphPath = new Path();
    private final Path graphFillPath = new Path();

    private final ArrayList<RoundBox> boxes = new ArrayList<>();
    private final ArrayList<Dot> dots = new ArrayList<>();
    private final ArrayList<Glyph> glyphs = new ArrayList<>();
    private final ArrayList<RectF> dividers = new ArrayList<>();
    private final ArrayList<RectF> barTracks = new ArrayList<>();
    private final ArrayList<RectF> barFills = new ArrayList<>();
    private final ArrayList<Integer> barColors = new ArrayList<>();
    private final ArrayDeque<Float> graphSamples = new ArrayDeque<>();
    private final ArrayDeque<Float> fpsHistory = new ArrayDeque<>();
    private RectF graphRect;
    private RectF presetPillRect;
    private final float[] hsvScratch = new float[3];
    private final float[] graphVals = new float[GRAPH_CAP];
    private LinearGradient bgGradient;
    private int bgGradientH = -1;
    private int bgGradientAlpha = -1;
    private LinearGradient graphFillGradient;
    private float graphGradTop = Float.NaN;
    private float graphGradBottom = Float.NaN;
    private float layoutFit = 1f;
    private float maxContentWidth = 0f;
    private int drawViewW;
    private int drawViewH;
    private int drawBottomInset;
    private String lastTargetKey;
    private boolean presetDirty;

    private Prefs prefs;
    private PerfStats stats;
    private boolean horizontal;
    private boolean locked;
    private float opacity = 0.88f;
    private float scale = 1f;
    private float colorIntensity = 1f;
    private boolean outline = true;
    private int accent = 0xFF58A6FF;
    private String engineLabel = "";
    private String presetLabel = "";
    private long presetReadAt;

    // Metric toggles, mapped from Prefs.
    private boolean showFps = true;
    private boolean showCpuTemp = true;
    private boolean showCpuClock = true;
    private boolean showCpuUsage = true;
    private boolean showGpuTemp = true;
    private boolean showGpuClock = true;
    private boolean showGpuUsage = true;
    private boolean showRam = true;
    private boolean showBattery = true;
    private boolean showFan = true;
    private boolean showGraph = true;
    private boolean showEngine = true;
    private boolean fpsDecimal = false;

    private float contentW;
    private float contentH;
    private boolean dirty = true;

    FusionHudRenderer(Context c) {
        ctx = c;
        density = c.getResources().getDisplayMetrics().density;
        ThemeColors.initialize(c);
        accent = ThemeColors.accent();
        measurePaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        drawPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        strokePaint.setStyle(Paint.Style.STROKE);
        graphPaint.setStyle(Paint.Style.STROKE);
        graphPaint.setStrokeCap(Paint.Cap.ROUND);
        graphPaint.setStrokeJoin(Paint.Join.ROUND);
        gripPaint.setStyle(Paint.Style.STROKE);
        gripPaint.setStrokeCap(Paint.Cap.ROUND);
        presetLabel = readPreset();
        engineLabel = presetLabel;
        presetReadAt = SystemClock.uptimeMillis();
    }

    void setHorizontal(boolean value) {
        if (horizontal != value) {
            horizontal = value;
            dirty = true;
            rebuild();
        }
    }

    /** Limit the horizontal strip to the available view width; it wraps/scale-fits. */
    void setMaxWidth(float maxWidth) {
        float next = Math.max(0f, maxWidth);
        if (Math.abs(next - maxContentWidth) < 0.5f) return;
        maxContentWidth = next;
        dirty = true;
        if (contentW > 0f || stats != null) rebuild();
    }

    boolean isHorizontal() {
        return horizontal;
    }

    void invalidatePreset() {
        presetLabel = null;
        presetReadAt = 0L;
        presetDirty = true;
        dirty = true;
        rebuild();
    }

    boolean hitPresetChip(float x, float y) {
        return hitPresetChip(x, y, drawViewW, drawViewH - drawBottomInset);
    }

    boolean hitPresetChip(float x, float y, float viewW, float viewH) {
        if (presetPillRect == null) return false;
        float offX = viewW > 0f ? Math.max(0f, (viewW - contentW) / 2f) : 0f;
        float offY = viewH > 0f ? Math.max(0f, (viewH - contentH) / 2f) : 0f;
        float px = x - offX;
        float py = y - offY;
        float slop = sp(6f);
        return px >= presetPillRect.left - slop && px <= presetPillRect.right + slop
                && py >= presetPillRect.top - slop && py <= presetPillRect.bottom + slop;
    }

    void applyPrefs(Prefs p) {
        prefs = p;
        opacity = Math.max(0f, Math.min(1f, p.perfOverlayAlpha() / 100f));
        showFps = p.perfFps();
        showCpuTemp = p.perfCpuTemp();
        showCpuClock = p.perfCpuClock();
        showCpuUsage = p.perfCpuUsage();
        showGpuTemp = p.perfGpuTemp();
        showGpuClock = p.perfGpuClock();
        showGpuUsage = p.perfGpuUsage();
        showRam = p.perfRam();
        showBattery = p.perfBattery();
        showFan = p.perfFan();
        showGraph = p.perfFpsGraph();
        presetLabel = readPreset(p);
        engineLabel = presetLabel;
        presetReadAt = SystemClock.uptimeMillis();
        presetDirty = false;
        accent = ThemeColors.accent();
        dirty = true;
        rebuild();
    }

    void update(PerfStats s) {
        stats = s;
        String key = (s.targetPkg == null ? "" : s.targetPkg) + "/"
                + (s.targetCls == null ? "" : s.targetCls) + "|"
                + (s.gameLabel == null ? "" : s.gameLabel);
        boolean hasTarget = s.targetPkg != null && !s.targetPkg.isEmpty();
        if (hasTarget) {
            if (lastTargetKey != null && !lastTargetKey.equals(key)) {
                graphSamples.clear();
                fpsHistory.clear();
            }
            lastTargetKey = key;
        }
        refreshPresetLabel();
        float fps = fpsNow();
        if (fps > 0f) {
            if (graphSamples.size() >= GRAPH_CAP) graphSamples.removeFirst();
            graphSamples.addLast(1000f / Math.max(1f, fps));
            if (fpsHistory.size() >= HISTORY_CAP) fpsHistory.removeFirst();
            fpsHistory.addLast(fps);
        }
        dirty = true;
        rebuild();
    }

    void setLocked(boolean v) {
        if (locked == v) return;
        locked = v;
        dirty = true;
        rebuild();
    }

    void setOpacity(int percent) {
        opacity = Math.max(0f, Math.min(1f, percent / 100f));
    }

    float width() {
        return contentW;
    }

    float height() {
        return contentH;
    }

    boolean graphShown() {
        return showGraph && showFps && stats != null && stats.fpsValid && hasGraphSamples();
    }

    private boolean hasGraphSamples() {
        int valid = 0;
        for (Float f : graphSamples) if (!Float.isNaN(f)) valid++;
        return valid >= 2;
    }

    private float graphMin() {
        float min = Float.MAX_VALUE;
        for (Float f : graphSamples) if (!Float.isNaN(f)) min = Math.min(min, f);
        return min == Float.MAX_VALUE ? 0f : min;
    }

    private float graphMax() {
        float max = 0f;
        for (Float f : graphSamples) if (!Float.isNaN(f)) max = Math.max(max, f);
        return max;
    }

    // ------------------------------------------------------------------
    // Measurement helpers
    // ------------------------------------------------------------------

    private float sp(float v) {
        return v * density * scale * layoutFit;
    }

    private float measure(String text, float sizePx) {
        measurePaint.setTextSize(sizePx);
        return measurePaint.measureText(text == null ? "" : text);
    }

    private float lineH(float sizePx) {
        measurePaint.setTextSize(sizePx);
        Paint.FontMetrics fm = measurePaint.getFontMetrics();
        return fm.descent - fm.ascent;
    }

    private float ascent(float sizePx) {
        measurePaint.setTextSize(sizePx);
        return measurePaint.getFontMetrics().ascent;
    }

    private float runWidth(List<Span> spans) {
        if (spans == null) return 0f;
        float w = 0f;
        for (Span s : spans) w += measure(s.text, s.size);
        return w;
    }

    private float placeRun(float startX, float baseline, List<Span> spans) {
        if (spans == null) return startX;
        float x = startX;
        for (Span s : spans) {
            glyphs.add(new Glyph(x, baseline, s.text, blend(s.color), s.size));
            x += measure(s.text, s.size);
        }
        return x;
    }

    private int blend(int color) {
        float i = Math.max(0f, Math.min(1f, colorIntensity));
        if (i >= 0.999f) return color;
        Color.colorToHSV(color, hsvScratch);
        hsvScratch[1] *= i;
        return Color.HSVToColor(Color.alpha(color), hsvScratch);
    }

    private static Span span(String text, int color, float size) {
        return new Span(text, color, size);
    }

    private List<Span> numUnit(String num, String unit, float numPx, float unitPx) {
        List<Span> out = new ArrayList<>();
        if (num == null) {
            out.add(span("\u2014", COL_DIM, numPx));
            out.add(span(unit, COL_DIM, unitPx));
        } else {
            out.add(span(num, COL_VALUE, numPx));
            out.add(span(unit, COL_DIM, unitPx));
        }
        return out;
    }

    private List<Span> tempSpans(float c, float numPx, float unitPx) {
        List<Span> out = new ArrayList<>();
        if (c <= 0f) return out;
        int col = PerfOverlayView.heat((c - 32f) / 55f);
        out.add(span(String.valueOf(Math.round(c)), col, numPx));
        out.add(span("\u00b0", COL_DIM, unitPx));
        return out;
    }

    private static List<Span> listOf(Span... spans) {
        List<Span> out = new ArrayList<>();
        for (Span s : spans) out.add(s);
        return out;
    }

    // ------------------------------------------------------------------
    // Data formatting
    // ------------------------------------------------------------------

    private float fpsNow() {
        return stats != null && stats.fpsValid ? stats.fps : 0f;
    }

    private String fpsText() {
        if (stats == null || !stats.fpsValid) return "--";
        return fpsDecimal ? String.format(Locale.US, "%.1f", fpsNow())
                : String.valueOf(Math.round(fpsNow()));
    }

    private String fmt1(float v) {
        return String.format(Locale.US, "%.1f", v);
    }

    private String lowText(int percentile) {
        int n = fpsHistory.size();
        if (n < 8) return null;
        float[] vals = new float[n];
        int i = 0;
        for (Float f : fpsHistory) vals[i++] = f;
        Arrays.sort(vals);
        int idx = Math.max(0, Math.min(n - 1, (int) (n * percentile / 100f)));
        return String.valueOf(Math.round(vals[idx]));
    }

    private String avgText() {
        int n = fpsHistory.size();
        if (n == 0) return null;
        float sum = 0f;
        for (Float f : fpsHistory) sum += f;
        return String.valueOf(Math.round(sum / n));
    }

    private String ramUsedText() {
        if (stats == null || stats.memTotalKb <= 0) return null;
        float usedGb = Math.max(0f, (stats.memTotalKb - stats.memAvailKb) / 1_000_000f);
        return fmt1(usedGb);
    }

    private String ramTotalText() {
        if (stats == null || stats.memTotalKb <= 0) return null;
        int totalGb = Math.max(1, Math.round(stats.memTotalKb / 1_000_000f));
        return totalGb + "G";
    }

    private int presetColor() {
        if (!showEngine || engineLabel == null || engineLabel.isEmpty()
                || "FPS".equals(engineLabel)) {
            return COL_FPS;
        }
        if ("AUTO".equals(engineLabel)) return 0xFF5FB8FF;
        return PerformanceTunerActivity.profileColor(engineLabel);
    }

    private String readPreset() {
        return readPreset(prefs != null ? prefs : new Prefs(ctx));
    }

    private String readPreset(Prefs p) {
        try {
            if (p != null && p.autoPerfEnabled()) return "AUTO";
            TuneConfig cfg = new TuneStore(ctx).global();
            String name = cfg == null || cfg.profile == null || cfg.profile.isEmpty()
                    ? "PAVO" : cfg.profile;
            return name.toUpperCase(Locale.US);
        } catch (Throwable t) {
            return "PAVO";
        }
    }

    private void refreshPresetLabel() {
        long now = SystemClock.uptimeMillis();
        Prefs p = prefs != null ? prefs : new Prefs(ctx);
        if (!presetDirty && stats != null && stats.presetLabel != null
                && !stats.presetLabel.isEmpty()) {
            presetReadAt = now;
            if (!stats.presetLabel.equals(engineLabel)) {
                engineLabel = stats.presetLabel;
                presetLabel = engineLabel;
            }
            return;
        }
        boolean auto = p.autoPerfEnabled();
        if (!presetDirty && !auto && !"AUTO".equals(engineLabel)
                && now - presetReadAt < 1000L) return;
        presetReadAt = now;
        presetDirty = false;
        String label = readPreset(p);
        if (!label.equals(engineLabel)) {
            engineLabel = label;
            presetLabel = label;
        }
    }

    private String fanModeLabel() {
        String mode = stats == null ? null : stats.fanModeLabel;
        if (mode == null || mode.trim().isEmpty()) return Loc.s(ctx, "STOCK");
        return mode;
    }

    private int fanDuty() {
        return stats == null ? -1 : stats.fanPercent;
    }

    private String fanRpmText() {
        if (stats == null) return null;
        int rpm = PerfSampler.fanRpm(stats);
        if (rpm < 0) return null;
        String value = String.format(Loc.displayLocale(ctx),
                Loc.s(ctx, "%,d RPM"), rpm);
        return PerfSampler.fanRpmEstimated(stats) ? "~" + value : value;
    }

    private void rebuild() {
        if (!dirty) return;
        dirty = false;
        resetGeometry();
        if (stats == null) {
            layoutFit = 1f;
            buildWaiting();
            return;
        }
        if (horizontal) {
            layoutFit = 1f;
            buildHorizontalPill();
            if (maxContentWidth > 0f && contentW > maxContentWidth + 0.5f) {
                float next = Math.max(0.55f,
                        layoutFit * Math.max(0.5f, maxContentWidth / Math.max(1f, contentW)));
                if (next < layoutFit - 0.005f) {
                    layoutFit = next;
                    resetGeometry();
                    buildHorizontalPill();
                }
            }
        } else {
            layoutFit = 1f;
            buildSquareTiles();
        }
    }

    private void resetGeometry() {
        boxes.clear();
        dots.clear();
        glyphs.clear();
        dividers.clear();
        barTracks.clear();
        barFills.clear();
        barColors.clear();
        graphRect = null;
        presetPillRect = null;
        contentW = 0f;
        contentH = 0f;
    }

    private void buildWaiting() {
        float padX = sp(12f);
        float padY = sp(8f);
        float txtPx = sp(9.5f);
        String msg = "PAVO  \u00b7  waiting...";
        contentW = measure(msg, txtPx) + padX * 2f;
        contentH = lineH(txtPx) + padY * 2f;
        placeRun(padX, padY - ascent(txtPx), listOf(span(msg, COL_DIM, txtPx)));
    }

    // ------------------------------------------------------------------
    // Option A — Fusion Pill (Horizontal Strip Mode)
    // ------------------------------------------------------------------

    private final class StripSection {
        List<Span> spans;
        float sectionW;
        boolean hasDot;
        int dotColor;
        boolean graph;
        float baselinePx;
        String pillText;
        float pillW;
        float pillH;
        int pillColor;
    }

    private StripSection metricSection(List<Span> spans, int dotColor, boolean graph,
                                       float baselinePx, float dotR, float graphW) {
        StripSection sec = new StripSection();
        sec.spans = spans;
        sec.hasDot = dotColor != 0;
        sec.dotColor = dotColor;
        sec.graph = graph;
        sec.baselinePx = baselinePx;
        float w = runWidth(spans);
        if (sec.hasDot) w += dotR * 2f + sp(5f);
        if (graph) w += graphW;
        sec.sectionW = w;
        return sec;
    }

    private static List<Span> tempSpansInPlace(List<Span> target, float c, float numPx,
                                               float unitPx) {
        if (c <= 0f) return target;
        int col = PerfOverlayView.heat((c - 32f) / 55f);
        target.add(span(String.valueOf(Math.round(c)), col, numPx));
        target.add(span("\u00b0", COL_DIM, unitPx));
        return target;
    }

    private void buildHorizontalPill() {
        final float padX = sp(12f);
        final float padY = sp(7f);
        final float pillPx = sp(8.5f);
        final float fpsPx = sp(16f);
        final float unitPx = sp(8f);
        final float keyPx = sp(8f);
        final float valPx = sp(10f);
        final float subPx = sp(8.5f);
        final float dotR = sp(2.6f);
        final float gap = sp(10f);
        final float sepH = sp(14f);
        final float graphW = sp(7f) + sp(38f);

        float rowH = Math.max(lineH(fpsPx), lineH(pillPx) + sp(8f)) + padY * 2f;
        float maxW = maxContentWidth > 0f ? Math.max(sp(80f), maxContentWidth) : Float.MAX_VALUE;
        List<StripSection> sections = new ArrayList<>();

        String engine = showEngine && engineLabel != null && !engineLabel.isEmpty()
                ? engineLabel : "PAVO";
        if (engine.length() > 14) engine = engine.substring(0, 13) + "\u2026";
        StripSection pill = new StripSection();
        pill.pillText = engine;
        pill.pillW = measure(engine, pillPx) + sp(7f) * 2f;
        pill.pillH = lineH(pillPx) + sp(6f);
        pill.pillColor = presetColor();
        pill.sectionW = pill.pillW;
        sections.add(pill);

        if (showFps) {
            int fpsCol = stats.fpsValid ? PerfOverlayView.fpsColor(stats.fps) : COL_DIM;
            List<Span> run = listOf(
                    span(fpsText(), fpsCol, fpsPx),
                    span(" FPS", COL_DIM, unitPx));
            boolean graph = showGraph && stats.fpsValid && hasGraphSamples();
            sections.add(metricSection(run, 0, graph, fpsPx, dotR, graphW));
        }
        if (showCpuTemp || showCpuClock || showCpuUsage) {
            List<Span> run = new ArrayList<>();
            run.add(span("CPU ", COL_DIM, keyPx));
            if (showCpuUsage) {
                run.add(span(stats.cpuUsageKnown ? stats.cpuUsage + "%" : "\u2014",
                        COL_VALUE, valPx));
            }
            if (showCpuTemp && stats.cpuTempC > 0f) {
                if (showCpuUsage) run.add(span(" ", COL_DIM, subPx));
                tempSpansInPlace(run, stats.cpuTempC, subPx, subPx * 0.85f);
            }
            if (showCpuClock && stats.cpuHz > 0) {
                if (showCpuUsage || (showCpuTemp && stats.cpuTempC > 0f)) {
                    run.add(span(" \u00b7 ", COL_DIM, subPx));
                }
                run.add(span(PerfOverlayView.fmtHz(stats.cpuHz), COL_SUB, subPx));
            }
            sections.add(metricSection(run, COL_CPU, false, valPx, dotR, graphW));
        }
        if (showGpuTemp || showGpuClock || showGpuUsage) {
            List<Span> run = new ArrayList<>();
            run.add(span("GPU ", COL_DIM, keyPx));
            if (showGpuUsage) {
                run.add(span(stats.gpuUsageKnown ? stats.gpuUsage + "%" : "\u2014",
                        COL_VALUE, valPx));
            }
            if (showGpuTemp && stats.gpuTempC > 0f) {
                if (showGpuUsage) run.add(span(" ", COL_DIM, subPx));
                tempSpansInPlace(run, stats.gpuTempC, subPx, subPx * 0.85f);
            }
            if (showGpuClock && stats.gpuHz > 0) {
                if (showGpuUsage || (showGpuTemp && stats.gpuTempC > 0f)) {
                    run.add(span(" \u00b7 ", COL_DIM, subPx));
                }
                run.add(span(PerfOverlayView.fmtHz(stats.gpuHz), COL_SUB, subPx));
            }
            sections.add(metricSection(run, COL_GPU, false, valPx, dotR, graphW));
        }
        if (showRam && stats.memTotalKb > 0) {
            List<Span> run = listOf(
                    span("RAM ", COL_DIM, keyPx),
                    span(ramUsedText() + "G", COL_VALUE, valPx));
            sections.add(metricSection(run, COL_RAM, false, valPx, dotR, graphW));
        }
        if (showBattery && stats.powerW > 0f) {
            List<Span> run = listOf(span(fmt1(stats.powerW) + "W", COL_VALUE, valPx));
            sections.add(metricSection(run, COL_POWER, false, valPx, dotR, graphW));
        }
        if (showBattery && stats.battery >= 0) {
            int batCol = stats.battery <= 20
                    ? PerfOverlayView.batteryColor(stats.battery) : COL_VALUE;
            List<Span> run = new ArrayList<>();
            run.add(span(stats.battery + "%", batCol, valPx));
            if (stats.batteryTempC > 0f) {
                run.add(span(" ", COL_DIM, subPx));
                tempSpansInPlace(run, stats.batteryTempC, subPx, subPx * 0.85f);
            }
            if (stats.charging) run.add(span(" \u26A1", COL_POWER, subPx));
            sections.add(metricSection(run, COL_BAT, false, valPx, dotR, graphW));
        }
        if (showFan) {
            int duty = stats.fanPercent;
            String mode = fanModeLabel();
            String rpm = fanRpmText();
            List<Span> run = new ArrayList<>();
            run.add(span(Loc.s(ctx, "FAN") + " ", COL_DIM, keyPx));
            if (mode != null && !mode.isEmpty()) {
                run.add(span(mode + " ", COL_SUB, subPx));
            }
            run.add(span(duty >= 0 ? duty + "%" : "\u2014", COL_VALUE, valPx));
            if (rpm != null) run.add(span(" \u00b7 " + rpm, COL_SUB, subPx));
            sections.add(metricSection(run, COL_FAN, false, valPx, dotR, graphW));
        }

        int row = 0;
        float cy = rowH / 2f;
        float x = padX;
        float maxRight = padX;
        boolean rowHas = false;
        boolean lastPill = false;
        for (StripSection sec : sections) {
            float sepW = rowHas
                    ? (lastPill ? gap : gap * 0.65f + sp(0.9f) + gap * 0.65f) : 0f;
            if (rowHas && maxW < Float.MAX_VALUE
                    && x + sepW + sec.sectionW + padX > maxW) {
                maxRight = Math.max(maxRight, x);
                row++;
                cy = row * rowH + rowH / 2f;
                x = padX;
                rowHas = false;
                lastPill = false;
                sepW = 0f;
            }
            if (rowHas) {
                if (lastPill) x += gap;
                else x = addVerticalSep(x, cy, sepH, gap);
            }
            if (sec.pillText != null) {
                RectF pillR = new RectF(x, cy - sec.pillH / 2f,
                        x + sec.pillW, cy + sec.pillH / 2f);
                presetPillRect = pillR;
                boxes.add(new RoundBox(pillR, sp(7f), sec.pillColor, 0, 0f));
                placeRun(x + sp(7f), cy - lineH(pillPx) / 2f - ascent(pillPx),
                        listOf(span(sec.pillText, COL_DARK_TEXT, pillPx)));
                x += sec.pillW;
            } else {
                if (sec.hasDot) x = addStripDot(x, cy, dotR, sec.dotColor);
                x = placeRun(x, cy - lineH(sec.baselinePx) / 2f - ascent(sec.baselinePx),
                        sec.spans);
                if (sec.graph) {
                    x += sp(7f);
                    float gw = sp(38f);
                    float gh = sp(14f);
                    graphRect = new RectF(x, cy - gh / 2f, x + gw, cy + gh / 2f);
                    x += gw;
                }
            }
            rowHas = true;
            lastPill = sec.pillText != null;
        }
        // Space for subtle corner resize grip (or lock icon)
        x += sp(locked ? 16f : 12f);
        maxRight = Math.max(maxRight, x);
        contentW = maxRight + padX;
        contentH = Math.max(rowH, (row + 1) * rowH);
    }

    private float addVerticalSep(float x, float cy, float h, float gap) {
        x += gap * 0.65f;
        dividers.add(new RectF(x, cy - h / 2f, x + sp(0.9f), cy + h / 2f));
        return x + sp(0.9f) + gap * 0.65f;
    }

    private float addStripDot(float x, float cy, float r, int color) {
        dots.add(new Dot(x + r, cy, r, color));
        return x + r * 2f + sp(5f);
    }

    // ------------------------------------------------------------------
    // Square 1 — Fusion Tiles (Vertical / Square Panel Mode)
    // ------------------------------------------------------------------

    private void buildSquareTiles() {
        final float pad = sp(12f);
        final float headerPx = sp(8.5f);
        final float pillPx = sp(8f);
        final float heroPx = sp(26f);
        final float heroUnitPx = sp(9f);
        final float statPx = sp(8.5f);
        final float tileKeyPx = sp(8f);
        final float tileValPx = sp(13f);
        final float tileSubPx = sp(8.5f);
        final float dotR = sp(2.5f);
        final float tileGap = sp(6f);
        final float barH = sp(3f);

        // Collect tile modules in clean order
        List<TileModule> tiles = new ArrayList<>();
        addCpuTile(tiles, tileValPx, tileSubPx);
        addGpuTile(tiles, tileValPx, tileSubPx);
        if (showRam && stats.memTotalKb > 0) {
            tiles.add(new TileModule("RAM", COL_RAM,
                    listOf(span(Math.round(stats.memPercent) + "%", COL_DIM, tileSubPx)),
                    listOf(span(ramUsedText() + "G", COL_VALUE, tileValPx)),
                    listOf(span("/" + ramTotalText(), COL_SUB, tileSubPx)),
                    Math.max(0f, Math.min(1f, stats.memPercent / 100f))));
        }
        if (showBattery && stats.battery >= 0) {
            int batCol = stats.battery <= 20 ? PerfOverlayView.batteryColor(stats.battery) : COL_VALUE;
            List<Span> tr = stats.batteryTempC > 0f
                    ? tempSpans(stats.batteryTempC, tileSubPx, tileSubPx * 0.85f) : null;
            List<Span> sec = new ArrayList<>();
            if (stats.powerW > 0f) sec.add(span(fmt1(stats.powerW) + "W", COL_SUB, tileSubPx));
            if (stats.charging) sec.add(span(sec.isEmpty() ? "\u26A1" : " \u26A1", COL_POWER, tileSubPx));
            tiles.add(new TileModule("BAT", COL_BAT, tr,
                    listOf(span(stats.battery + "%", batCol, tileValPx)),
                    sec.isEmpty() ? null : sec,
                    Math.max(0f, Math.min(1f, stats.battery / 100f))));
        }
        if (showFan) {
            int duty = fanDuty();
            String mode = fanModeLabel();
            String rpm = fanRpmText();
            List<Span> primary = new ArrayList<>();
            primary.add(span(duty >= 0 ? duty + "%" : "\u2014", COL_VALUE, tileValPx));
            if (rpm != null) primary.add(span(" " + rpm, COL_SUB, tileSubPx));
            tiles.add(new TileModule(Loc.s(ctx, "FAN"), COL_FAN,
                    listOf(span(mode, COL_DIM, tileSubPx)),
                    primary,
                    null,
                    duty >= 0 ? Math.max(0f, Math.min(1f, duty / 100f)) : -1f));
        }

        // Square card width
        float innerW = sp(224f);
        contentW = innerW + pad * 2f;

        float y = pad;

        // 1) Header: dot + PAVO on left, solid preset pill on right
        String engine = showEngine && engineLabel != null && !engineLabel.isEmpty()
                ? engineLabel : "PAVO";
        float pillPadX = sp(7f);
        float pillH = lineH(pillPx) + sp(5f);
        float pillW = measure(engine, pillPx) + pillPadX * 2f;
        float headH = Math.max(lineH(headerPx), pillH);
        float headCy = y + headH / 2f;

        dots.add(new Dot(pad + dotR, headCy, dotR, accent));
        placeRun(pad + dotR * 2f + sp(6f), headCy - lineH(headerPx) / 2f - ascent(headerPx),
                listOf(span("PAVO", COL_DIM, headerPx)));

        float pillRight = pad + innerW - (locked ? sp(16f) : 0f);
        RectF pillR = new RectF(pillRight - pillW, headCy - pillH / 2f, pillRight, headCy + pillH / 2f);
        presetPillRect = pillR;
        boxes.add(new RoundBox(pillR, sp(7f), presetColor(), 0, 0f));
        placeRun(pillR.left + pillPadX, headCy - lineH(pillPx) / 2f - ascent(pillPx),
                listOf(span(engine, COL_DARK_TEXT, pillPx)));

        y += headH + sp(9f);

        // 2) Tinted FPS Hero box
        if (showFps) {
            int fpsCol = stats.fpsValid ? PerfOverlayView.fpsColor(stats.fps) : COL_DIM;
            String avg = stats.fpsValid ? avgText() : null;
            String low = stats.fpsValid ? lowText(1) : null;
            String ms = fpsNow() > 0f ? fmt1(1000f / fpsNow()) : "\u2014";
            String[] sKeys = {"AVG", "1%", "MS"};
            String[] sVals = {avg == null ? "\u2014" : avg, low == null ? "\u2014" : low, ms};

            float statRowH = lineH(statPx) + sp(1.5f);
            float heroInnerH = Math.max(lineH(heroPx), statRowH * 3f);
            float heroPadX = sp(10f);
            float heroPadY = sp(8f);
            float heroBoxH = heroInnerH + heroPadY * 2f;
            RectF heroRect = new RectF(pad, y, pad + innerW, y + heroBoxH);
            boxes.add(new RoundBox(heroRect, sp(11f), 0x165EE08A, 0x385EE08A, sp(1f)));

            float heroCy = y + heroBoxH / 2f;
            placeRun(pad + heroPadX, heroCy - lineH(heroPx) / 2f - ascent(heroPx),
                    listOf(span(fpsText(), fpsCol, heroPx), span(" FPS", COL_DIM, heroUnitPx)));

            float statColW = sp(56f);
            float sx = pad + innerW - heroPadX - statColW;
            float sy = y + (heroBoxH - statRowH * 3f) / 2f;
            for (int i = 0; i < 3; i++) {
                float base = sy - ascent(statPx);
                placeRun(sx, base, listOf(span(sKeys[i], COL_DIM, statPx)));
                float vw = measure(sVals[i], statPx);
                placeRun(pad + innerW - heroPadX - vw, base,
                        listOf(span(sVals[i], COL_VALUE, statPx)));
                sy += statRowH;
            }
            y += heroBoxH + sp(7f);

            // 3) Frametime Sparkline Box
            if (showGraph && stats.fpsValid && hasGraphSamples()) {
                float capPx = sp(7.5f);
                float gPadX = sp(8f);
                float gPadY = sp(5f);
                float sparkH = sp(22f);
                float gBoxH = gPadY + lineH(capPx) + sp(3f) + sparkH + gPadY;
                boxes.add(new RoundBox(new RectF(pad, y, pad + innerW, y + gBoxH),
                        sp(9f), 0x0DFFFFFF, 0x16FFFFFF, sp(0.8f)));

                float capBase = y + gPadY - ascent(capPx);
                placeRun(pad + gPadX, capBase, listOf(span("FRAMETIME", COL_DIM, capPx)));
                float gmin = graphMin();
                float gmax = graphMax();
                String gStat = gmax - gmin < 0.15f
                        ? fmt1(gmax) + " ms"
                        : "min " + fmt1(gmin) + " \u00b7 max " + fmt1(gmax) + " ms";
                placeRun(pad + innerW - gPadX - measure(gStat, capPx), capBase,
                        listOf(span(gStat, COL_SUB, capPx)));

                float gt = y + gPadY + lineH(capPx) + sp(3f);
                graphRect = new RectF(pad + gPadX, gt, pad + innerW - gPadX, gt + sparkH);
                y += gBoxH + sp(8f);
            }
        }

        // 4) 2-column Metric Tiles Grid (last odd tile spans full width)
        float tileW = (innerW - tileGap) / 2f;
        float tPadX = sp(9f);
        float tPadY = sp(7f);
        float tileH = tPadY + lineH(tileKeyPx) + sp(4f) + lineH(tileValPx) + sp(5f) + barH + tPadY;

        int i = 0;
        while (i < tiles.size()) {
            boolean fullWidth = (i == tiles.size() - 1);
            if (fullWidth) {
                TileModule m = tiles.get(i);
                float rowH = lineH(tileValPx) + sp(12f);
                RectF tr = new RectF(pad, y, pad + innerW, y + rowH);
                boxes.add(new RoundBox(tr, sp(10f), 0x0EFFFFFF, 0x18FFFFFF, sp(0.8f)));
                float rcy = y + rowH / 2f;
                dots.add(new Dot(pad + tPadX + dotR, rcy, dotR, m.color));
                float lx = pad + tPadX + dotR * 2f + sp(5f);
                String lbl = m.key;
                if (m.topRight != null && !m.topRight.isEmpty()) {
                    lbl = m.key + " \u00b7 " + m.topRight.get(0).text;
                }
                lx = placeRun(lx, rcy - lineH(tileKeyPx) / 2f - ascent(tileKeyPx),
                        listOf(span(lbl, COL_DIM, tileKeyPx)));

                float valW = runWidth(m.primary);
                float vx = pad + innerW - tPadX - valW;
                placeRun(vx, rcy - lineH(tileValPx) / 2f - ascent(tileValPx), m.primary);

                if (m.level >= 0f) {
                    float bx1 = Math.max(lx + sp(10f), pad + innerW * 0.44f);
                    float bx2 = vx - sp(8f);
                    if (bx2 > bx1 + sp(12f)) {
                        barTracks.add(new RectF(bx1, rcy - barH / 2f, bx2, rcy + barH / 2f));
                        float fw = (bx2 - bx1) * Math.max(0f, Math.min(1f, m.level));
                        if (fw > sp(1f)) {
                            barFills.add(new RectF(bx1, rcy - barH / 2f, bx1 + fw, rcy + barH / 2f));
                            barColors.add(m.color);
                        }
                    }
                }
                y += rowH + tileGap;
                i++;
            } else {
                for (int col = 0; col < 2 && i < tiles.size(); col++, i++) {
                    TileModule m = tiles.get(i);
                    float tx = pad + col * (tileW + tileGap);
                    RectF tr = new RectF(tx, y, tx + tileW, y + tileH);
                    boxes.add(new RoundBox(tr, sp(10f), 0x0EFFFFFF, 0x18FFFFFF, sp(0.8f)));

                    // Top row: dot + key on left, topRight on right
                    float topY = y + tPadY;
                    float topCy = topY + lineH(tileKeyPx) / 2f;
                    dots.add(new Dot(tx + tPadX + dotR, topCy, dotR, m.color));
                    placeRun(tx + tPadX + dotR * 2f + sp(5f), topY - ascent(tileKeyPx),
                            listOf(span(m.key, COL_DIM, tileKeyPx)));
                    if (m.topRight != null) {
                        float rw = runWidth(m.topRight);
                        placeRun(tx + tileW - tPadX - rw, topY - ascent(tileSubPx), m.topRight);
                    }

                    // Middle row: primary value on left, secondary on right
                    float midY = topY + lineH(tileKeyPx) + sp(4f);
                    float midBase = midY - ascent(tileValPx);
                    placeRun(tx + tPadX, midBase, m.primary);
                    if (m.secondary != null) {
                        float sw = runWidth(m.secondary);
                        placeRun(tx + tileW - tPadX - sw, midBase, m.secondary);
                    }

                    // Bottom micro load bar
                    if (m.level >= 0f) {
                        float by = y + tileH - tPadY - barH;
                        float bx1 = tx + tPadX;
                        float bx2 = tx + tileW - tPadX;
                        barTracks.add(new RectF(bx1, by, bx2, by + barH));
                        float fw = (bx2 - bx1) * Math.max(0f, Math.min(1f, m.level));
                        if (fw > sp(1f)) {
                            barFills.add(new RectF(bx1, by, bx1 + fw, by + barH));
                            barColors.add(m.color);
                        }
                    }
                }
                y += tileH + tileGap;
            }
        }

        contentH = y - (tiles.isEmpty() ? 0f : tileGap) + pad + (locked ? 0f : sp(4f));
    }

    private void addCpuTile(List<TileModule> out, float valPx, float subPx) {
        if (!showCpuTemp && !showCpuClock && !showCpuUsage) return;
        List<Span> topRight = showCpuTemp && stats.cpuTempC > 0f
                ? tempSpans(stats.cpuTempC, subPx, subPx * 0.85f) : null;
        List<Span> primary;
        List<Span> secondary = null;
        if (showCpuUsage) {
            primary = listOf(span(stats.cpuUsageKnown ? stats.cpuUsage + "%" : "\u2014", COL_VALUE, valPx));
            if (showCpuClock && stats.cpuHz > 0) {
                secondary = listOf(span(PerfOverlayView.fmtHz(stats.cpuHz), COL_SUB, subPx));
            }
        } else if (showCpuClock) {
            primary = listOf(span(stats.cpuHz > 0 ? PerfOverlayView.fmtHz(stats.cpuHz) : "\u2014", COL_VALUE, valPx));
        } else {
            primary = topRight != null ? tempSpans(stats.cpuTempC, valPx, valPx * 0.8f)
                    : listOf(span("\u2014", COL_DIM, valPx));
            topRight = null;
        }
        float level = showCpuUsage && stats.cpuUsageKnown
                ? Math.max(0f, Math.min(1f, stats.cpuUsage / 100f)) : -1f;
        out.add(new TileModule("CPU", COL_CPU, topRight, primary, secondary, level));
    }

    private void addGpuTile(List<TileModule> out, float valPx, float subPx) {
        if (!showGpuTemp && !showGpuClock && !showGpuUsage) return;
        List<Span> topRight = showGpuTemp && stats.gpuTempC > 0f
                ? tempSpans(stats.gpuTempC, subPx, subPx * 0.85f) : null;
        List<Span> primary;
        List<Span> secondary = null;
        if (showGpuUsage) {
            primary = listOf(span(stats.gpuUsageKnown ? stats.gpuUsage + "%" : "\u2014", COL_VALUE, valPx));
            if (showGpuClock && stats.gpuHz > 0) {
                secondary = listOf(span(PerfOverlayView.fmtHz(stats.gpuHz), COL_SUB, subPx));
            }
        } else if (showGpuClock) {
            primary = listOf(span(stats.gpuHz > 0 ? PerfOverlayView.fmtHz(stats.gpuHz) : "\u2014", COL_VALUE, valPx));
        } else {
            primary = topRight != null ? tempSpans(stats.gpuTempC, valPx, valPx * 0.8f)
                    : listOf(span("\u2014", COL_DIM, valPx));
            topRight = null;
        }
        float level = showGpuUsage && stats.gpuUsageKnown
                ? Math.max(0f, Math.min(1f, stats.gpuUsage / 100f)) : -1f;
        out.add(new TileModule("GPU", COL_GPU, topRight, primary, secondary, level));
    }

    // ------------------------------------------------------------------
    // Draw
    // ------------------------------------------------------------------

    void draw(Canvas canvas, int viewW, int viewH) {
        draw(canvas, viewW, viewH, 0);
    }

    void draw(Canvas canvas, int viewW, int viewH, int contentBottomInset) {
        if (contentW <= 0f || contentH <= 0f) return;
        drawViewW = viewW;
        drawViewH = viewH;
        drawBottomInset = Math.max(0, contentBottomInset);

        float radius = sp(horizontal ? 14f : 18f);
        int alpha = Math.round(Math.max(0f, Math.min(1f, opacity)) * 238f);
        int topAlpha = Math.round(alpha * 0.90f);
        if (bgGradient == null || bgGradientH != viewH || bgGradientAlpha != alpha) {
            bgGradient = new LinearGradient(0f, 0f, 0f, viewH,
                    Color.argb(topAlpha, 16, 22, 34),
                    Color.argb(alpha, 10, 14, 22),
                    Shader.TileMode.CLAMP);
            bgGradientH = viewH;
            bgGradientAlpha = alpha;
        }
        bgPaint.setAlpha(255);
        bgPaint.setShader(bgGradient);
        canvas.drawRoundRect(0f, 0f, viewW, viewH, radius, radius, bgPaint);
        bgPaint.setShader(null);

        if (outline) {
            strokePaint.setStrokeWidth(sp(1.1f));
            strokePaint.setColor(Color.argb(Math.max(24, Math.round(48 * opacity)),
                    255, 255, 255));
            float h = sp(0.6f);
            canvas.drawRoundRect(h, h, viewW - h, viewH - h, radius, radius, strokePaint);
        }

        int activeH = Math.max(0, viewH - drawBottomInset);
        float offX = Math.max(0f, (viewW - contentW) / 2f);
        float offY = Math.max(0f, (activeH - contentH) / 2f);
        int save = canvas.save();
        canvas.translate(offX, offY);

        // Sub-cards, hero box, and preset pill
        for (RoundBox box : boxes) {
            if ((box.fill >>> 24) != 0) {
                bgPaint.setColor(box.fill);
                canvas.drawRoundRect(box.rect, box.radius, box.radius, bgPaint);
            }
            if ((box.stroke >>> 24) != 0 && box.strokeW > 0f) {
                strokePaint.setStrokeWidth(box.strokeW);
                strokePaint.setColor(box.stroke);
                canvas.drawRoundRect(box.rect, box.radius, box.radius, strokePaint);
            }
        }

        // Vertical / horizontal hairlines
        dividerPaint.setColor(Color.argb(Math.max(18, Math.min(56,
                Math.round(34 * opacity))), 255, 255, 255));
        for (RectF rect : dividers) {
            canvas.drawRect(rect, dividerPaint);
        }

        // Micro load bars
        barPaint.setColor(Color.argb(Math.max(18, Math.min(56,
                Math.round(32 * opacity))), 255, 255, 255));
        for (RectF rect : barTracks) {
            canvas.drawRoundRect(rect, sp(2f), sp(2f), barPaint);
        }
        for (int i = 0; i < barFills.size(); i++) {
            barPaint.setColor(barColors.get(i));
            canvas.drawRoundRect(barFills.get(i), sp(2f), sp(2f), barPaint);
        }

        // Glowing colored dots
        for (Dot d : dots) {
            int dotColor = blend(d.color);
            int glowCol = (dotColor & 0x00FFFFFF) | 0x44000000;
            barPaint.setColor(glowCol);
            canvas.drawCircle(d.cx, d.cy, d.r * 1.9f, barPaint);
            barPaint.setColor(dotColor);
            canvas.drawCircle(d.cx, d.cy, d.r, barPaint);
        }

        // Text glyphs
        for (Glyph g : glyphs) {
            drawPaint.setTextSize(g.size);
            drawPaint.setColor(g.color);
            canvas.drawText(g.text, g.x, g.baseline, drawPaint);
        }

        if (graphRect != null) drawGraph(canvas, graphRect);

        canvas.restoreToCount(save);

        // Lock icon or bottom-right diagonal resize grip
        if (locked) {
            float px = sp(11f);
            drawPaint.setTextSize(px);
            drawPaint.setColor(COL_LOCK);
            canvas.drawText("\uD83D\uDD12", Math.max(sp(4f), viewW - sp(18f)),
                    horizontal ? activeH / 2f + px * 0.35f : sp(17f), drawPaint);
        } else {
            drawResizeGrip(canvas, viewW, activeH);
        }
    }

    private void drawResizeGrip(Canvas canvas, int viewW, int viewH) {
        gripPaint.setStrokeWidth(sp(1.3f));
        gripPaint.setColor(0x66FFFFFF);
        float m = sp(5.5f);
        float s1 = sp(6.5f);
        float s2 = sp(3.2f);
        canvas.drawLine(viewW - m - s1, viewH - m, viewW - m, viewH - m - s1, gripPaint);
        canvas.drawLine(viewW - m - s2, viewH - m, viewW - m, viewH - m - s2, gripPaint);
    }

    private void drawGraph(Canvas canvas, RectF rect) {
        int count = graphSamples.size();
        if (count < 2 || count > graphVals.length) return;
        int i = 0;
        int valid = 0;
        float peak = 1f;
        float min = Float.MAX_VALUE;
        for (Float f : graphSamples) {
            float v = f == null || Float.isNaN(f) ? Float.NaN : f;
            graphVals[i++] = v;
            if (!Float.isNaN(v)) {
                peak = Math.max(peak, v);
                min = Math.min(min, v);
                valid++;
            }
        }
        if (valid < 2 || min == Float.MAX_VALUE) return;
        float span = peak - min;
        graphPaint.setStrokeWidth(sp(1.4f));
        graphPaint.setColor(blend(COL_GRAPH));
        float step = count > 1 ? rect.width() / (count - 1f) : rect.width();
        graphPath.reset();
        graphFillPath.reset();
        int first = -1, last = -1;
        for (int j = 0; j < count; j++) {
            if (!Float.isNaN(graphVals[j])) {
                if (first < 0) first = j;
                last = j;
            }
        }
        if (first < 0) return;
        float firstX = rect.left + first * step;
        graphFillPath.moveTo(firstX, rect.bottom);
        for (int j = first; j <= last; j++) {
            if (Float.isNaN(graphVals[j])) continue;
            float x = rect.left + j * step;
            float t = span < 0.35f ? 0.5f : (graphVals[j] - min) / span;
            float y = rect.bottom - Math.max(0f, Math.min(1f, t)) * rect.height();
            if (j == first) graphPath.moveTo(x, y);
            else graphPath.lineTo(x, y);
            graphFillPath.lineTo(x, y);
        }
        graphFillPath.lineTo(rect.left + last * step, rect.bottom);
        graphFillPath.close();
        graphFillPaint.setStyle(Paint.Style.FILL);
        if (graphFillGradient == null || graphGradTop != rect.top
                || graphGradBottom != rect.bottom) {
            graphFillGradient = new LinearGradient(0f, rect.top, 0f, rect.bottom,
                    0x2A5EE08A, 0x005EE08A, Shader.TileMode.CLAMP);
            graphGradTop = rect.top;
            graphGradBottom = rect.bottom;
        }
        graphFillPaint.setShader(graphFillGradient);
        canvas.drawPath(graphFillPath, graphFillPaint);
        graphFillPaint.setShader(null);
        canvas.drawPath(graphPath, graphPaint);
    }
}
