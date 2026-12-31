package com.ben.pavo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** Full-card editor for placing controller buttons over a game screen. */
final class TouchMapEditorView extends View {
    interface Listener {
        void onLayoutMoved(boolean finished);
        default void onTargetSelected(TouchTarget target) {}
        default void onJoystickSelected(int code) {}
        default void onComboSelected(TouchCombo combo) {}
    }

    private static final int INVALID_POINTER = -1;
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint screen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guide = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final JoystickArt joystick;
    private final RectF screenRect = new RectF();
    private final List<TouchTarget> targets = new ArrayList<>();
    private final List<TouchCombo> combos = new ArrayList<>();
    private final TouchStick stick = TouchStick.defaults();
    private boolean stickEnabled;
    private RightStick right = RightStick.defaults();
    private boolean overlayMode;
    private Listener listener;
    private TouchTarget dragged;
    private TouchTarget resizing;
    private TouchTarget selected;
    private TouchCombo draggedCombo;
    private TouchCombo resizingCombo;
    private TouchCombo selectedCombo;
    private int selectedJoy = -1;
    private boolean resizingStick;
    private boolean resizingRight;
    private float leftJoyAlpha = 1f;
    private float rightJoyAlpha = 1f;
    private boolean leftJoyHidden;
    private boolean rightJoyHidden;
    private boolean comboEditable;
    private boolean layoutEditing;
    private boolean buttonsHidden;
    private boolean draggingStick;
    private boolean draggingRight;
    private float downX;
    private float downY;
    private int activePointerId = INVALID_POINTER;
    private TouchTarget cancelTarget;
    private TouchCombo cancelCombo;
    private TouchStick cancelStick;
    private TouchStick cancelRight;

    TouchMapEditorView(Context context) {
        super(context);
        setFocusable(false);
        setClickable(true);
        bg.setColor(0x33000000);
        screen.setColor(0xFF0A1118);
        screen.setStyle(Paint.Style.FILL);
        grid.setColor(0x14FFFFFF);
        grid.setStrokeWidth(Ui.dp(context, 1));
        fill.setColor(0x3345D7FF);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Ui.dp(context, 1.6f));
        ring.setColor(0xCC8BE9FF);
        label.setColor(0xF2FFFFFF);
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(Fonts.uiMedium());
        label.setTextSize(Ui.dp(context, 11));
        hint.setColor(0x77FFFFFF);
        hint.setTextSize(Ui.dp(context, 9));
        hint.setTypeface(Fonts.ui());
        guide.setColor(0x33FFFFFF);
        guide.setStyle(Paint.Style.STROKE);
        guide.setStrokeWidth(Ui.dp(context, 1));
        joystick = new JoystickArt(context);
    }

    /** Embedded editor in the full app is always editable; overlay only in layout edit. */
    private boolean canEditLayout() {
        return !overlayMode || layoutEditing;
    }

    void setLayout(List<TouchTarget> next, TouchStick nextStick, boolean useStick) {
        setLayout(next, nextStick, useStick, right);
    }

    void setLayout(List<TouchTarget> next, TouchStick nextStick, boolean useStick,
                   RightStick nextRight) {
        List<TouchTarget> copy = new ArrayList<>();
        if (next != null) {
            int count = 0;
            for (TouchTarget t : next) {
                if (t == null) continue;
                copy.add(t.copy());
                if (++count >= TouchTarget.MAX_COUNT) break;
            }
        }
        targets.clear();
        targets.addAll(copy);
        TouchStick s = nextStick == null ? TouchStick.defaults() : nextStick;
        stick.x = TouchStick.clampPos(s.x);
        stick.y = TouchStick.clampPos(s.y);
        stick.radius = TouchStick.clampRadius(s.radius);
        stickEnabled = useStick;
        right = nextRight == null ? RightStick.defaults() : nextRight.copy();
        clearTransient();
        // Preserve selection only if the selected object is still present.
        invalidate();
    }

    void setTargets(List<TouchTarget> next) {
        setLayout(next, stick, stickEnabled, right);
    }

    List<TouchTarget> targets() {
        return targets;
    }

    TouchStick stick() {
        return stick.copy();
    }

    RightStick rightStick() {
        return right.copy();
    }

    void setCombos(List<TouchCombo> next) {
        combos.clear();
        if (next != null) {
            int count = 0;
            for (TouchCombo c : next) {
                if (c == null) continue;
                combos.add(c.copy());
                if (++count >= TouchCombo.MAX_COUNT) break;
            }
        }
        draggedCombo = null;
        resizingCombo = null;
        selectedCombo = null;
        cancelCombo = null;
        invalidate();
    }

    List<TouchCombo> combos() {
        return combos;
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    void setOverlayMode(boolean overlay) {
        overlayMode = overlay;
        computeScreenRect();
        invalidate();
    }

    void setComboEditable(boolean editable) {
        comboEditable = editable;
        if (!editable) {
            draggedCombo = null;
            resizingCombo = null;
            selectedCombo = null;
        }
        invalidate();
    }

    void setButtonsHidden(boolean hidden) {
        buttonsHidden = hidden;
        invalidate();
    }

    void setLayoutEditing(boolean editing) {
        layoutEditing = editing;
        clearTransient();
        invalidate();
    }

    void setJoystickAppearance(boolean leftHidden, float leftAlpha,
                               boolean rightHidden, float rightAlpha) {
        leftJoyHidden = leftHidden;
        leftJoyAlpha = TouchTarget.clampAlpha(leftAlpha);
        rightJoyHidden = rightHidden;
        rightJoyAlpha = TouchTarget.clampAlpha(rightAlpha);
        invalidate();
    }

    TouchTarget selectedTarget() {
        return selected;
    }

    private void clearTransient() {
        activePointerId = INVALID_POINTER;
        dragged = null;
        resizing = null;
        selected = null;
        draggedCombo = null;
        resizingCombo = null;
        selectedCombo = null;
        selectedJoy = -1;
        resizingStick = false;
        resizingRight = false;
        draggingStick = false;
        draggingRight = false;
        cancelTarget = null;
        cancelCombo = null;
        cancelStick = null;
        cancelRight = null;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        computeScreenRect();
        boolean editable = canEditLayout();
        if (buttonsHidden && !layoutEditing) return;
        if (!overlayMode) {
            canvas.drawRoundRect(new RectF(0, 0, getWidth(), getHeight()),
                    Ui.dp(getContext(), 18), Ui.dp(getContext(), 18), bg);
            canvas.drawRoundRect(screenRect, Ui.dp(getContext(), 12),
                    Ui.dp(getContext(), 12), screen);
            canvas.drawRoundRect(screenRect, Ui.dp(getContext(), 12),
                    Ui.dp(getContext(), 12), guide);

            // Sparse 16:9 alignment grid.
            for (int i = 1; i < 8; i++) {
                float x = screenRect.left + screenRect.width() * i / 8f;
                canvas.drawLine(x, screenRect.top, x, screenRect.bottom, grid);
            }
            for (int i = 1; i < 5; i++) {
                float y = screenRect.top + screenRect.height() * i / 5f;
                canvas.drawLine(screenRect.left, y, screenRect.right, y, grid);
            }
            canvas.drawText(Loc.s(getContext(), "GAME SCREEN · DRAG THE BUTTONS"),
                    screenRect.left + Ui.dp(getContext(), 10),
                    screenRect.top + Ui.dp(getContext(), 17), hint);
        }

        if (stickEnabled) {
            drawStick(canvas);
        }
        drawRightStick(canvas);
        TouchTarget r3 = null;
        for (TouchTarget t : targets) {
            if (t.code == TouchTarget.R3_STICK) {
                r3 = t;
                continue;
            }
            if (stickEnabled && isDpad(t.code)) continue;
            if (buttonsHidden && !layoutEditing) continue;
            if (t.hidden && !editable) continue;
            float radius = t.radius * screenRect.height();
            float cx = screenRect.left + t.x * screenRect.width();
            float cy = screenRect.top + t.y * screenRect.height();
            boolean isSelected = t == selected;
            int color = t.code >= TouchTarget.DPAD_UP && t.code < 560
                    ? 0xFFFFC857 : TouchTarget.colorFor(t.code);
            int a = Math.max(0, Math.min(255, Math.round(t.alpha * 255f)));
            if (t.hidden) a = Math.max(36, a / 3);
            fill.setColor(withAlpha(color, Math.round(a * 0.16f)));
            ring.setColor(withAlpha(color, t.hidden ? Math.max(80, a) : a));
            fill.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy, radius, fill);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Ui.dp(getContext(), 1.8f));
            if (t.hidden) {
                ring.setPathEffect(new android.graphics.DashPathEffect(
                        new float[]{Ui.dp(getContext(), 4), Ui.dp(getContext(), 4)}, 0));
            } else {
                ring.setPathEffect(null);
            }
            canvas.drawCircle(cx, cy, radius, ring);
            ring.setPathEffect(null);
            if (isSelected) {
                ring.setColor(0xBFFFFFFF);
                canvas.drawCircle(cx, cy, radius * 1.25f, ring);
            }
            label.setTextSize(Math.max(Ui.dp(getContext(), 9), radius * 0.32f));
            label.setColor(withAlpha(0xFFFFFFFF, Math.max(110, a)));
            Paint.FontMetrics fm = label.getFontMetrics();
            canvas.drawText(localizedText(t.label), cx,
                    cy - (fm.ascent + fm.descent) / 2f, label);
            if (editable) {
                drawResizeHandle(canvas, cx, cy, radius);
            }
        }
        if (r3 != null) {
            boolean show = !r3.hidden || editable;
            if (show && (!rightJoyHidden || editable)) {
                float rr = r3.radius * screenRect.height();
                float alpha = Math.min(r3.alpha, rightJoyAlpha)
                        * (r3.hidden || rightJoyHidden ? 0.24f : 1f);
                joystick.draw(canvas, screenRect.left + r3.x * screenRect.width(),
                        screenRect.top + r3.y * screenRect.height(), rr,
                        0xFFFFC857, alpha, Loc.s(getContext(), "R3 STICK"),
                        selected == r3);
                if (editable) {
                    drawResizeHandle(canvas,
                            screenRect.left + r3.x * screenRect.width(),
                            screenRect.top + r3.y * screenRect.height(), rr);
                }
            }
        }
        for (TouchCombo c : combos) {
            if (c.hidden && !editable) continue;
            float ccx = screenRect.left + c.x * screenRect.width();
            float ccy = screenRect.top + c.y * screenRect.height();
            float cr = c.radius * screenRect.height();
            float alpha = c.alpha * (c.hidden ? 0.24f : 1f);
            joystick.draw(canvas, ccx, ccy, cr, 0xFF69D98B, alpha,
                    comboText(c), c == selectedCombo || c == draggedCombo);
            if (editable && comboEditable) drawResizeHandle(canvas, ccx, ccy, cr);
        }
    }

    private float stickRadiusPx() {
        return stick.radius * screenRect.height();
    }

    private float rightRadiusPx() {
        // Radii are normalized against screen height for every stick/zone,
        // matching the native helper's aspect-corrected touch mapping.
        return right.zone.radius * screenRect.height();
    }

    private void drawRightStick(Canvas canvas) {
        if (right.mode == RightStick.OFF) return;
        boolean editable = canEditLayout();
        if (rightJoyHidden && !editable) return;
        if (right.mode == RightStick.MOUSE) {
            hint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(Loc.s(getContext(), "MOUSE · R1 CLICK · R2 RIGHT CLICK"),
                    screenRect.right - Ui.dp(getContext(), 10),
                    screenRect.top + Ui.dp(getContext(), 18), hint);
            hint.setTextAlign(Paint.Align.LEFT);
            return;
        }
        float cx = screenRect.left + right.zone.x * screenRect.width();
        float cy = screenRect.top + right.zone.y * screenRect.height();
        float r = rightRadiusPx();
        if (right.mode == RightStick.AIM) {
            float alpha = rightJoyAlpha * (rightJoyHidden ? 0.24f : 1f);
            joystick.draw(canvas, cx, cy, r, 0xFF8BE9FF,
                    draggingRight || resizingRight ? 1f : 0.92f * alpha,
                    Loc.s(getContext(), "AIM SWIPE"),
                    selectedJoy == TouchTarget.RIGHT_JOY
                            || draggingRight || resizingRight);
            int arm = Ui.dp(getContext(), 8);
            ring.setColor(draggingRight || resizingRight
                    ? 0xCCFFFFFF : 0xAA8BE9FF);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Ui.dp(getContext(), 1.6f));
            canvas.drawLine(cx - r, cy, cx + r, cy, ring);
            canvas.drawLine(cx - r, cy, cx - r + arm, cy - arm, ring);
            canvas.drawLine(cx - r, cy, cx - r + arm, cy + arm, ring);
            canvas.drawLine(cx + r, cy, cx + r - arm, cy - arm, ring);
            canvas.drawLine(cx + r, cy, cx + r - arm, cy + arm, ring);
            if (editable) drawResizeHandle(canvas, cx, cy, r);
            return;
        }
        int color = right.mode == RightStick.MOBA ? 0xFFB99CFF
                : (right.mode == RightStick.JOYSTICK ? 0xFF8BE9FF : 0xFFFFC857);
        String title = right.mode == RightStick.MOBA ? "MOBA STICK"
                : (right.mode == RightStick.JOYSTICK ? "RIGHT STICK" : "SWIPE");
        title = Loc.s(getContext(), title);
        float alpha = rightJoyAlpha * (rightJoyHidden ? 0.24f : 1f);
        joystick.draw(canvas, cx, cy, r, color,
                draggingRight || resizingRight ? 1f : 0.92f * alpha,
                title, selectedJoy == TouchTarget.RIGHT_JOY
                        || draggingRight || resizingRight);
        if (editable) drawResizeHandle(canvas, cx, cy, r);
    }

    private void drawStick(Canvas canvas) {
        boolean editable = canEditLayout();
        if (leftJoyHidden && !editable) return;
        float cx = screenRect.left + stick.x * screenRect.width();
        float cy = screenRect.top + stick.y * screenRect.height();
        float alpha = leftJoyAlpha * (leftJoyHidden ? 0.24f : 1f);
        joystick.draw(canvas, cx, cy, stickRadiusPx(), 0xFF7BE6B0,
                draggingStick || resizingStick ? 1f : 0.88f * alpha,
                Loc.s(getContext(), "LEFT STICK"),
                selectedJoy == TouchTarget.LEFT_JOY
                        || draggingStick || resizingStick);
        if (editable) drawResizeHandle(canvas, cx, cy, stickRadiusPx());
    }

    private String localizedText(String value) {
        return value == null ? "" : Loc.s(getContext(), value);
    }

    private String comboText(TouchCombo combo) {
        if (combo == null) return "";
        return localizedText(TouchTarget.labelFor(combo.modifier)) + "+"
                + localizedText(TouchTarget.labelFor(combo.button));
    }

    private void drawResizeHandle(Canvas canvas, float cx, float cy, float r) {
        float hx = cx + r * 0.92f;
        float hy = cy + r * 0.92f;
        fill.setColor(0xFFFFFFFF);
        fill.setStyle(Paint.Style.FILL);
        canvas.drawCircle(hx, hy, Ui.dp(getContext(), 5), fill);
        ring.setColor(0xCC061015);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(Ui.dp(getContext(), 1.2f));
        canvas.drawCircle(hx, hy, Ui.dp(getContext(), 5), ring);
    }

    private static int withAlpha(int color, int alpha) {
        return (Math.max(0, Math.min(255, alpha)) << 24) | (color & 0x00FFFFFF);
    }

    private static boolean isDpad(int code) {
        return code == TouchTarget.DPAD_UP || code == TouchTarget.DPAD_DOWN
                || code == TouchTarget.DPAD_LEFT || code == TouchTarget.DPAD_RIGHT;
    }

    private TouchCombo hitCombo(float x, float y) {
        if (!comboEditable || !canEditLayout()) return null;
        for (int i = combos.size() - 1; i >= 0; i--) {
            TouchCombo c = combos.get(i);
            if (c.hidden && !canEditLayout()) continue;
            float radius = c.radius * screenRect.height();
            float cx = screenRect.left + c.x * screenRect.width();
            float cy = screenRect.top + c.y * screenRect.height();
            float reach = radius * 1.45f;
            if (Math.hypot(x - cx, y - cy) <= Math.max(Ui.dp(getContext(), 38), reach)) {
                return c;
            }
        }
        return null;
    }

    private TouchTarget findR3() {
        for (TouchTarget t : targets) {
            if (t.code == TouchTarget.R3_STICK) return t;
        }
        return null;
    }

    private TouchTarget hitTarget(float x, float y) {
        boolean editable = canEditLayout();
        TouchTarget r3 = findR3();
        if (r3 != null && (!r3.hidden || editable)
                && (!rightJoyHidden || editable)) {
            float radius = r3.radius * screenRect.height();
            float cx = screenRect.left + r3.x * screenRect.width();
            float cy = screenRect.top + r3.y * screenRect.height();
            float reach = radius * (editable ? 1.35f : 1.15f);
            if (Math.hypot(x - cx, y - cy) <= Math.max(Ui.dp(getContext(), 38), reach)) {
                return r3;
            }
        }
        for (int i = targets.size() - 1; i >= 0; i--) {
            TouchTarget t = targets.get(i);
            if (t.code == TouchTarget.R3_STICK) continue;
            if (stickEnabled && isDpad(t.code)) continue;
            if (buttonsHidden && !layoutEditing) continue;
            if (t.hidden && !editable) continue;
            float radius = t.radius * screenRect.height();
            float cx = screenRect.left + t.x * screenRect.width();
            float cy = screenRect.top + t.y * screenRect.height();
            float reach = radius * (editable ? 1.35f : 1.15f);
            if (Math.hypot(x - cx, y - cy) <= Math.max(Ui.dp(getContext(), 38), reach)) {
                return t;
            }
        }
        return null;
    }

    private void computeScreenRect() {
        if (overlayMode) {
            screenRect.set(0, 0, Math.max(1, getWidth()), Math.max(1, getHeight()));
            return;
        }
        float pad = Ui.dp(getContext(), 8);
        float availW = Math.max(1, getWidth() - pad * 2);
        float availH = Math.max(1, getHeight() - pad * 2);
        float w = availW;
        float h = w * 9f / 16f;
        if (h > availH) {
            h = availH;
            w = h * 16f / 9f;
        }
        float left = (getWidth() - w) / 2f;
        float top = (getHeight() - h) / 2f;
        screenRect.set(left, top, left + w, top + h);
    }

    private void snapshot(TouchTarget t, TouchCombo c) {
        cancelTarget = t == null ? null : t.copy();
        cancelCombo = c == null ? null : c.copy();
        cancelStick = null;
        cancelRight = null;
    }

    private void snapshotStick() {
        cancelTarget = null;
        cancelCombo = null;
        cancelStick = stick.copy();
        cancelRight = null;
    }

    private void snapshotRight() {
        cancelTarget = null;
        cancelCombo = null;
        cancelStick = null;
        cancelRight = right.zone.copy();
    }

    private void restoreSnapshot() {
        if (cancelTarget != null) {
            for (TouchTarget t : targets) {
                if (t.code == cancelTarget.code) {
                    t.x = cancelTarget.x;
                    t.y = cancelTarget.y;
                    t.radius = cancelTarget.radius;
                    break;
                }
            }
        }
        if (cancelCombo != null) {
            for (TouchCombo c : combos) {
                if (c.key().equals(cancelCombo.key())) {
                    c.x = cancelCombo.x;
                    c.y = cancelCombo.y;
                    c.radius = cancelCombo.radius;
                    break;
                }
            }
        }
        if (cancelStick != null) {
            stick.x = cancelStick.x;
            stick.y = cancelStick.y;
            stick.radius = cancelStick.radius;
        }
        if (cancelRight != null) {
            right.zone.x = cancelRight.x;
            right.zone.y = cancelRight.y;
            right.zone.radius = cancelRight.radius;
        }
    }

    private boolean stateChanged() {
        if (cancelTarget != null) {
            for (TouchTarget t : targets) {
                if (t.code == cancelTarget.code) {
                    return Math.abs(t.x - cancelTarget.x) > 0.0001f
                            || Math.abs(t.y - cancelTarget.y) > 0.0001f
                            || Math.abs(t.radius - cancelTarget.radius) > 0.0001f;
                }
            }
        }
        if (cancelCombo != null) {
            for (TouchCombo c : combos) {
                if (c.key().equals(cancelCombo.key())) {
                    return Math.abs(c.x - cancelCombo.x) > 0.0001f
                            || Math.abs(c.y - cancelCombo.y) > 0.0001f
                            || Math.abs(c.radius - cancelCombo.radius) > 0.0001f;
                }
            }
        }
        if (cancelStick != null) {
            return Math.abs(stick.x - cancelStick.x) > 0.0001f
                    || Math.abs(stick.y - cancelStick.y) > 0.0001f
                    || Math.abs(stick.radius - cancelStick.radius) > 0.0001f;
        }
        if (cancelRight != null) {
            return Math.abs(right.zone.x - cancelRight.x) > 0.0001f
                    || Math.abs(right.zone.y - cancelRight.y) > 0.0001f
                    || Math.abs(right.zone.radius - cancelRight.radius) > 0.0001f;
        }
        return false;
    }

    private boolean hasActiveDrag() {
        return dragged != null || resizing != null || draggedCombo != null
                || resizingCombo != null || draggingStick || draggingRight
                || resizingStick || resizingRight;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean editable = canEditLayout();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (screenRect.width() <= 0) computeScreenRect();
                if (buttonsHidden && !layoutEditing) return false;
                clearTransient();
                activePointerId = event.getPointerId(0);
                downX = event.getX();
                downY = event.getY();
                if (!editable) {
                    activePointerId = INVALID_POINTER;
                    return false;
                }
                // Visual top-down hit order: combos, then targets/R3, then right
                // stick, then left stick. Sticks no longer swallow buttons above.
                draggedCombo = hitCombo(downX, downY);
                if (draggedCombo != null) {
                    snapshot(null, draggedCombo);
                    selectedCombo = draggedCombo;
                    selectedJoy = -1;
                    selected = null;
                    if (listener != null) listener.onComboSelected(draggedCombo);
                    float ccx = screenRect.left + draggedCombo.x * screenRect.width();
                    float ccy = screenRect.top + draggedCombo.y * screenRect.height();
                    float cd = (float) Math.hypot(downX - ccx, downY - ccy);
                    if (cd > draggedCombo.radius * screenRect.height() * 0.72f) {
                        resizingCombo = draggedCombo;
                        draggedCombo = null;
                    }
                    beginDrag();
                    return true;
                }
                dragged = hitTarget(downX, downY);
                if (dragged != null) {
                    snapshot(dragged, null);
                    selected = dragged;
                    selectedJoy = -1;
                    selectedCombo = null;
                    if (listener != null) listener.onTargetSelected(dragged);
                    float rcx = screenRect.left + dragged.x * screenRect.width();
                    float rcy = screenRect.top + dragged.y * screenRect.height();
                    float dp = (float) Math.hypot(downX - rcx, downY - rcy);
                    float rr = (dragged.code == TouchTarget.R3_STICK
                            ? dragged.radius : dragged.radius) * screenRect.height();
                    if (dp > rr * 0.72f) {
                        resizing = dragged;
                        dragged = null;
                    }
                    beginDrag();
                    return true;
                }
                if (right.usesTouchZone() && right.mode != RightStick.MOUSE
                        && (!rightJoyHidden || layoutEditing)) {
                    float rcx = screenRect.left + right.zone.x * screenRect.width();
                    float rcy = screenRect.top + right.zone.y * screenRect.height();
                    float rd = (float) Math.hypot(downX - rcx, downY - rcy);
                    float rr = rightRadiusPx();
                    if (rd <= Math.max(Ui.dp(getContext(), 46), rr * 1.35f)) {
                        snapshotRight();
                        selectedJoy = TouchTarget.RIGHT_JOY;
                        selectedCombo = null;
                        selected = null;
                        if (listener != null) listener.onJoystickSelected(TouchTarget.RIGHT_JOY);
                        if (rd > rr * 0.64f) resizingRight = true;
                        else draggingRight = true;
                        beginDrag();
                        return true;
                    }
                }
                if (stickEnabled && (!leftJoyHidden || layoutEditing)) {
                    float cx = screenRect.left + stick.x * screenRect.width();
                    float cy = screenRect.top + stick.y * screenRect.height();
                    float dist = (float) Math.hypot(downX - cx, downY - cy);
                    float stickReach = stickRadiusPx() * 1.35f;
                    if (dist <= Math.max(Ui.dp(getContext(), 46), stickReach)) {
                        snapshotStick();
                        selectedJoy = TouchTarget.LEFT_JOY;
                        selectedCombo = null;
                        selected = null;
                        if (listener != null) listener.onJoystickSelected(TouchTarget.LEFT_JOY);
                        if (dist > stickRadiusPx() * 0.64f) resizingStick = true;
                        else draggingStick = true;
                        beginDrag();
                        return true;
                    }
                }
                activePointerId = INVALID_POINTER;
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                return activePointerId != INVALID_POINTER;
            case MotionEvent.ACTION_MOVE: {
                if (activePointerId == INVALID_POINTER) return false;
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) return true;
                float x = event.getX(index);
                float y = event.getY(index);
                if (resizingStick) {
                    float cx = screenRect.left + stick.x * screenRect.width();
                    float cy = screenRect.top + stick.y * screenRect.height();
                    float r = (float) Math.hypot(x - cx, y - cy)
                            / Math.max(1f, screenRect.height());
                    stick.radius = TouchStick.clampRadius(r);
                    invalidate();
                    return true;
                }
                if (resizingRight) {
                    float cx = screenRect.left + right.zone.x * screenRect.width();
                    float cy = screenRect.top + right.zone.y * screenRect.height();
                    float r = (float) Math.hypot(x - cx, y - cy)
                            / Math.max(1f, screenRect.height());
                    right.zone.radius = TouchStick.clampRadius(r);
                    invalidate();
                    return true;
                }
                if (resizingCombo != null) {
                    float cx = screenRect.left + resizingCombo.x * screenRect.width();
                    float cy = screenRect.top + resizingCombo.y * screenRect.height();
                    float r = (float) Math.hypot(x - cx, y - cy)
                            / Math.max(1f, screenRect.height());
                    resizingCombo.radius = TouchCombo.clampRadius(r);
                    invalidate();
                    return true;
                }
                if (draggingStick) {
                    stick.set((x - screenRect.left) / screenRect.width(),
                            (y - screenRect.top) / screenRect.height());
                    invalidate();
                    return true;
                }
                if (draggingRight) {
                    right.zone.set((x - screenRect.left) / screenRect.width(),
                            (y - screenRect.top) / screenRect.height());
                    invalidate();
                    return true;
                }
                if (resizing != null) {
                    float cx = screenRect.left + resizing.x * screenRect.width();
                    float cy = screenRect.top + resizing.y * screenRect.height();
                    float radius = (float) Math.hypot(x - cx, y - cy)
                            / Math.max(1f, screenRect.height());
                    resizing.radius = TouchTarget.clampRadius(radius, resizing.code);
                    invalidate();
                    return true;
                }
                if (draggedCombo != null) {
                    draggedCombo.x = Math.max(0.02f, Math.min(0.98f,
                            (x - screenRect.left) / screenRect.width()));
                    draggedCombo.y = Math.max(0.02f, Math.min(0.98f,
                            (y - screenRect.top) / screenRect.height()));
                    invalidate();
                    return true;
                }
                if (dragged != null) {
                    dragged.set((x - screenRect.left) / screenRect.width(),
                            (y - screenRect.top) / screenRect.height());
                    invalidate();
                    return true;
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                int pointerIndex = event.getActionIndex();
                int pointerId = event.getPointerId(pointerIndex);
                if (pointerId != activePointerId) return true;
                return finishGesture(event.getX(pointerIndex), event.getY(pointerIndex), false);
            }
            case MotionEvent.ACTION_UP: {
                if (activePointerId == INVALID_POINTER) return false;
                int index = event.findPointerIndex(activePointerId);
                float x = index >= 0 ? event.getX(index) : event.getX();
                float y = index >= 0 ? event.getY(index) : event.getY();
                return finishGesture(x, y, false);
            }
            case MotionEvent.ACTION_CANCEL:
                if (activePointerId != INVALID_POINTER) {
                    restoreSnapshot();
                    boolean had = hasActiveDrag();
                    clearTransient();
                    invalidate();
                    return had;
                }
                return false;
        }
        return super.onTouchEvent(event);
    }

    private void beginDrag() {
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        Haptics.tick(this);
        invalidate();
    }

    private boolean finishGesture(float x, float y, boolean cancel) {
        if (cancel) {
            restoreSnapshot();
        }
        boolean moved = Math.abs(x - downX) > Ui.dp(getContext(), 2)
                || Math.abs(y - downY) > Ui.dp(getContext(), 2);
        boolean changed = stateChanged();
        boolean had = hasActiveDrag();
        clearTransient();
        invalidate();
        if (!cancel && (moved || changed) && had && listener != null) {
            Haptics.click(this);
            listener.onLayoutMoved(true);
        }
        return true;
    }
}
