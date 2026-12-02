package com.ben.pavo;

import android.content.Context;
import android.util.Log;

import java.util.Locale;

/**
 * Auto TDP in shadow mode: runs {@link AutoTdpController} against the real FPS,
 * temperatures and utilisation while a game is in front, and logs what it would
 * do. It never writes a cap.
 *
 * <p>What this can and cannot tell us: the device keeps its real caps, so the
 * measured FPS does not react to the controller's virtual trims. The log shows
 * how stable and valid the FPS reading is, how much headroom the game has and
 * which rules would fire. It cannot show how the game responds to lower caps
 * (that is what the live phase is for). Read it with
 * {@code adb logcat -s PavoAutoTdp}.</p>
 */
final class AutoTdpShadow {
    private static final String TAG = "PavoAutoTdp";
    private static final Object LOCK = new Object();

    private static Thread thread;
    private static volatile boolean running;

    private AutoTdpShadow() {}

    static void start(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            if (thread != null && thread.isAlive()) return;
            final Context app = context.getApplicationContext();
            running = true;
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop(app);
                }
            }, "PavoAutoTdpShadow");
            thread.setDaemon(true);
            thread.start();
        }
    }

    static void stop() {
        synchronized (LOCK) {
            running = false;
            if (thread != null) thread.interrupt();
            thread = null;
        }
    }

    // State owned by the loop thread.
    private static PerfSampler ownSampler;
    private static AutoTdpController controller;
    private static String controllerPkg;
    private static int controllerTarget;
    private static PerfTuner.State state;
    private static long stateAt;
    private static final int[] ruleCounts = new int[AutoTdpController.Rule.values().length];
    private static int steps;
    private static int invalid;
    private static long fpsSum;
    private static int fpsMin;
    private static int fpsMax;
    private static int fpsN;

    private static void loop(Context app) {
        AutoTdpParams params = new AutoTdpParams();
        while (running) {
            try {
                Thread.sleep(params.stepMs);
            } catch (InterruptedException e) {
                return;
            }
            try {
                stepOnce(app, params);
            } catch (Throwable t) {
                Log.w(TAG, "shadow step failed", t);
            }
        }
    }

    private static void stepOnce(Context app, AutoTdpParams params) {
        Prefs prefs = new Prefs(app);
        if (!prefs.autoTdpShadow() || !prefs.tunerServicesEnabled()) {
            controller = null;
            return;
        }
        String pkg = foregroundGame(app);
        if (pkg == null) {
            if (controller != null) summary("left game");
            controller = null;
            return;
        }

        PerfStats stats = PerfStatsHub.latest(3500L);
        boolean fromOverlay = stats != null;
        if (stats != null && !PerfStatsHub.latestHasFps()) {
            Log.i(TAG, "pkg=" + pkg + " waiting: the overlay is sampling without fps "
                    + "(turn on its FPS meter or logging)");
            return;
        }
        if (stats == null) {
            if (ownSampler == null) ownSampler = new PerfSampler();
            stats = ownSampler.sample(app, true);
        }

        if (state == null || System.currentTimeMillis() - stateAt > 10_000L) {
            state = PerfTuner.readStateForHold(app);
            stateAt = System.currentTimeMillis();
        }
        PerfTuner.State st = state;
        if (st == null || st.efficiency == null || st.performance == null || st.gpu == null
                || st.efficiency.freqs.length == 0 || st.performance.freqs.length == 0
                || st.gpu.freqs.length == 0) {
            Log.i(TAG, "pkg=" + pkg + " no frequency tables yet");
            return;
        }

        int target = prefs.autoTdpTargetFps();
        int bias = prefs.autoTdpBias();
        if (controller == null || !pkg.equals(controllerPkg) || target != controllerTarget) {
            if (controller != null) summary("game changed");
            controller = new AutoTdpController(params, target, bias);
            TuneConfig cfg = new TuneStore(app).app(pkg);
            if (cfg == null) cfg = new TuneStore(app).global();
            if (cfg == null || cfg.p0Max <= 0 || cfg.p6Max <= 0 || cfg.gpuMax <= 0) {
                cfg = TuneConfig.fromState(st, PerfTuner.FAN_SMART, 50, 0, "CURRENT");
            }
            int[][] tables = {st.efficiency.freqs, st.performance.freqs, st.gpu.freqs};
            int[] ceiling = {
                    PerfTuner.closestIndex(st.efficiency.freqs, cfg.p0Max),
                    PerfTuner.closestIndex(st.performance.freqs, cfg.p6Max),
                    PerfTuner.closestIndex(st.gpu.freqs, cfg.gpuMax)};
            int[] min = {
                    PerfTuner.closestIndex(st.efficiency.freqs, cfg.p0Min),
                    PerfTuner.closestIndex(st.performance.freqs, cfg.p6Min),
                    PerfTuner.closestIndex(st.gpu.freqs, cfg.gpuMin)};
            controller.configure(tables, ceiling, min);
            controllerPkg = pkg;
            controllerTarget = target;
            resetCounters();
            Log.i(TAG, "start pkg=" + pkg + " target=" + target + " bias=" + bias
                    + " ceilings=" + ceiling[0] + "/" + ceiling[1] + "/" + ceiling[2]
                    + " floors=" + controller.floorOf(0) + "/" + controller.floorOf(1)
                    + "/" + controller.floorOf(2) + " source="
                    + (fromOverlay ? "overlay" : "own sampler"));
        }

        AutoTdpController.Inputs in = new AutoTdpController.Inputs();
        in.fps = stats.fps;
        in.fpsValid = stats.fpsValid;
        in.cpuTempC = stats.cpuTempC;
        in.gpuTempC = stats.gpuTempC;
        in.util[AutoTdpController.EFF] = clusterUsage(stats, st.efficiency.cpus, stats.cpuUsage);
        in.util[AutoTdpController.PERF] = clusterUsage(stats, st.performance.cpus, stats.cpuUsage);
        in.util[AutoTdpController.GPU] = stats.gpuUsage;

        int[] before = controller.caps();
        AutoTdpController.Decision d = controller.step(in);

        steps++;
        ruleCounts[d.rule.ordinal()]++;
        if (!in.fpsValid) {
            invalid++;
        } else {
            fpsSum += in.fps;
            fpsN++;
            fpsMin = fpsN == 1 ? in.fps : Math.min(fpsMin, in.fps);
            fpsMax = fpsN == 1 ? in.fps : Math.max(fpsMax, in.fps);
        }

        Log.i(TAG, String.format(Locale.US,
                "pkg=%s fps=%d%s cpu=%.0f gpu=%.0f util=%.0f/%.0f/%.0f power=%.1fW "
                        + "virt=%d/%d/%d->%d/%d/%d rule=%s",
                pkg, in.fps, in.fpsValid ? "" : "(invalid)", in.cpuTempC, in.gpuTempC,
                in.util[0], in.util[1], in.util[2], stats.powerW,
                before[0], before[1], before[2], d.index[0], d.index[1], d.index[2], d.rule));
        if (steps % 30 == 0) summary("periodic");
    }

    private static float clusterUsage(PerfStats s, int[] cpus, float fallback) {
        if (!s.coreStatsKnown || cpus == null || cpus.length == 0) return fallback;
        float sum = 0f;
        int n = 0;
        for (int c : cpus) {
            if (c >= 0 && c < s.coreUsage.length) {
                sum += s.coreUsage[c];
                n++;
            }
        }
        return n == 0 ? fallback : sum / n;
    }

    private static void resetCounters() {
        java.util.Arrays.fill(ruleCounts, 0);
        steps = 0;
        invalid = 0;
        fpsSum = 0;
        fpsN = 0;
        fpsMin = 0;
        fpsMax = 0;
    }

    private static void summary(String why) {
        if (steps == 0) return;
        StringBuilder rules = new StringBuilder();
        for (AutoTdpController.Rule r : AutoTdpController.Rule.values()) {
            int n = ruleCounts[r.ordinal()];
            if (n > 0) rules.append(r).append('=').append(n).append(' ');
        }
        Log.i(TAG, String.format(Locale.US,
                "summary(%s) pkg=%s steps=%d invalidFps=%d fps avg=%.1f min=%d max=%d rules: %s",
                why, controllerPkg, steps, invalid, fpsN == 0 ? 0f : fpsSum / (float) fpsN,
                fpsMin, fpsMax, rules.toString().trim()));
    }

    /** The foreground app if it is a candidate game; null on Pavo, the launcher and system UI. */
    private static String foregroundGame(Context app) {
        String pkg = PavoA11yService.foregroundPackage();
        if (pkg == null || pkg.isEmpty()) pkg = ForegroundApp.read(app);
        if (pkg == null || pkg.isEmpty()) return null;
        if (pkg.equals(app.getPackageName())) return null;
        if (pkg.equals("com.android.systemui") || pkg.equals("android")) return null;
        if (pkg.equals("com.odin.gameassistant") || pkg.equals("com.android.launcher3")
                || pkg.equals("com.odin.odinlauncher")) {
            return null;
        }
        return pkg;
    }
}
