package com.ben.pavo;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;

import java.util.WeakHashMap;

/** Selectable icon silhouettes, applied to icons when they are drawn on home and in the drawer. */
final class IconShape {
    static final int ROUNDED = 0;
    static final int SQUIRCLE = 1;
    static final int CIRCLE = 2;
    static final int TEARDROP = 3;
    static final int HEXAGON = 4;
    static final int OCTAGON = 5;
    static final int COUNT = 6;

    private static final String[] NAMES = {
            "Rounded", "Squircle", "Circle", "Teardrop", "Hexagon", "Octagon"};

    private static final WeakHashMap<Bitmap, Bitmap> cache = new WeakHashMap<>();
    private static int cacheShape = -1;
    /** Last known shape, kept in sync by Prefs so views need no preference lookup. */
    static volatile int current = 0;

    private IconShape() {
    }

    static String name(int shape) {
        return NAMES[Math.max(0, Math.min(COUNT - 1, shape))];
    }

    /** The silhouette inside a size x size box. */
    static Path path(int shape, float size) {
        Path p = new Path();
        float s = size;
        switch (shape) {
            case SQUIRCLE: {
                // Superellipse |x|^2.5 + |y|^2.5 = 1: rounder than the default rounded square.
                int steps = 96;
                for (int i = 0; i <= steps; i++) {
                    double t = i * 2 * Math.PI / steps;
                    double ct = Math.cos(t);
                    double st = Math.sin(t);
                    float x = (float) (s / 2 + s / 2 * Math.signum(ct) * Math.pow(Math.abs(ct), 0.8));
                    float y = (float) (s / 2 + s / 2 * Math.signum(st) * Math.pow(Math.abs(st), 0.8));
                    if (i == 0) p.moveTo(x, y);
                    else p.lineTo(x, y);
                }
                p.close();
                break;
            }
            case CIRCLE:
                p.addCircle(s / 2, s / 2, s / 2, Path.Direction.CW);
                break;
            case TEARDROP: {
                float big = s * 0.5f;
                float small = s * 0.12f;
                p.addRoundRect(new RectF(0, 0, s, s),
                        new float[]{big, big, big, big, big, big, small, small},
                        Path.Direction.CW);
                break;
            }
            case HEXAGON: {
                float cx = s / 2;
                float cy = s / 2;
                float r = s / 2;
                for (int i = 0; i < 6; i++) {
                    double a = Math.toRadians(-90 + i * 60);
                    float x = cx + (float) Math.cos(a) * r;
                    float y = cy + (float) Math.sin(a) * r;
                    if (i == 0) p.moveTo(x, y);
                    else p.lineTo(x, y);
                }
                p.close();
                break;
            }
            case OCTAGON: {
                float c = s * 0.29f;
                p.moveTo(c, 0);
                p.lineTo(s - c, 0);
                p.lineTo(s, c);
                p.lineTo(s, s - c);
                p.lineTo(s - c, s);
                p.lineTo(c, s);
                p.lineTo(0, s - c);
                p.lineTo(0, c);
                p.close();
                break;
            }
            default: {
                float r = s * 0.225f;
                p.addRoundRect(new RectF(0, 0, s, s), r, r, Path.Direction.CW);
            }
        }
        return p;
    }

    /** Re-masks an icon bitmap to the chosen shape. The default shape returns it untouched. */
    static synchronized Bitmap apply(Bitmap src, int shape) {
        if (src == null || src.isRecycled() || shape <= ROUNDED || shape >= COUNT) return src;
        if (cacheShape != shape) {
            cache.clear();
            cacheShape = shape;
        }
        Bitmap hit = cache.get(src);
        if (hit != null && !hit.isRecycled()) return hit;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint mask = new Paint(Paint.ANTI_ALIAS_FLAG);
        c.save();
        c.scale(w / 100f, h / 100f);
        c.drawPath(path(shape, 100f), mask);
        c.restore();
        mask.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        mask.setFilterBitmap(true);
        c.drawBitmap(src, 0, 0, mask);
        cache.put(src, out);
        return out;
    }
}
