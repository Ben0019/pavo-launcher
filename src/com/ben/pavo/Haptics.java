package com.ben.pavo;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.view.View;

/**
 * A small haptic vocabulary for the launcher. Each interaction has its own
 * envelope so a focus move, a page turn, a hold and a drop feel distinct.
 */
final class Haptics {
    private Haptics() {}

    private static final long[] TICK = {8};
    private static final float[] TICK_GAIN = {0.22f};

    private static final long[] HOVER = {5};
    private static final float[] HOVER_GAIN = {0.12f};

    private static final long[] KEY = {6, 7, 5};
    private static final float[] KEY_GAIN = {0.52f, 0f, 0.22f};

    private static final long[] CLICK = {11, 5, 7};
    private static final float[] CLICK_GAIN = {0.86f, 0f, 0.30f};

    private static final long[] LONG_PRESS = {15, 12, 24};
    private static final float[] LONG_PRESS_GAIN = {0.55f, 0f, 1.02f};

    private static final long[] PICKUP = {19, 8, 8};
    private static final float[] PICKUP_GAIN = {0.78f, 0f, 0.34f};

    private static final long[] DROP = {7, 5, 24};
    private static final float[] DROP_GAIN = {1.08f, 0f, 0.62f};

    private static final long[] LAUNCH = {7, 5, 18};
    private static final float[] LAUNCH_GAIN = {0.90f, 0f, 0.45f};

    private static final long[] PAGE = {5, 22, 5};
    private static final float[] PAGE_GAIN = {0.60f, 0f, 0.28f};

    private static final long[] EDGE = {6, 14, 5};
    private static final float[] EDGE_GAIN = {0.72f, 0f, 0.38f};

    private static final long[] OUTSIDE = {6, 4, 5};
    private static final float[] OUTSIDE_GAIN = {0.40f, 0f, 0.12f};

    private static final long[] GIGGLE = {8, 55, 8, 50, 7};
    private static final float[] GIGGLE_GAIN = {0.55f, 0f, 0.40f, 0f, 0.26f};

    private static final int G_TICK = 0;
    private static final int G_KEY = 1;
    private static final int G_CLICK = 2;
    private static final int G_PAGE = 3;
    private static final int G_EDGE = 4;
    private static final int G_HOVER = 5;
    private static final int G_OUTSIDE = 6;
    private static final int G_GIGGLE = 7;
    private static final int G_PREVIEW = 8;
    private static final long[] LAST = new long[9];
    private static final Object LOCK = new Object();
    private static long lastLongPressAt;

    private static volatile Context sAppContext;
    private static volatile Prefs sPrefs;

    private static Prefs prefs(Context c) {
        Context app;
        try {
            app = c.getApplicationContext();
        } catch (Throwable ignored) {
            app = null;
        }
        if (app == null) app = c;
        Prefs cached = sPrefs;
        if (cached != null && sAppContext == app) return cached;
        synchronized (LOCK) {
            if (sPrefs == null || sAppContext != app) {
                sAppContext = app;
                sPrefs = new Prefs(app);
            }
            return sPrefs;
        }
    }

    private static boolean systemHapticsEnabled(Context c) {
        try {
            return Settings.System.getInt(c.getContentResolver(),
                    Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static int effectiveStrength(Context c, Prefs prefs) {
        int strength = prefs.hapticsStrength();
        if (strength <= 0) return 0;
        try {
            int raw = Settings.System.getInt(c.getContentResolver(),
                    "haptic_feedback_intensity", -1);
            if (raw >= 0) {
                int level = Math.max(1, Math.min(3, raw));
                int systemStrength = level == 1 ? 35 : level == 2 ? 70 : 100;
                strength = Math.min(strength, systemStrength);
            }
        } catch (Throwable ignored) {
        }
        return Math.max(0, Math.min(100, strength));
    }

    private static boolean enabled(Context c, Prefs prefs) {
        return prefs.hapticsEnabled() && systemHapticsEnabled(c);
    }

    private static Vibrator vibrator(Context c) {
        Context app = c;
        try {
            Context a = c.getApplicationContext();
            if (a != null) app = a;
        } catch (Throwable ignored) {
        }
        try {
            VibratorManager manager = (VibratorManager) app.getSystemService(
                    Context.VIBRATOR_MANAGER_SERVICE);
            if (manager != null) {
                Vibrator v = manager.getDefaultVibrator();
                if (v != null && v.hasVibrator()) return v;
            }
        } catch (Throwable ignored) {
        }
        try {
            Vibrator v = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) return v;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void vibrate(Vibrator vibrator, VibrationEffect effect) {
        if (vibrator == null || effect == null) return;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(
                        VibrationAttributes.USAGE_TOUCH));
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            vibrator.vibrate(effect);
        } catch (Throwable ignored) {
        }
    }

    static void click(View v) {
        if (v != null) click(v.getContext());
    }

    static void click(Context c) {
        play(c, CLICK, CLICK_GAIN, G_CLICK, 42L);
    }

    static void key(View v) {
        if (v != null) key(v.getContext());
    }

    static void key(Context c) {
        play(c, KEY, KEY_GAIN, G_KEY, 30L);
    }

    static void tick(View v) {
        if (v == null) return;
        play(v.getContext(), TICK, TICK_GAIN, G_TICK, 22L);
    }

    static void hover(View v) {
        if (v == null) return;
        play(v.getContext(), HOVER, HOVER_GAIN, G_HOVER, 55L);
    }

    static void longPress(View v) {
        if (v != null) longPress(v.getContext());
    }

    static void longPress(Context c) {
        boolean played = play(c, LONG_PRESS, LONG_PRESS_GAIN, -1, 0L);
        if (played) {
            synchronized (LOCK) {
                lastLongPressAt = SystemClock.uptimeMillis();
            }
        }
    }

    static void pickup(View v) {
        if (v == null) return;
        // A lift that follows a hold is the same gesture; let the hold cue
        // finish instead of cutting it off with a second pattern.
        long last;
        synchronized (LOCK) {
            last = lastLongPressAt;
        }
        if (SystemClock.uptimeMillis() - last < 110L) return;
        play(v.getContext(), PICKUP, PICKUP_GAIN, -1, 0L);
    }

    static void drop(View v) {
        if (v != null) drop(v.getContext());
    }

    static void drop(Context c) {
        play(c, DROP, DROP_GAIN, -1, 0L);
    }

    static void launch(View v) {
        if (v != null) launch(v.getContext());
    }

    static void launch(Context c) {
        play(c, LAUNCH, LAUNCH_GAIN, -1, 0L);
    }

    static void page(View v) {
        if (v != null) play(v.getContext(), PAGE, PAGE_GAIN, G_PAGE, 55L);
    }

    static void edge(View v) {
        if (v != null) play(v.getContext(), EDGE, EDGE_GAIN, G_EDGE, 70L);
    }

    static void outside(View v) {
        if (v == null) return;
        play(v.getContext(), OUTSIDE, OUTSIDE_GAIN, G_OUTSIDE, 150L);
    }

    /**
     * Three soft pulses that mirror the card's left/right/left settle.
     */
    static void giggle(View v) {
        if (v == null) return;
        Context c = v.getContext();
        if (c == null) return;
        play(c, GIGGLE, GIGGLE_GAIN, G_GIGGLE, 140L);
    }

    /** Short preview pulse for the Haptics app; respects the same settings. */
    static boolean preview(Context c, long ms, float gain) {
        if (c == null || ms <= 0) return false;
        long[] timings = {ms};
        float[] gains = {Math.max(0.05f, Math.min(1f, gain))};
        return play(c, timings, gains, G_PREVIEW, 25L);
    }

    private static boolean play(Context c, long[] timings, float[] gains,
                                int group, long cooldownMs) {
        if (c == null || timings == null || gains == null || timings.length == 0) {
            return false;
        }
        Prefs p = prefs(c);
        if (!enabled(c, p)) return false;
        int strength = effectiveStrength(c, p);
        if (strength <= 0) return false;
        Vibrator vibrator = vibrator(c);
        if (vibrator == null) return false;

        long now = SystemClock.uptimeMillis();
        if (group >= 0 && cooldownMs > 0) {
            synchronized (LOCK) {
                if (group >= LAST.length) return false;
                if (now - LAST[group] < cooldownMs) return false;
                LAST[group] = now;
            }
        }

        try {
            float perceptual = 0.38f + 0.62f * (strength / 100f);
            VibrationEffect effect;
            if (vibrator.hasAmplitudeControl()) {
                int[] amplitudes = new int[timings.length];
                for (int i = 0; i < timings.length; i++) {
                    float gain = i < gains.length ? gains[i] : 0f;
                    amplitudes[i] = amp(gain, perceptual);
                }
                effect = VibrationEffect.createWaveform(timings, amplitudes, -1);
            } else {
                long[] scaled = scaleTimings(timings, perceptual);
                effect = VibrationEffect.createWaveform(scaled, -1);
            }
            vibrate(vibrator, effect);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long[] scaleTimings(long[] timings, float perceptual) {
        long[] out = new long[timings.length];
        float factor = 0.55f + 0.45f * perceptual;
        for (int i = 0; i < timings.length; i++) {
            long value = timings[i];
            if (value <= 0L) out[i] = 0L;
            else out[i] = Math.max(1L, Math.round(value * factor));
        }
        return out;
    }

    private static int amp(float gain, float perceptual) {
        if (gain <= 0f) return 0;
        return Math.max(1, Math.min(255,
                Math.round(255f * gain * perceptual)));
    }
}
