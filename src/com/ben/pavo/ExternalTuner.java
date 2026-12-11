package com.ben.pavo;

import android.content.Context;
import android.provider.Settings;

/**
 * Another app tuning a game it runs (the Winlator fork, com.ludashi.benchmark) says which parts
 * it is tuning in a global setting, "clocks,fan,seconds". While it holds a part, Pavo's loops
 * leave that part alone and take it back as soon as the claim goes. A claim not renewed for
 * {@link #STALE_S} seconds counts as gone, so a killed app never leaves Pavo paused.
 */
final class ExternalTuner {
    static final String SETTING = "perf_owner_ludashi";
    private static final long STALE_S = 30L;

    private ExternalTuner() {}

    static boolean ownsClocks(Context context) {
        return claim(context, 0);
    }

    static boolean ownsFan(Context context) {
        return claim(context, 1);
    }

    private static boolean claim(Context context, int part) {
        if (context == null) return false;
        String v;
        try {
            v = Settings.Global.getString(context.getContentResolver(), SETTING);
        } catch (Throwable ignored) {
            return false;
        }
        if (v == null) return false;
        String[] f = v.trim().split(",");
        if (f.length < 3) return false;
        try {
            long at = Long.parseLong(f[2].trim());
            if (Math.abs(System.currentTimeMillis() / 1000L - at) > STALE_S) return false;
        } catch (NumberFormatException e) {
            return false;
        }
        return "1".equals(f[part].trim());
    }
}
