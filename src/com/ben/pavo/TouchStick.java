package com.ben.pavo;

import java.util.Locale;

/** Optional analog touch-stick region for games that need free movement. */
final class TouchStick {
    static final float MIN_RADIUS = 0.06f;
    static final float MAX_RADIUS = 0.24f;
    static final float DEFAULT_RADIUS = 0.16f;
    static final float MIN_POS = 0.04f;
    static final float MAX_POS = 0.96f;

    float x;
    float y;
    float radius;

    TouchStick(float x, float y, float radius) {
        this.x = clampPos(x);
        this.y = clampPos(y);
        this.radius = clampRadius(radius);
    }

    TouchStick copy() {
        return new TouchStick(x, y, radius);
    }

    void set(float nx, float ny) {
        x = clampPos(nx);
        y = clampPos(ny);
    }

    String encode() {
        return String.format(Locale.US, "%.4f:%.4f:%.4f",
                clampPos(x), clampPos(y), clampRadius(radius));
    }

    static TouchStick decode(String raw) {
        if (raw != null) {
            String[] f = raw.split(":");
            if (f.length == 3) {
                try {
                    float x = Float.parseFloat(f[0]);
                    float y = Float.parseFloat(f[1]);
                    float r = Float.parseFloat(f[2]);
                    if (Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(r)) {
                        return new TouchStick(x, y, r);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return defaults();
    }

    static TouchStick defaults() {
        return new TouchStick(0.18f, 0.62f, DEFAULT_RADIUS);
    }

    static float clampPos(float v) {
        if (!Float.isFinite(v)) return 0.5f;
        return Math.max(MIN_POS, Math.min(MAX_POS, v));
    }

    static float clampRadius(float v) {
        if (!Float.isFinite(v)) return DEFAULT_RADIUS;
        return Math.max(MIN_RADIUS, Math.min(MAX_RADIUS, v));
    }
}
