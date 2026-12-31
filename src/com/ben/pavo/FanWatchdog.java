package com.ben.pavo;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Hands the fan back to the firmware if every Pavo fan loop dies.
 *
 * <p>A loop that writes the duty directly cancels the vendor's own curve, so if
 * the process is killed the blower stays at whatever duty was written last.
 * While a loop is active a small root script (assets/pavo-fan-watchdog.sh)
 * watches a heartbeat file that the loop updates each tick, and restores the
 * firmware curve when it goes stale.</p>
 */
final class FanWatchdog {
    private static final String SCRIPT = "pavo-fan-watchdog.sh";
    private static final String ARMED = "pavo-fan-armed";
    private static final String BEAT = "pavo-fan-heartbeat";
    /** Seconds without a heartbeat before the fan is handed back. */
    static final int STALE_SEC = 20;

    private static long lastBeatMs;
    private static long lastArmAttemptMs;
    private static int armGeneration;
    private static int inFlightGeneration;
    private static boolean armInFlight;
    private static volatile boolean armed;

    private FanWatchdog() {}

    /** Start watching. Safe to call repeatedly; retries until PServer is ready. */
    static void arm(final Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final int generation;
        synchronized (FanWatchdog.class) {
            long now = SystemClock.uptimeMillis();
            if (armInFlight && now - lastArmAttemptMs < 5000L) return;
            if (armed && now - lastArmAttemptMs < 5000L) return;
            if (now - lastArmAttemptMs < 1000L) return;
            lastArmAttemptMs = now;
            generation = ++armGeneration;
            inFlightGeneration = generation;
            armInFlight = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                File script = null;
                boolean launched = false;
                try {
                    synchronized (FanWatchdog.class) {
                        if (generation != armGeneration) return;
                    }
                    if (!FanControl.hasFan(app)) return;
                    File cache = app.getCacheDir();
                    if (cache == null) return;
                    cleanupOldScripts(cache);
                    if (!PServer.available()) return;
                    // Make sure the context-aware profile probe has run before
                    // reading the fan directory; a null-context early call can
                    // race ahead of the launcher and miss hwmon.
                    DeviceProfile.get(app);
                    String fanDir = PerfTuner.fanDirPath();
                    if (fanDir.isEmpty()) return;
                    script = File.createTempFile("pavo-fan-watchdog-", ".sh", cache);
                    copyScript(app.getAssets(), script);
                    heartbeat(cache);
                    synchronized (FanWatchdog.class) {
                        if (generation != armGeneration) return;
                        touch(new File(cache, ARMED));
                    }
                    Prefs prefs = new Prefs(app);
                    String launch = "cd " + shellQuote(cache.getAbsolutePath())
                            + "; nohup sh " + shellQuote(script.getAbsolutePath())
                            + " " + shellQuote(cache.getAbsolutePath()) + " " + STALE_SEC
                            + " " + shellQuote(fanDir)
                            + " " + prefs.fanHwmonOrigEnable()
                            + " " + prefs.fanHwmonOrigPwm()
                            + " </dev/null >/dev/null 2>&1 &";
                    // Longer than PServer's raw 255-byte command limit: run it
                    // through a private script so paths/args are never truncated.
                    PServer.exec(launch, 3000L);
                    launched = !PServer.lastExecTimedOut() && !PServer.lastExecFailed();
                    synchronized (FanWatchdog.class) {
                        if (generation == armGeneration && launched) armed = true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (script != null && script.exists() && !launched) {
                        synchronized (FanWatchdog.class) {
                            if (generation != armGeneration || !launched) script.delete();
                        }
                    }
                    synchronized (FanWatchdog.class) {
                        if (inFlightGeneration == generation) armInFlight = false;
                    }
                }
            }
        }, "PavoFanWatchdogArm").start();
    }

    /** Called by a fan loop on every tick. Cheap: at most one file touch a second. */
    static void beat(Context context) {
        if (context == null) return;
        long nowWall = System.currentTimeMillis();
        if (nowWall - lastBeatMs < 500L) return;
        lastBeatMs = nowWall;
        try {
            File cache = context.getApplicationContext().getCacheDir();
            if (cache == null) return;
            heartbeat(cache);
            if (!armed || !new File(cache, ARMED).exists()) {
                synchronized (FanWatchdog.class) {
                    armed = false;
                }
                arm(context);
            }
        } catch (Throwable ignored) {
        }
    }

    /** The loop stopped on purpose; the script exits on its next check. */
    static void disarm(Context context) {
        if (context == null) return;
        synchronized (FanWatchdog.class) {
            armGeneration++;
            armed = false;
            armInFlight = false;
            lastArmAttemptMs = 0L;
        }
        try {
            File cache = context.getApplicationContext().getCacheDir();
            if (cache != null) new File(cache, ARMED).delete();
        } catch (Throwable ignored) {
        }
    }

    private static void heartbeat(File cache) throws Exception {
        File beat = new File(cache, BEAT);
        if (!beat.exists()) beat.createNewFile();
        long sec = System.currentTimeMillis() / 1000L;
        try (FileOutputStream out = new FileOutputStream(beat)) {
            out.write(Long.toString(sec).getBytes("UTF-8"));
        }
        beat.setLastModified(System.currentTimeMillis());
    }

    private static void cleanupOldScripts(File cache) {
        try {
            File[] files = cache.listFiles();
            if (files == null) return;
            long cutoff = System.currentTimeMillis() - 60_000L;
            for (File f : files) {
                String name = f.getName();
                if (name.startsWith("pavo-fan-watchdog-") && name.endsWith(".sh")
                        && f.lastModified() < cutoff) {
                    f.delete();
                }
            }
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
