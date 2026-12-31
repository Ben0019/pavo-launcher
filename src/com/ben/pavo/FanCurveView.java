package com.ben.pavo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.ArrayList;
import java.util.List;

/** Draggable temperature-to-duty fan curve. */
final class FanCurveView extends View {
    interface Listener {
        void onCurveChanged(String curve);
    }

    interface HoldListener {
        void onHoldMoved(int temp, int duty);
        void onHoldReleased();
    }

    private final int accent;
    private static final int MUTED = 0xB3FFFFFF;

    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axis = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curveFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint livePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint liveDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint targetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint targetDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubbleFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubbleStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubbleLink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF plot = new RectF();
    private final RectF bubble = new RectF();
    private final Path fill = new Path();

    private final String[] tempLabels = new String[71];
    private final String[] dutyLabels = new String[101];

    private final List<int[]> points = new ArrayList<>();
    private String curve = FanCurve.DEFAULT;
    private Listener listener;
    private HoldListener holdListener;
    private boolean holdDraggable;
    private boolean draggingHold;
    private int selected = 1;
    private float liveTemp = 40f;
    private int liveDuty = 30;
    private int liveRpm;
    private float targetC;
    private int targetDuty = -1;
    private boolean editable = true;
    private boolean focused;
    private long lastHaptic;
    private final Handler longPressHandler = new Handler(Looper.getMainLooper());
    private Runnable longPressAction;
    private boolean downOnPoint;
    private boolean dragging;
    private boolean longPressFired;
    private float downX;
    private float downY;
    private float touchX;
    private float touchY;
    private boolean touching;
    private final int touchSlop;
    private final float baseTextSize;
    private final float bubbleTextSize;
    private final String rpmUnit;
    private static final long POINT_LONG_PRESS_MS = 1200L;
    private static final float DRAG_SLOP_DP = 18f;

    FanCurveView(Context c) {
        super(c);
        accent = ThemeColors.accent();
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        baseTextSize = Ui.dpf(c, 8.5f);
        bubbleTextSize = Ui.dpf(c, 9.5f);
        rpmUnit = Loc.s(c, "RPM");
        grid.setColor(0x22FFFFFF);
        axis.setStyle(Paint.Style.STROKE);
        axis.setStrokeWidth(Ui.dpf(c, 1.2f));
        axis.setColor(0x66FFFFFF);
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeWidth(Ui.dpf(c, 2.5f));
        curvePaint.setStrokeCap(Paint.Cap.ROUND);
        curvePaint.setColor(accent);
        curveFill.setColor(HeatColor.withAlpha(accent, 0x22));
        pointPaint.setStyle(Paint.Style.STROKE);
        pointPaint.setStrokeWidth(Ui.dpf(c, 2f));
        pointPaint.setColor(accent);
        pointFill.setColor(0xFF0B0E14);
        textPaint.setColor(MUTED);
        textPaint.setTextSize(baseTextSize);
        livePaint.setStyle(Paint.Style.STROKE);
        livePaint.setStrokeWidth(Ui.dpf(c, 1f));
        livePaint.setColor(0x66FFFFFF);
        livePaint.setPathEffect(new DashPathEffect(new float[]{
                Ui.dpf(c, 3), Ui.dpf(c, 4)}, 0));
        liveDot.setColor(0xFFFFFFFF);
        targetPaint.setStyle(Paint.Style.STROKE);
        targetPaint.setStrokeWidth(Ui.dpf(c, 1.4f));
        targetPaint.setColor(0xCC4DD0E1);
        targetPaint.setPathEffect(new DashPathEffect(new float[]{
                Ui.dpf(c, 2), Ui.dpf(c, 2)}, 0));
        targetDot.setStyle(Paint.Style.FILL);
        targetDot.setColor(0xFF4DD0E1);
        focusPaint.setStyle(Paint.Style.STROKE);
        focusPaint.setStrokeWidth(Ui.dpf(c, 2f));
        focusPaint.setColor(accent);
        bubbleFill.setStyle(Paint.Style.FILL);
        bubbleFill.setColor(0xE60B0E14);
        bubbleStroke.setStyle(Paint.Style.STROKE);
        bubbleStroke.setStrokeWidth(Ui.dpf(c, 1f));
        bubbleStroke.setColor(HeatColor.withAlpha(accent, 0xCC));
        bubbleLink.setStyle(Paint.Style.STROKE);
        bubbleLink.setStrokeWidth(Ui.dpf(c, 1f));
        bubbleLink.setColor(0x66FFFFFF);
        for (int t = 30; t <= 100; t++) {
            tempLabels[t - 30] = Loc.number(c, t + "°");
        }
        for (int p = 0; p <= 100; p++) {
            dutyLabels[p] = p + "%";
        }
        setFocusable(true);
        setFocusableInTouchMode(true);
        setDefaultFocusHighlightEnabled(false);
        setMinimumHeight(Ui.dp(c, 120));
        setContentDescription(Loc.s(getContext(),
                "Fan curve. Right stick adjusts speed; D-pad or left stick selects points."));
        setCurve(curve);
    }

    void setListener(Listener l) {
        listener = l;
    }

    void setHoldListener(HoldListener l) {
        holdListener = l;
    }

    void setHoldDraggable(boolean value) {
        if (holdDraggable == value) return;
        holdDraggable = value;
        if (!value) draggingHold = false;
        invalidate();
    }

    boolean isHoldDraggable() {
        return holdDraggable;
    }

    boolean isEditable() {
        return editable;
    }

    void setEditable(boolean value) {
        if (editable == value) return;
        editable = value;
        if (!value) {
            dragging = false;
            cancelPointLongPress();
        }
        invalidate();
    }

    void setCurve(String value) {
        setCurve(value, true);
    }

    /**
     * @param terminal add a 100 °C end stop. Unified HOLD curves already carry
     *                 their own end stop; this is kept for API compatibility.
     */
    void setCurve(String value, boolean terminal) {
        String normalized = value == null ? FanCurve.DEFAULT
                : terminal ? FanCurve.ensureTerminal(value)
                : FanCurve.sanitizeCurve(value, FanCurve.DEFAULT);
        if (normalized.equals(curve) && !points.isEmpty()) {
            return;
        }
        cancelPointLongPress();
        dragging = false;
        longPressFired = false;
        curve = normalized;
        points.clear();
        points.addAll(FanCurve.points(curve));
        selected = Math.max(0, Math.min(selected, points.size() - 1));
        invalidate();
    }

    /** HOLD crosshair at the selected temperature and duty; temp 0 hides it. */
    void setTarget(float temp, int duty) {
        if (Math.abs(targetC - temp) < 0.01f && targetDuty == duty) return;
        targetC = temp;
        targetDuty = duty;
        invalidate();
    }

    int selectedTemp() {
        return selected >= 0 && selected < points.size() ? points.get(selected)[0] : -1;
    }

    int selectedDuty() {
        return selected >= 0 && selected < points.size() ? points.get(selected)[1] : -1;
    }

    String curve() {
        return FanCurve.serialize(points);
    }

    void setLive(float temp, int duty) {
        setLive(temp, duty, 0);
    }

    void setLive(float temp, int duty, int rpm) {
        int clampedDuty = Math.max(0, Math.min(100, duty));
        int safeRpm = Math.max(0, rpm);
        if (Math.abs(liveTemp - temp) < 0.05f && liveDuty == clampedDuty
                && liveRpm == safeRpm) {
            return;
        }
        liveTemp = temp;
        liveDuty = clampedDuty;
        liveRpm = safeRpm;
        try {
            setStateDescription(Math.round(liveTemp) + "° · " + liveDuty + "%"
                    + (liveRpm > 0 ? " · " + liveRpm + " " + rpmUnit : ""));
        } catch (Throwable ignored) {
        }
        invalidate();
    }

    private void layoutPlot() {
        float left = Ui.dpf(getContext(), 34);
        float top = Ui.dpf(getContext(), 6);
        float right = getWidth() - Ui.dpf(getContext(), 10);
        float bottom = getHeight() - Ui.dpf(getContext(), 22);
        plot.set(left, top, Math.max(left + 1, right), Math.max(top + 1, bottom));
    }

    private float xFor(int temp) {
        return plot.left + (Math.max(30, Math.min(100, temp)) - 30) / 70f * plot.width();
    }

    private float yFor(int duty) {
        return plot.bottom - Math.max(0, Math.min(100, duty)) / 100f * plot.height();
    }

    private int tempFor(float x) {
        return Math.round(30 + (x - plot.left) / Math.max(1, plot.width()) * 70);
    }

    private int dutyFor(float y) {
        return Math.round((plot.bottom - y) / Math.max(1, plot.height()) * 100);
    }

    private int dutyAtPoints(float temperature) {
        if (points.isEmpty()) return 0;
        if (!Float.isFinite(temperature)) return points.get(points.size() - 1)[1];
        int[] first = points.get(0);
        if (temperature <= first[0]) return first[1];
        for (int i = 1; i < points.size(); i++) {
            int[] a = points.get(i - 1);
            int[] b = points.get(i);
            if (temperature <= b[0]) {
                if (b[0] <= a[0]) return b[1];
                float f = (temperature - a[0]) / (float) (b[0] - a[0]);
                return Math.round(a[1] + (b[1] - a[1]) * f);
            }
        }
        return points.get(points.size() - 1)[1];
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        layoutPlot();
        c.drawRect(plot, grid);
        boolean denseGrid = plot.width() > Ui.dpf(getContext(), 220);
        // Light major grid at 10°/20° and 10%/20% intervals.
        int tempGridStep = denseGrid ? 10 : 20;
        for (int t = 30 + tempGridStep; t < 100; t += tempGridStep) {
            float x = xFor(t);
            c.drawLine(x, plot.top, x, plot.bottom, grid);
        }
        int dutyGridStep = plot.height() > Ui.dpf(getContext(), 90) ? 10 : 20;
        for (int p = dutyGridStep; p < 100; p += dutyGridStep) {
            float y = yFor(p);
            c.drawLine(plot.left, y, plot.right, y, grid);
        }
        c.drawRect(plot, axis);

        textPaint.setTextSize(baseTextSize);
        textPaint.setColor(MUTED);
        float ascent = textPaint.ascent();
        float descent = textPaint.descent();
        float tick = Ui.dpf(getContext(), 3f);
        float xLabelY = plot.bottom + Ui.dpf(getContext(), 12);

        // Pick a label stride that never overlaps on this view's width.
        float labelGap = Ui.dpf(getContext(), 5);
        float widestTemp = textPaint.measureText(tempLabels[70]) + labelGap;
        int tempStep = 35;
        int[] tempSteps = {5, 10, 35};
        for (int candidate : tempSteps) {
            if (plot.width() * candidate / 70f >= widestTemp) {
                tempStep = candidate;
                break;
            }
        }
        textPaint.setTextAlign(Paint.Align.CENTER);
        for (int t = 30; t <= 100; t += tempStep) {
            float x = xFor(t);
            c.drawLine(x, plot.bottom, x, plot.bottom + tick, axis);
            c.drawText(tempLabels[t - 30], x, xLabelY, textPaint);
        }

        // Duty labels: fewer rows on short graphs.
        float lineHeight = descent - ascent + Ui.dpf(getContext(), 4);
        int dutyStep = 50;
        int[] dutySteps = {5, 10, 20, 25, 50};
        for (int candidate : dutySteps) {
            if (plot.height() * candidate / 100f >= lineHeight) {
                dutyStep = candidate;
                break;
            }
        }
        textPaint.setTextAlign(Paint.Align.RIGHT);
        float yLabelX = plot.left - Ui.dpf(getContext(), 5);
        for (int p = 0; p <= 100; p += dutyStep) {
            float y = yFor(p);
            c.drawLine(plot.left - tick, y, plot.left, y, axis);
            c.drawText(dutyLabels[p], yLabelX, y - (ascent + descent) / 2f, textPaint);
        }

        if (points.isEmpty()) return;
        fill.reset();
        int n = points.size();
        for (int i = 0; i < n; i++) {
            int[] p = points.get(i);
            float x = xFor(p[0]);
            float y = yFor(p[1]);
            if (i == 0) {
                fill.moveTo(x, plot.bottom);
                fill.lineTo(x, y);
            } else {
                fill.lineTo(x, y);
            }
        }
        fill.lineTo(xFor(points.get(n - 1)[0]), plot.bottom);
        fill.close();
        float average = 0f;
        for (int[] p : points) average += HeatColor.severity(p[1], p[0]);
        average /= Math.max(1, n);
        curveFill.setColor(HeatColor.withAlpha(HeatColor.ramp(average), 0x22));
        c.drawPath(fill, curveFill);

        // Draw the line in segments so its colour follows duty and temperature.
        for (int i = 1; i < n; i++) {
            int[] a = points.get(i - 1);
            int[] b = points.get(i);
            float severity = (HeatColor.severity(a[1], a[0])
                    + HeatColor.severity(b[1], b[0])) / 2f;
            curvePaint.setColor(HeatColor.ramp(severity));
            c.drawLine(xFor(a[0]), yFor(a[1]), xFor(b[0]), yFor(b[1]), curvePaint);
        }

        float pointRadius = Ui.dpf(getContext(), holdDraggable ? 2.6f : 4f);
        float selectedRadius = Ui.dpf(getContext(), 5.2f);
        for (int i = 0; i < n; i++) {
            int[] p = points.get(i);
            float x = xFor(p[0]);
            float y = yFor(p[1]);
            int pointColor = HeatColor.ramp(HeatColor.severity(p[1], p[0]));
            boolean selectedNow = !holdDraggable && editable && i == selected;
            float r = selectedNow ? selectedRadius : pointRadius;
            pointPaint.setColor(pointColor);
            pointFill.setColor(selectedNow ? pointColor : 0xFF0B0E14);
            c.drawCircle(x, y, r, pointFill);
            c.drawCircle(x, y, r, pointPaint);
            if (focused && selectedNow && editable) {
                c.drawCircle(x, y, r + Ui.dpf(getContext(), 4f), focusPaint);
            }
        }

        int liveX = Math.round(Math.max(30f, Math.min(100f, liveTemp)));
        float lx = xFor(liveX);
        float ly = yFor(dutyAtPoints(liveTemp));
        int liveColor = HeatColor.ramp(HeatColor.fanSeverity(liveDuty, liveRpm, liveTemp));
        livePaint.setColor(HeatColor.withAlpha(liveColor, 0x99));
        liveDot.setColor(liveColor);
        c.drawLine(lx, plot.top, lx, plot.bottom, livePaint);
        c.drawCircle(lx, ly, Ui.dpf(getContext(), 3f), liveDot);

        if (targetC > 0f) {
            int txTemp = Math.round(Math.max(30f, Math.min(100f, targetC)));
            float tx = xFor(txTemp);
            c.drawLine(tx, plot.top, tx, plot.bottom, targetPaint);
            if (targetDuty >= 0) {
                float ty = yFor(FanCurve.clamp(targetDuty, 0, 100));
                c.drawLine(plot.left, ty, plot.right, ty, targetPaint);
                c.drawCircle(tx, ty, Ui.dpf(getContext(), 3.5f), targetDot);
            }
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setColor(0xFF4DD0E1);
            c.drawText(tempLabels[txTemp - 30],
                    tx, plot.top + Ui.dpf(getContext(), 10f), textPaint);
            textPaint.setColor(MUTED);
        }
        boolean hasHoldTarget = holdDraggable && targetC > 0f && targetDuty >= 0;
        boolean hasSelected = !holdDraggable && editable && selected >= 0
                && selected < points.size();
        if (hasHoldTarget || ((focused || dragging) && hasSelected)) {
            drawPointBubble(c);
        }
    }

    private String tempLabel(int temp) {
        int t = Math.max(30, Math.min(100, temp));
        return tempLabels[t - 30];
    }

    private String dutyLabel(int duty) {
        int d = Math.max(0, Math.min(100, duty));
        return dutyLabels[d];
    }

    private void drawPointBubble(Canvas c) {
        int temp;
        int duty;
        if (holdDraggable) {
            temp = FanCurve.clamp(Math.round(targetC), 30, 95);
            duty = FanCurve.clamp(targetDuty, 0, 100);
        } else {
            if (selected < 0 || selected >= points.size()) return;
            int[] p = points.get(selected);
            temp = p[0];
            duty = p[1];
        }
        float x = xFor(temp);
        float y = yFor(duty);
        textPaint.setTextSize(bubbleTextSize);
        String label = tempLabel(temp) + "  ·  " + dutyLabel(duty);
        textPaint.setTextAlign(Paint.Align.CENTER);
        float tw = textPaint.measureText(label);
        float padX = Ui.dpf(getContext(), 8f);
        float padY = Ui.dpf(getContext(), 5f);
        float bw = tw + padX * 2f;
        float bh = bubbleTextSize + padY * 2f;
        float pad = Ui.dpf(getContext(), 5f);
        float bx;
        float by;
        if (touching) {
            // Put the readout in the opposite corner so the finger never covers it.
            boolean right = touchX < plot.centerX();
            boolean bottom = touchY < plot.centerY();
            bx = right ? plot.right - bw - pad : plot.left + pad;
            by = bottom ? plot.bottom - bh - pad : plot.top + pad;
            bx = Math.max(plot.left, Math.min(plot.right - bw, bx));
            by = Math.max(plot.top, Math.min(plot.bottom - bh, by));
            // A faint leader keeps the bubble tied to the point being moved.
            float ax = Math.max(bx, Math.min(bx + bw, x));
            float ay = Math.max(by, Math.min(by + bh, y));
            c.drawLine(x, y, ax, ay, bubbleLink);
        } else {
            bx = Math.max(plot.left, Math.min(plot.right - bw, x - bw / 2f));
            by = y - bh - Ui.dpf(getContext(), 7f);
            if (by < plot.top) by = y + Ui.dpf(getContext(), 7f);
            by = Math.min(by, plot.bottom - bh);
        }
        bubble.set(bx, by, bx + bw, by + bh);
        float radius = Ui.dpf(getContext(), 7f);
        c.drawRoundRect(bubble, radius, radius, bubbleFill);
        c.drawRoundRect(bubble, radius, radius, bubbleStroke);
        textPaint.setColor(0xFFFFFFFF);
        float baseline = by + bh / 2f - (textPaint.ascent() + textPaint.descent()) / 2f;
        c.drawText(label, bx + bw / 2f, baseline, textPaint);
        textPaint.setColor(MUTED);
        textPaint.setTextSize(baseTextSize);
    }

    /** Left/right controller navigation: moves the selected point or HOLD target. */
    boolean moveSelection(int delta) {
        if (delta == 0) return false;
        if (holdDraggable) {
            if (!(targetC > 0f) || targetDuty < 0) return false;
            int cur = Math.round(targetC);
            int t = FanCurve.clamp(cur + delta, 30, 95);
            if (t == cur) return false;
            targetC = t;
            invalidate();
            if (holdListener != null) holdListener.onHoldMoved(t, targetDuty);
            Haptics.tick(this);
            return true;
        }
        if (!editable || points.isEmpty()) return false;
        int next = Math.max(0, Math.min(points.size() - 1, selected + delta));
        if (next == selected) return false;
        selected = next;
        invalidate();
        Haptics.tick(this);
        return true;
    }

    /** Right stick: changes only the selected point's duty, or HOLD target duty. */
    boolean adjustSelectedDuty(int delta) {
        if (delta == 0) return false;
        if (holdDraggable) {
            if (targetDuty < 0 || !(targetC > 0f)) return false;
            int d = FanCurve.clamp(targetDuty + delta, 0, 100);
            if (d == targetDuty) return false;
            targetDuty = d;
            invalidate();
            if (holdListener != null) {
                holdListener.onHoldMoved(FanCurve.clamp(Math.round(targetC), 30, 95), d);
            }
            Haptics.tick(this);
            return true;
        }
        if (!editable || points.isEmpty() || selected < 0
                || selected >= points.size()) return false;
        int[] p = points.get(selected);
        int duty = FanCurve.clamp(p[1] + delta, 0, 100);
        if (duty == p[1]) return false;
        points.set(selected, new int[]{p[0], duty});
        curve = FanCurve.serialize(points);
        invalidate();
        if (listener != null) listener.onCurveChanged(curve);
        Haptics.tick(this);
        return true;
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        focused = gainFocus;
        invalidate();
    }

    private static int snap5(int value) {
        return Math.round(value / 5f) * 5;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (points.isEmpty()) return false;
        if (!editable && !holdDraggable) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                layoutPlot();
                downX = event.getX();
                downY = event.getY();
                touchX = downX;
                touchY = downY;
                touching = true;
                dragging = false;
                draggingHold = false;
                longPressFired = false;
                if (holdDraggable) {
                    if (targetC > 0f && targetDuty >= 0) {
                        float holdHit = Ui.dpf(getContext(), 34f);
                        float hx = xFor(Math.round(targetC));
                        float hy = yFor(targetDuty);
                        float hdx = downX - hx;
                        float hdy = downY - hy;
                        if (hdx * hdx + hdy * hdy <= holdHit * holdHit) {
                            draggingHold = true;
                            requestFocus();
                            if (getParent() != null) {
                                getParent().requestDisallowInterceptTouchEvent(true);
                            }
                            cancelPointLongPress();
                            invalidate();
                            return true;
                        }
                    }
                    // HOLD shows only the hold target; taps on the plot do not edit points.
                    return true;
                }
                if (!editable) return false;
                int best = -1;
                float bestD = Float.MAX_VALUE;
                for (int i = 0; i < points.size(); i++) {
                    int[] p = points.get(i);
                    float dx = downX - xFor(p[0]);
                    float dy = downY - yFor(p[1]);
                    float d = dx * dx + dy * dy;
                    if (d < bestD) {
                        bestD = d;
                        best = i;
                    }
                }
                float hit = Ui.dpf(getContext(), 14f);
                downOnPoint = best >= 0 && bestD <= hit * hit;
                if (downOnPoint) selected = best;
                requestFocus();
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                scheduleLongPress();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                touchX = event.getX();
                touchY = event.getY();
                if (draggingHold) {
                    int t = FanCurve.clamp(Math.round(tempFor(event.getX())), 30, 95);
                    int d = FanCurve.clamp(Math.round(dutyFor(event.getY())), 0, 100);
                    if (t != Math.round(targetC) || d != targetDuty) {
                        targetC = t;
                        targetDuty = d;
                        invalidate();
                        long now = SystemClock.uptimeMillis();
                        if (now - lastHaptic >= 45) {
                            lastHaptic = now;
                            Haptics.tick(this);
                        }
                        if (holdListener != null) holdListener.onHoldMoved(t, d);
                    }
                    return true;
                }
                if (longPressFired) return true;
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                float dist = (float) Math.hypot(dx, dy);
                if (dist > touchSlop) cancelPointLongPress();
                if (!editable) return false;
                if (!dragging && dist > Ui.dpf(getContext(), DRAG_SLOP_DP)) {
                    dragging = true;
                    cancelPointLongPress();
                }
                if (!dragging || !downOnPoint || selected < 0
                        || selected >= points.size()) {
                    return true;
                }
                int minT = selected == 0 ? 30 : points.get(selected - 1)[0] + 1;
                int maxT = selected == points.size() - 1
                        ? 100 : points.get(selected + 1)[0] - 1;
                if (maxT < minT) maxT = minT;
                int t = FanCurve.clamp(snap5(tempFor(event.getX())), minT, maxT);
                int d = FanCurve.clamp(Math.round(dutyFor(event.getY())), 0, 100);
                int[] p = points.get(selected);
                if (p[0] == t && p[1] == d) return true;
                points.set(selected, new int[]{t, d});
                curve = FanCurve.serialize(points);
                long now = SystemClock.uptimeMillis();
                if (now - lastHaptic >= 45) {
                    lastHaptic = now;
                    Haptics.tick(this);
                }
                invalidate();
                if (listener != null) listener.onCurveChanged(curve);
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                cancelPointLongPress();
                if (draggingHold) {
                    draggingHold = false;
                    touching = false;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    Haptics.click(this);
                    if (holdListener != null) holdListener.onHoldReleased();
                    return true;
                }
                dragging = false;
                longPressFired = false;
                touching = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                if (editable) Haptics.click(this);
                return true;
            }
        }
        return super.onTouchEvent(event);
    }

    private void scheduleLongPress() {
        cancelPointLongPress();
        if (!editable || holdDraggable) return;
        longPressAction = new Runnable() {
            @Override public void run() {
                longPressFired = true;
                if (!editable || holdDraggable) {
                    longPressAction = null;
                    return;
                }
                if (downOnPoint) {
                    removeSelectedPoint();
                } else {
                    addPointAt(downX, downY);
                }
                longPressAction = null;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
            }
        };
        longPressHandler.postDelayed(longPressAction, POINT_LONG_PRESS_MS);
    }

    private void cancelPointLongPress() {
        if (longPressAction == null) return;
        longPressHandler.removeCallbacks(longPressAction);
        longPressAction = null;
    }

    /** Insert a point at the long-press position, keeping the min gap. */
    private boolean addPointAt(float x, float y) {
        if (!editable || holdDraggable || points.size() >= 24) return false;
        int t = FanCurve.clamp(Math.round(tempFor(x)), 31, 99);
        int index = 0;
        while (index < points.size() && points.get(index)[0] < t) index++;
        if (index <= 0 || index >= points.size()) return false;
        int prev = points.get(index - 1)[0];
        int next = points.get(index)[0];
        if (t - prev < 2) t = prev + 2;
        if (next - t < 2) t = next - 2;
        if (t <= prev || t >= next) return false;
        int d = FanCurve.clamp(Math.round(dutyFor(y)), 0, 100);
        points.add(index, new int[]{t, d});
        selected = index;
        curve = FanCurve.serialize(points);
        invalidate();
        if (listener != null) listener.onCurveChanged(curve);
        Haptics.longPress(this);
        return true;
    }

    /** Remove the selected point. Endpoints stay so the curve keeps its range. */
    private boolean removeSelectedPoint() {
        if (!editable || holdDraggable || points.size() <= 2) return false;
        if (selected <= 0 || selected >= points.size() - 1) return false;
        points.remove(selected);
        if (selected >= points.size()) selected = points.size() - 1;
        curve = FanCurve.serialize(points);
        invalidate();
        if (listener != null) listener.onCurveChanged(curve);
        Haptics.longPress(this);
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelPointLongPress();
        super.onDetachedFromWindow();
    }
}
