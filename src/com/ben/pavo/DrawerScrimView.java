package com.ben.pavo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * Dims everything except the drawer card. Keeping the scrim out of the card is
 * important for clear glass: the card samples the live blurred backdrop, and a
 * dark scrim underneath would tint it a second time.
 */
final class DrawerScrimView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Path hole = new Path();
    private final Matrix matrix = new Matrix();
    private final OnLayoutChangeListener layoutListener =
            new OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                           int oldLeft, int oldTop, int oldRight, int oldBottom) {
                    invalidate();
                }
            };
    private View card;
    private boolean listenerAttached;
    private float radiusPx;

    DrawerScrimView(Context c, int color, float radiusPx) {
        super(c);
        paint.setColor(color);
        this.radiusPx = Math.max(0f, radiusPx);
        setWillNotDraw(false);
    }

    void setCard(View card) {
        if (this.card == card) {
            invalidate();
            return;
        }
        detachListener();
        this.card = card;
        if (isAttachedToWindow()) attachListener();
        invalidate();
    }

    void setCutoutRadius(float radiusPx) {
        this.radiusPx = Math.max(0f, radiusPx);
        invalidate();
    }

    private void attachListener() {
        if (card != null && !listenerAttached) {
            card.addOnLayoutChangeListener(layoutListener);
            listenerAttached = true;
        }
    }

    private void detachListener() {
        if (card != null && listenerAttached) {
            card.removeOnLayoutChangeListener(layoutListener);
            listenerAttached = false;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attachListener();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        detachListener();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        // A fully transparent scrim still receives outside taps, but there is
        // no reason to build a clipped path and issue a no-op draw every frame.
        if ((paint.getColor() >>> 24) == 0) return;

        path.reset();
        hole.reset();
        path.setFillType(Path.FillType.EVEN_ODD);
        path.addRect(0, 0, w, h, Path.Direction.CW);
        View target = card;
        if (target != null && target.getVisibility() == View.VISIBLE) {
            float sx = Math.max(0.01f, target.getScaleX());
            float sy = Math.max(0.01f, target.getScaleY());
            float cx = target.getX() + target.getWidth() / 2f;
            float cy = target.getY() + target.getHeight() / 2f;
            float hw = target.getWidth() * sx / 2f;
            float hh = target.getHeight() * sy / 2f;
            float l = cx - hw;
            float t = cy - hh;
            float r = cx + hw;
            float b = cy + hh;
            if (r > l && b > t) {
                float rp = radiusPx * Math.min(sx, sy);
                hole.addRoundRect(l, t, r, b, rp, rp, Path.Direction.CW);
                float rotation = target.getRotation();
                if (rotation != 0f) {
                    matrix.reset();
                    matrix.setRotate(rotation, cx, cy);
                    hole.transform(matrix);
                }
                path.addPath(hole);
            }
        }
        canvas.drawPath(path, paint);
    }
}
