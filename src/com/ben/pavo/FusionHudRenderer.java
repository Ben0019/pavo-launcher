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

    boolean isHorizontal() {
        return horizontal;
    }

    void invalidatePreset() {
        presetLabel = null;
        presetReadAt = 0L;
        dirty = true;
    }

    boolean hitPresetChip(float x, float y) {
        if (presetPillRect == null) return false;
        float slop = sp(6f);
        return x >= presetPillRect.left - slop && x <= presetPillRect.right + slop
                && y >= presetPillRect.top - slop && y <= presetPillRect.bottom + slop;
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
        accent = ThemeColors.accent();
        dirty = true;
        rebuild();
    }

    void update(PerfStats s) {
        stats = s;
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
        locked = v;
    }

    void setOpacity(int percent) {
        opacity = Math.max(0f, Math.min(1f, percent / 100f));
    }

    float width() {
        if (dirty) rebuild();
        return contentW;
    }

    float height() {
        if (dirty) rebuild();
        return contentH;
    }

    boolean graphShown() {
        return showGraph && showFps && stats != null && stats.fpsValid;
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
        return v * density * scale;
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
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[1] *= i;
        return Color.HSVToColor(Color.alpha(color), hsv);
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
        boolean auto = p.autoPerfEnabled();
        if (!auto && !"AUTO".equals(engineLabel) && now - presetReadAt < 1000L) return;
        presetReadAt = now;
        String label = readPreset(p);
        if (!label.equals(engineLabel)) {
            engineLabel = label;
            presetLabel = label;
        }
    }

    private String fanModeLabel() {
        Prefs p = prefs != null ? prefs : new Prefs(ctx);
        if (p.autoPerfEnabled()) {
            return AutoPerfMode.fanBiasLabel(ctx, p.autoPerfFanBias());
        }
        return FanProfile.activeLabel(ctx);
    }

    private void rebuild() {
        if (!dirty) return;
        dirty = false;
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
        if (stats == null) {
            buildWaiting();
            return;
        }
        if (horizontal) {
            buildHorizontalPill();
        } else {
            buildSquareTiles();
        }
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

        float stripH = Math.max(lineH(fpsPx), lineH(pillPx) + sp(8f)) + padY * 2f;
        float cy = stripH / 2f;
        float x = padX;

        // 1) Solid preset pill badge on left
        String engine = showEngine && engineLabel != null && !engineLabel.isEmpty()
                ? engineLabel : "PAVO";
        float pillPadX = sp(7f);
        float pillH = lineH(pillPx) + sp(6f);
        float pillW = measure(engine, pillPx) + pillPadX * 2f;
        RectF pillR = new RectF(x, cy - pillH / 2f, x + pillW, cy + pillH / 2f);
        presetPillRect = pillR;
        boxes.add(new RoundBox(pillR, sp(7f), presetColor(), 0, 0f));
        placeRun(x + pillPadX, cy - lineH(pillPx) / 2f - ascent(pillPx),
                listOf(span(engine, COL_DARK_TEXT, pillPx)));
        x += pillW + gap;

        boolean hasPrev = false;

        // 2) Hero FPS + inline frametime sparkline
        if (showFps) {
            int fpsCol = stats.fpsValid ? PerfOverlayView.fpsColor(stats.fps) : COL_DIM;
            List<Span> fpsRun = listOf(
                    span(fpsText(), fpsCol, fpsPx),
                    span(" FPS", COL_DIM, unitPx));
            x = placeRun(x, cy - lineH(fpsPx) / 2f - ascent(fpsPx), fpsRun);
            if (showGraph && stats.fpsValid && hasGraphSamples()) {
                x += sp(7f);
                float gw = sp(38f);
                float gh = sp(14f);
                graphRect = new RectF(x, cy - gh / 2f, x + gw, cy + gh / 2f);
                x += gw;
            }
            hasPrev = true;
        }

        // 3) CPU
        if (showCpuTemp || showCpuClock || showCpuUsage) {
            if (hasPrev) x = addVerticalSep(x, cy, sepH, gap);
            x = addStripDot(x, cy, dotR, COL_CPU);
            List<Span> run = new ArrayList<>();
            run.add(span("CPU ", COL_DIM, keyPx));
            if (showCpuUsage) {
                run.add(span(stats.cpuUsageKnown ? stats.cpuUsage + "%" : "\u2014", COL_VALUE, valPx));
            }
            if (showCpuTemp && stats.cpuTempC > 0f) {
                if (showCpuUsage) run.add(span(" ", COL_DIM, subPx));
                run.addAll(tempSpans(stats.cpuTempC, subPx, subPx * 0.85f));
            }
            if (showCpuClock && stats.cpuHz > 0) {
                if (showCpuUsage || (showCpuTemp && stats.cpuTempC > 0f)) {
                    run.add(span(" \u00b7 ", COL_DIM, subPx));
                }
                run.add(span(PerfOverlayView.fmtHz(stats.cpuHz), COL_SUB, subPx));
            }
            x = placeRun(x, cy - lineH(valPx) / 2f - ascent(valPx), run);
            hasPrev = true;
        }

        // 4) GPU
        if (showGpuTemp || showGpuClock || showGpuUsage) {
            if (hasPrev) x = addVerticalSep(x, cy, sepH, gap);
            x = addStripDot(x, cy, dotR, COL_GPU);
            List<Span> run = new ArrayList<>();
            run.add(span("GPU ", COL_DIM, keyPx));
            if (showGpuUsage) {
                run.add(span(stats.gpuUsageKnown ? stats.gpuUsage + "%" : "\u2014", COL_VALUE, valPx));
            }
            if (showGpuTemp && stats.gpuTempC > 0f) {
                if (showGpuUsage) run.add(span(" ", COL_DIM, subPx));
                run.addAll(tempSpans(stats.gpuTempC, subPx, subPx * 0.85f));
            }
            if (showGpuClock && stats.gpuHz > 0) {
                if (showGpuUsage || (showGpuTemp && stats.gpuTempC > 0f)) {
                    run.add(span(" \u00b7 ", COL_DIM, subPx));
                }
                run.add(span(PerfOverlayView.fmtHz(stats.gpuHz), COL_SUB, subPx));
            }
            x = placeRun(x, cy - lineH(valPx) / 2f - ascent(valPx), run);
            hasPrev = true;
        }

        // 5) RAM
        if (showRam && stats.memTotalKb > 0) {
            if (hasPrev) x = addVerticalSep(x, cy, sepH, gap);
            x = addStripDot(x, cy, dotR, COL_RAM);
            List<Span> run = listOf(
                    span("RAM ", COL_DIM, keyPx),
                    span(ramUsedText() + "G", COL_VALUE, valPx));
            x = placeRun(x, cy - lineH(valPx) / 2f - ascent(valPx), run);
            hasPrev = true;
        }

        // 6) Power
        if (showBattery && stats.powerW > 0f) {
            if (hasPrev) x = addVerticalSep(x, cy, sepH, gap);
            x = addStripDot(x, cy, dotR, COL_POWER);
            x = placeRun(x, cy - lineH(valPx) / 2f - ascent(valPx),
                    listOf(span(fmt1(stats.powerW) + "W", COL_VALUE, valPx)));
            hasPrev = true;
        }

        // 7) Battery
        if (showBattery && stats.battery >= 0) {
            if (hasPrev) x = addVerticalSep(x, cy, sepH, gap);
            x = addStripDot(x, cy, dotR, COL_BAT);
            int batCol = stats.battery <= 20 ? PerfOverlayView.batteryColor(stats.battery) : COL_VALUE;
            List<Span> run = new ArrayList<>();
            run.add(span(stats.battery + "%", batCol, valPx));
            if (stats.batteryTempC > 0f) {
                run.add(span(" ", COL_DIM, subPx));
                run.addAll(tempSpans(stats.batteryTempC, subPx, subPx * 0.85f));
            }
            if (stats.charging) run.add(span(" \u26A1", COL_POWER, subPx));
            x = placeRun(x, cy - lineH(valPx) / 2f - ascent(valPx), run);
            hasPrev = true;
        }

        // 8) Fan
        if (showFan) {
            if (hasPrev) x = addVerticalSep(x, cy, sepH, gap);
            x = addStripDot(x, cy, dotR, COL_FAN);
            int duty = PerfTuner.fanPercent(ctx);
            List<Span> run = listOf(
                    span("FAN ", COL_DIM, keyPx),
                    span(duty >= 0 ? duty + "%" : "\u2014", COL_VALUE, valPx));
            x = placeRun(x, cy - lineH(valPx) / 2f - ascent(valPx), run);
        }

        // Space for subtle corner resize grip (or lock icon)
        x += sp(locked ? 16f : 12f);
        contentW = x + padX;
        contentH = stripH;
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
            int duty = PerfTuner.fanPercent(ctx);
            String mode = fanModeLabel();
            tiles.add(new TileModule("FAN", COL_FAN,
                    mode != null ? listOf(span(mode, COL_DIM, tileSubPx)) : null,
                    listOf(span(duty >= 0 ? duty + "%" : "\u2014", COL_VALUE, tileValPx)),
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
        if (dirty) rebuild();
        if (contentW <= 0f || contentH <= 0f) return;

        float radius = sp(horizontal ? 14f : 18f);
        int alpha = Math.round(Math.max(0f, Math.min(1f, opacity)) * 238f);
        int topAlpha = Math.round(alpha * 0.90f);
        bgPaint.setAlpha(255);
        bgPaint.setShader(new LinearGradient(0f, 0f, 0f, viewH,
                Color.argb(topAlpha, 16, 22, 34),
                Color.argb(alpha, 10, 14, 22),
                Shader.TileMode.CLAMP));
        canvas.drawRoundRect(0f, 0f, viewW, viewH, radius, radius, bgPaint);
        bgPaint.setShader(null);

        if (outline) {
            strokePaint.setStrokeWidth(sp(1.1f));
            strokePaint.setColor(Color.argb(Math.max(24, Math.round(48 * opacity)), 255, 255, 255));
            float h = sp(0.6f);
            canvas.drawRoundRect(h, h, viewW - h, viewH - h, radius, radius, strokePaint);
        }

        float offX = Math.max(0f, (viewW - contentW) / 2f);
        float offY = Math.max(0f, (viewH - contentH) / 2f);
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
            int glowCol = (blend(d.color) & 0x00FFFFFF) | 0x44000000;
            barPaint.setColor(glowCol);
            canvas.drawCircle(d.cx, d.cy, d.r * 1.9f, barPaint);
            barPaint.setColor(blend(d.color));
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
                    horizontal ? viewH / 2f + px * 0.35f : sp(17f), drawPaint);
        } else {
            drawResizeGrip(canvas, viewW, viewH);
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
        float[] vals = new float[graphSamples.size()];
        int i = 0;
        int valid = 0;
        float peak = 1f;
        for (Float f : graphSamples) {
            vals[i] = f;
            if (!Float.isNaN(f)) {
                peak = Math.max(peak, f);
                valid++;
            }
            i++;
        }
        if (valid < 2) return;
        float min = Float.MAX_VALUE;
        for (Float f : graphSamples) {
            if (!Float.isNaN(f)) min = Math.min(min, f);
        }
        if (min == Float.MAX_VALUE) return;
        float span = peak - min;
        graphPaint.setStrokeWidth(sp(1.4f));
        graphPaint.setColor(blend(COL_GRAPH));
        float step = vals.length > 1 ? rect.width() / (vals.length - 1f) : rect.width();
        graphPath.reset();
        graphFillPath.reset();
        int first = -1, last = -1;
        for (int j = 0; j < vals.length; j++) {
            if (!Float.isNaN(vals[j])) {
                if (first < 0) first = j;
                last = j;
            }
        }
        if (first < 0) return;
        float firstX = rect.left + first * step;
        graphFillPath.moveTo(firstX, rect.bottom);
        for (int j = first; j <= last; j++) {
            if (Float.isNaN(vals[j])) continue;
            float x = rect.left + j * step;
            float t = span < 0.35f ? 0.5f : (vals[j] - min) / span;
            float y = rect.bottom - Math.max(0f, Math.min(1f, t)) * rect.height();
            if (j == first) graphPath.moveTo(x, y);
            else graphPath.lineTo(x, y);
            graphFillPath.lineTo(x, y);
        }
        graphFillPath.lineTo(rect.left + last * step, rect.bottom);
        graphFillPath.close();
        graphFillPaint.setStyle(Paint.Style.FILL);
        graphFillPaint.setShader(new LinearGradient(0f, rect.top, 0f, rect.bottom,
                0x2A5EE08A, 0x005EE08A, Shader.TileMode.CLAMP));
        canvas.drawPath(graphFillPath, graphFillPaint);
        graphFillPaint.setShader(null);
        canvas.drawPath(graphPath, graphPaint);
    }
}
