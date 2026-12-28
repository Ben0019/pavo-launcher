package com.ben.pavo;

import android.content.Context;
import android.provider.Settings;

import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Another app tuning a game it runs (the Winlator fork, com.ludashi.benchmark) or the
 * odin3-tuning service says which parts another owner holds in a global setting,
 * "clocks,fan,seconds". While either holds a part, Pavo's loops leave that part alone and
 * take it back as soon as both claims go. A claim not renewed for {@link #STALE_S} seconds
 * counts as gone, so a killed app never leaves Pavo paused.
 */
final class ExternalTuner {
    /** Winplay's active game claim (Stock claims parts to hand them to the system). */
    static final String SETTING = "perf_owner_ludashi";
    /** odin3-tuning's claim for parts the system owns (Pavo Stock or Winplay Stock). */
    static final String ODIN3_SETTING = "perf_owner_odin3";
    private static final long STALE_S = 30L;

    private ExternalTuner() {}

    static boolean ownsClocks(Context context) {
        int owner = ownerFile(context, "clocks");
        if (owner >= 0) return owner != 0; // 0 = Pavo, 1 = system/other tuner
        return claim(context, 0);
    }

    static boolean ownsFan(Context context) {
        int owner = ownerFile(context, "fan");
        if (owner >= 0) return owner != 0;
        return claim(context, 1);
    }

    /**
     * Reads the built-in kernel controller's /dev/odin3-owner heartbeat:
     * "clocks=pavo|system|winplay fan=pavo|system|winplay epoch=<unix>".
     * Returns 0 when Pavo owns that part, 1 when another owner holds it, or
     * -1 when the file is absent/stale (fall back to the legacy settings claims).
     */
    private static int ownerFile(Context context, String part) {
        if (context == null) return -1;
        try (FileInputStream in = new FileInputStream("/dev/odin3-owner")) {
            byte[] data = new byte[256];
            int n = in.read(data);
            if (n <= 0) return -1;
            String text = new String(data, 0, n, StandardCharsets.UTF_8);
            String[] words = text.trim().split("\\s+");
            String value = null;
            long epoch = 0;
            for (String w : words) {
                if (w.startsWith(part + "=")) value = w.substring(part.length() + 1);
                else if (w.startsWith("epoch=")) {
                    try { epoch = Long.parseLong(w.substring(6)); } catch (Throwable ignored) {}
                }
            }
            if (value == null || epoch <= 0) return -1;
            long now = System.currentTimeMillis() / 1000L;
            if (Math.abs(now - epoch) > 15L) return -1;
            return "pavo".equals(value) ? 0 : 1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean claim(Context context, int part) {
        return claimSetting(context, SETTING, part)
                || claimSetting(context, ODIN3_SETTING, part);
    }

    private static boolean claimSetting(Context context, String setting, int part) {
        if (context == null) return false;
        String v;
        try {
            v = Settings.Global.getString(context.getContentResolver(), setting);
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
