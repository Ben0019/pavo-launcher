package com.ben.pavo;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Hands the fan back to the firmware if every Pavo fan loop dies.
 *
 * <p>A loop that writes the duty directly cancels the vendor's own curve, so if
 * the process is killed the blower stays at whatever duty was written last.
 * While a loop is active a small root script (assets/pavo-fan-watchdog.sh)
 * watches a heartbeat file that the loop touches each tick, and restores the
 * firmware curve when it goes stale.</p>
 */
final class FanWatchdog {
    private static final String SCRIPT = "pavo-fan-watchdog.sh";
    private static final String ARMED = "pavo-fan-armed";
    private static final String BEAT = "pavo-fan-heartbeat";
    /** Seconds without a heartbeat before the fan is handed back. */
    static final int STALE_SEC = 20;

    private static long lastBeatMs;
    private static int armGeneration;

    private FanWatchdog() {}

    /** Start watching. Safe to call repeatedly. */
    static void arm(final Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final int generation;
        synchronized (FanWatchdog.class) {
            generation = ++armGeneration;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    synchronized (FanWatchdog.class) {
                        // A disarm (or newer arm) happened before this thread ran.
                        if (generation != armGeneration) return;
                    }
                    File cache = app.getCacheDir();
                    if (cache == null) return;
                    File script = File.createTempFile("pavo-fan-watchdog-", ".sh", cache);
                    copyScript(app.getAssets(), script);
                    touch(new File(cache, BEAT));
                    touch(new File(cache, ARMED));
                    synchronized (FanWatchdog.class) {
                        if (generation != armGeneration) return;
                    }
                    if (!PServer.available()) return;
                    // Make sure the context-aware profile probe has run before
                    // reading the fan directory; a null-context early call can
                    // race ahead of the launcher and miss hwmon.
                    DeviceProfile.get(app);
                    String fanDir = PerfTuner.fanDirPath();
                    PServer.run("cd " + shellQuote(cache.getAbsolutePath())
                            + "; nohup sh " + shellQuote(script.getAbsolutePath())
                            + " " + shellQuote(cache.getAbsolutePath()) + " " + STALE_SEC
                            + (fanDir.isEmpty() ? "" : " " + shellQuote(fanDir))
                            + " </dev/null >/dev/null 2>&1 &");
                } catch (Throwable ignored) {
                }
            }
        }, "PavoFanWatchdogArm").start();
    }

    /** Called by a fan loop on every tick. Cheap: at most one file touch a second. */
    static void beat(Context context) {
        if (context == null) return;
        long now = System.currentTimeMillis();
        if (now - lastBeatMs < 1000L) return;
        lastBeatMs = now;
        try {
            File cache = context.getApplicationContext().getCacheDir();
            if (cache != null) touch(new File(cache, BEAT));
        } catch (Throwable ignored) {
        }
    }

    /** The loop stopped on purpose; the script exits on its next check. */
    static void disarm(Context context) {
        if (context == null) return;
        synchronized (FanWatchdog.class) {
            armGeneration++;
        }
        try {
            File cache = context.getApplicationContext().getCacheDir();
            if (cache != null) new File(cache, ARMED).delete();
        } catch (Throwable ignored) {
        }
    }

    private static void touch(File f) throws Exception {
        if (!f.exists()) f.createNewFile();
        f.setLastModified(System.currentTimeMillis());
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void copyScript(AssetManager assets, File out) throws Exception {
        try (InputStream in = assets.open(SCRIPT);
             FileOutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        out.setReadable(true, false);
    }
}
