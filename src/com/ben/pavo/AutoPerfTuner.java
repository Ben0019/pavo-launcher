package com.ben.pavo;

import java.util.Arrays;

/**
 * System-wide Adaptive Engine v15 (ported from Odin 3 kernel {@code odin3_ctl.c}).
 *
 * <p>Designed specifically for global Android use (UI, static standby, sleep,
 * games, emulators, benchmarks):
 * <ul>
 * <li><b>Pure hardware telemetry:</b> detects active rendering from live display
 *     FPS + real GPU/CPU load, auto-tracks 30/40/60/90/120 FPS targets, drops to
 *     ultra-lean static-screen standby after 2 s of {@code fps < 5}, and parks
 *     clocks + fan on screen-off pocket sleep.</li>
 * <li><b>Smooth 1-OPP thermal equilibrium:</b> trims 1 OPP every 1.0–1.8 s
 *     (GPU min → GPU → Perf → Eff) instead of discrete cliffs, eliminating
 *     thermal sawtooth oscillation.</li>
 * <li><b>Cap-saturated boosting + marginal-FPS rollback:</b> only boosts rails
 *     running at {@code >= 90%} of their ceiling; above efficiency knees, probes
 *     for 1.5 s and rolls back any step that fails to gain {@code >= +1.5 FPS}.</li>
 * <li><b>Unloaded &amp; GPU-bound rail trim:</b> trims idle GPU min and excess
 *     efficiency clocks even during an FPS miss.</li>
 * <li><b>Quiet SM8750-aware fan controller:</b> anchored on smoothed SoC package
 *     temperature (5-sample median + asymmetric IIR), slope pre-cooling, charging
 *     battery cushion, dwell/deadband/reversal guards, and fast cooldown to 0%.</li>
 * </ul>
 *
 * <p>Pure JVM logic: no Android calls, so the state machine is unit-tested.
 */
final class AutoPerfTuner {
    static final float DEFAULT_TDP_BUDGET = 52f;

    // Fan curves for Silent, Auto (v15 quiet curve), and Cool bias modes.
    static final String AUTO_FAN_CURVE_SILENT =
            "30:0,60:0,68:0,72:4,76:10,80:18,84:28,88:42,92:60,96:80,100:100";
    static final String AUTO_FAN_CURVE =
            "30:0,60:0,66:0,68:3,70:6,72:10,75:16,78:24,80:32,82:42,"
                    + "84:54,86:68,88:84,90:100,95:100,100:100";
    static final String AUTO_FAN_CURVE_COOL =
            "30:0,55:0,60:4,65:10,70:20,75:34,80:52,85:74,90:95,95:100,100:100";

    static final String FAN_BIAS_SILENT = "silent";
    static final String FAN_BIAS_AUTO = "auto";
    static final String FAN_BIAS_COOL = "cool";
    static final String[] FAN_BIAS_IDS = {
            FAN_BIAS_SILENT, FAN_BIAS_AUTO, FAN_BIAS_COOL
    };

    // v15 fan policy constants (temps in 0.1 C, duty in 0.1% permille 0..1000).
    private static final int FAN_MIN_ON_MS = 5000;
    private static final int FAN_MIN_OFF_MS = 5000;
    private static final int FAN_MIN_DWELL_MS = 8000;
    private static final int FAN_REV_GUARD_MS = 20000;
    private static final int FAN_COOL_GUARD_MS = 4000;
    private static final int FAN_DEADBAND_TEMP = 25;   // 2.5 C
    private static final int FAN_DEADBAND_DUTY = 30;   // 3.0%
    private static final int FAN_RISE_TENTHS_S = 25;   // 2.5%/s
    private static final int FAN_HARD_RISE_TENTHS_S = 40;
    private static final int FAN_FALL_TENTHS_S = 25;   // 2.5%/s
    private static final int FAN_COOL_FALL_TENTHS_S = 50; // 5.0%/s fast cooldown
    private static final int FAN_FAST_RISE_TENTHS_S = 320;
    private static final int[] FAN_ATK_MS = { 1500, 4000, 7000, 14000 };
    private static final int[] FAN_REL_MS = { 3000, 7000, 12000, 22000 };

    static String normalizeFanBias(String bias) {
        return FAN_BIAS_SILENT.equals(bias) || FAN_BIAS_COOL.equals(bias)
                ? bias : FAN_BIAS_AUTO;
    }

    static String fanCurveForBias(String bias) {
        if (FAN_BIAS_SILENT.equals(bias)) return AUTO_FAN_CURVE_SILENT;
        if (FAN_BIAS_COOL.equals(bias)) return AUTO_FAN_CURVE_COOL;
        return AUTO_FAN_CURVE;
    }

    /** Device OPP tables and GPU steps, adapted once when Auto starts. */
    static final class Cluster {
        String path = "";
        int[] freqs = new int[0];
    }

    static final class Tables {
        Cluster eff;
        Cluster perf;
        int[] gpuFreqs = new int[0];

        boolean hasClocks() {
            return eff != null && eff.freqs != null && eff.freqs.length > 0;
        }
    }

    /** One live reading: frequencies in kHz (CPU) / Hz (GPU), temperatures in C. */
    static final class Sample {
        int effCur, perfCur, gpuCur;
        float cpuPkgTemp, cpuTemp, cpuMaxTemp, gpuTemp;
        int fanDuty = -1;
        int fanPeriod = 0;

        int fanPercent() {
            if (fanDuty < 0 || fanPeriod <= 0) return -1;
            return Math.max(0, Math.min(100, Math.round(fanDuty * 100f / fanPeriod)));
        }
    }

    /** Per-tick measurements supplied by the service. */
    static final class Input {
        public int liveFps;
        public int liveFpsDeci;
        public int low1Fps;
        public int targetFps;
        public int displayRefreshHz;
        public boolean foregroundGame;
        public int effLoad = -1;
        public int perfLoad = -1;
        public int effMaxCoreLoad = -1;
        public int perfMaxCoreLoad = -1;
        public int gpuBusy = -1;
        public float guardedTemp;
        public boolean tempFailsafe;
        public boolean tempDegraded;
        public float batteryTemp;
        public boolean charging;
        public int thermalStatus = -1;
        public boolean screenOn = true;
        public int effCeilingKhz;
        public int perfCeilingKhz;
        public int gpuCeilingHz;
        public float tdpBudget;
        public int startEffKhz, startPerfKhz, startGpuHz;
        public float initialTdpBudget;
        public boolean frameGenActive;
        public int presentedFps;
        public String fanBias = FAN_BIAS_AUTO;
        public int fanResponse = FanCurveController.RESPONSE_SMOOTH;
        public boolean ecoMode;
        public boolean bypassSoftThrottle;
        public boolean bypassHardLimit;
    }

    static final class Decision {
        final int effCapKhz;
        final int perfCapKhz;
        final int gpuCapHz;
        final int gpuMinHz;
        final boolean gameMode;
        final boolean pacingOn;
        final boolean busBoostOn;
        /** Duty percent to write now, or -1 when unchanged. */
        final int fanDuty;
        final int fanTargetDuty;
        final String action;
        final String bottleneck;
        final float tempC;
        final float fastTempC;
        final float tempSlope;
        final float fps;
        final int liveFps;
        final int low1Fps;
        final int targetFps;
        final boolean clockChanged;
        final boolean fanChanged;
        final boolean thermalLimited;
        final boolean loading;
        final float tdpLoad;
        final float tdpBudget;

        Decision(int effCapKhz, int perfCapKhz, int gpuCapHz, int gpuMinHz,
                 boolean gameMode, boolean pacingOn, boolean busBoostOn,
                 int fanDuty, int fanTargetDuty,
                 String action, String bottleneck, float tempC, float fastTempC, float tempSlope,
                 float fps, int liveFps, int low1Fps, int targetFps,
                 boolean clockChanged, boolean fanChanged, boolean thermalLimited, boolean loading,
                 float tdpLoad, float tdpBudget) {
            this.effCapKhz = effCapKhz;
            this.perfCapKhz = perfCapKhz;
            this.gpuCapHz = gpuCapHz;
            this.gpuMinHz = gpuMinHz;
            this.gameMode = gameMode;
            this.pacingOn = pacingOn;
            this.busBoostOn = busBoostOn;
            this.fanDuty = fanDuty;
            this.fanTargetDuty = fanTargetDuty;
            this.action = action;
            this.bottleneck = bottleneck;
            this.tempC = tempC;
            this.fastTempC = fastTempC;
            this.tempSlope = tempSlope;
            this.fps = fps;
            this.liveFps = liveFps;
            this.low1Fps = low1Fps;
            this.targetFps = targetFps;
            this.clockChanged = clockChanged;
            this.fanChanged = fanChanged;
            this.thermalLimited = thermalLimited;
            this.loading = loading;
            this.tdpLoad = tdpLoad;
            this.tdpBudget = tdpBudget;
        }
    }

    // ---- Clock state (v15 auto_state) ----
    private boolean initialized;
    private boolean split;
    private int[] effFreqs = new int[0];
    private int[] perfFreqs = new int[0];
    private int[] gpuFreqs = new int[0];

    private int effIdx, perfIdx, gpuIdx, gpuMinIdx;
    private int effFloor, perfFloor, gpuFloor;
    private int lastEffCap = -1, lastPerfCap = -1, lastGpuCap = -1, lastGpuMin = -1;

    private final int[] tempRing = new int[5]; // 0.1 C
    private int tempN;
    private int tempSmooth; // 0.1 C
    private int tempFast;   // 0.1 C
    private int slopeH;     // 0.01 C/s
    private long lastTempMs;

    private boolean loadInit;
    private int effAvgS, effMaxS, perfAvgS, perfMaxS, gpuLoadS;

    private int fpsCur, fpsSmooth, fpsTarget = 600;
    private final int[] fpsRing = new int[8];
    private int fpsRingN, fpsRingI, fpsJitter;
    private long gameActiveSince, gameIdleSince, staticSince, lowGpuSince;
    private long fps30Since, fps40Since, fps90Since;
    private long lastUp, lastDown, lastThermal, stableSince;

    // Marginal-FPS probe state (1=gpu, 2=eff, 3=perf, 4=gpu_min)
    private int lastProbeRail;
    private int lastProbeSteps = 1;
    private int probeFpsBefore;
    private long lastProbeMs;
    private final long[] probeCoolUntil = new long[5];

    private String reason = "initializing";

    // ---- Fan state (v15 fan_state) ----
    private boolean fanInit;
    private boolean fanOn;
    private final int[] fanTempRing = new int[5]; // 0.1 C
    private int fanRingI, fanRingN;
    private int fanSmoothTemp, fanFastTemp, fanSlopeH;
    private int fanPreRamp;         // 0.1%
    private int fanTarget10;        // 0.1% (0..1000)
    private int fanApplied10;       // 0.1% (0..1000)
    private int fanLastWrittenPct = -1;
    private int fanTargetDir;       // -1, 0, +1
    private int fanLastTargetTemp;
    private long fanLastTickMs;
    private long fanLastStateChange;
    private long fanLastTargetMs;
    private long fanLastDirMs;
    private long fanLoadHighSince;
    private String lastFanBias = FAN_BIAS_AUTO;

    void reset() {
        initialized = false;
        split = false;
        effFreqs = new int[0];
        perfFreqs = new int[0];
        gpuFreqs = new int[0];
        effIdx = perfIdx = gpuIdx = gpuMinIdx = 0;
        effFloor = perfFloor = gpuFloor = 0;
        lastEffCap = lastPerfCap = lastGpuCap = lastGpuMin = -1;
        Arrays.fill(tempRing, 0);
        tempN = 0;
        tempSmooth = tempFast = slopeH = 0;
        lastTempMs = 0L;
        loadInit = false;
        effAvgS = effMaxS = perfAvgS = perfMaxS = gpuLoadS = 0;
        fpsCur = fpsSmooth = 0;
        fpsTarget = 600;
        Arrays.fill(fpsRing, 0);
        fpsRingN = fpsRingI = fpsJitter = 0;
        gameActiveSince = gameIdleSince = staticSince = lowGpuSince = 0L;
        fps30Since = fps40Since = fps90Since = 0L;
        lastUp = lastDown = lastThermal = stableSince = 0L;
        lastProbeRail = 0;
        lastProbeSteps = 1;
        probeFpsBefore = 0;
        lastProbeMs = 0L;
        Arrays.fill(probeCoolUntil, 0L);
        reason = "initializing";

        fanInit = false;
        fanOn = false;
        Arrays.fill(fanTempRing, 0);
        fanRingI = fanRingN = 0;
        fanSmoothTemp = fanFastTemp = fanSlopeH = 0;
        fanPreRamp = 0;
        fanTarget10 = fanApplied10 = 0;
        fanLastWrittenPct = -1;
        fanTargetDir = 0;
        fanLastTargetTemp = 0;
        fanLastTickMs = 0L;
        fanLastStateChange = 0L;
        fanLastTargetMs = 0L;
        fanLastDirMs = 0L;
        fanLoadHighSince = 0L;
        lastFanBias = FAN_BIAS_AUTO;
    }

    // ---- Helpers ----

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int idxForCap(int[] freqs, int cap) {
        if (freqs == null || freqs.length == 0) return 0;
        int idx = 0;
        for (int i = 0; i < freqs.length; i++) {
            if (freqs[i] <= cap) idx = i;
        }
        return idx;
    }

    private static int idxForFrac(int[] freqs, float fraction) {
        if (freqs == null || freqs.length == 0) return 0;
        int target = Math.round(freqs[freqs.length - 1] * clamp(fraction, 0f, 1f));
        return idxForCap(freqs, target);
    }

    private static int smoothIir(int cur, int target, int dtMs, int tauMs) {
        if (tauMs <= 0) return target;
        int alpha = (256 * dtMs) / (tauMs + dtMs);
        if (alpha > 256) alpha = 256;
        return cur + ((target - cur) * alpha) / 256;
    }

    private static int permille(int pct) {
        return clampInt(pct, 0, 100) * 10;
    }

    private static int deciC(float c) {
        return c > 0f ? Math.round(c * 10f) : 0;
    }

    private static float pow25(float norm) {
        return (float) Math.pow(Math.max(0f, norm), 2.5);
    }

    private float tdpProxy(int effKhz, int perfKhz, int gpuHz,
                           int gpuLoadP, int effLoadP, int perfLoadP) {
        float effTop = effFreqs.length > 0 ? effFreqs[effFreqs.length - 1] : 0f;
        float perfTop = split && perfFreqs.length > 0 ? perfFreqs[perfFreqs.length - 1] : 0f;
        float gpuTop = gpuFreqs.length > 0 ? gpuFreqs[gpuFreqs.length - 1] : 0f;
        float en = effTop > 0f ? clamp(effKhz / effTop, 0f, 1f) : 0f;
        float pn = perfTop > 0f ? clamp(perfKhz / perfTop, 0f, 1f) : 0f;
        float gn = gpuTop > 0f ? clamp(gpuHz / gpuTop, 0f, 1f) : 0f;
        float el = effLoadP >= 0 ? clamp(effLoadP / 1000f, 0f, 1f) : 0.5f;
        float pl = perfLoadP >= 0 ? clamp(perfLoadP / 1000f, 0f, 1f) : 0.5f;
        float gl = gpuLoadP >= 0 ? clamp(gpuLoadP / 1000f, 0f, 1f) : 0.5f;
        float cpuShare = (60f * pow25(en) * el + 36f * pow25(pn) * pl) / 96f * 62.5f;
        float gpuShare = 37.5f * pow25(gn) * gl;
        return clamp(cpuShare + gpuShare, 0f, 100f);
    }

    private boolean gpuCanUp() {
        return gpuFreqs.length > 0 && gpuIdx < gpuFreqs.length - 1;
    }

    private boolean gpuCanSave() {
        return gpuFreqs.length > 0 && gpuIdx > gpuFloor;
    }

    private void initTables(Tables tables, Input in, long now) {
        initialized = true;
        split = tables.perf != null && tables.perf != tables.eff
                && tables.perf.freqs != null && tables.perf.freqs.length > 0;
        effFreqs = tables.eff != null && tables.eff.freqs != null ? tables.eff.freqs : new int[0];
        perfFreqs = split ? tables.perf.freqs : new int[0];
        gpuFreqs = tables.gpuFreqs != null ? tables.gpuFreqs : new int[0];

        // v15 initial indices & floors (device-agnostic fractions matching Odin 3 exact OPPs).
        effFloor = idxForFrac(effFreqs, 0.385f);
        perfFloor = split ? idxForFrac(perfFreqs, 0.390f) : 0;
        gpuFloor = idxForFrac(gpuFreqs, 0.414f);

        effIdx = idxForFrac(effFreqs, 0.635f);
        perfIdx = split ? idxForFrac(perfFreqs, 0.530f) : 0;
        gpuIdx = idxForFrac(gpuFreqs, 0.760f);
        gpuMinIdx = 0;

        int maxHz = in.displayRefreshHz >= 30 ? in.displayRefreshHz : 60;
        fpsTarget = in.targetFps > 0 ? in.targetFps * 10 : Math.min(600, maxHz * 10);
        lastUp = now - 60_000L;
        lastDown = now - 60_000L;
        lastThermal = now - 60_000L;
        lastTempMs = now;
        reason = "initializing";
    }

    // ---- Main tick (v15 auto_tick + fan_tick) ----

    Decision step(Tables tables, Sample sample, Input in, long now) {
        if (tables == null || sample == null || in == null || !tables.hasClocks()) {
            return new Decision(0, 0, 0, 0, false, false, false, -1, 0,
                    "no clocks", "unknown", tempSmooth / 10f, tempFast / 10f, slopeH / 100f,
                    fpsSmooth / 10f, in != null ? in.liveFps : 0, in != null ? in.low1Fps : 0,
                    fpsTarget / 10, false, false, false, false, 0f, DEFAULT_TDP_BUDGET);
        }
        if (!initialized) initTables(tables, in, now);

        int dt = lastTempMs != 0L ? clampInt((int) (now - lastTempMs), 50, 3000) : 250;

        // 1) Median + asymmetric IIR on package/SoC temp (cpuss-* / gpu, 0.1 C units).
        float cpuPkgF = sample.cpuPkgTemp > 0f ? sample.cpuPkgTemp : sample.cpuTemp;
        float cpuMaxF = sample.cpuMaxTemp > 0f ? sample.cpuMaxTemp : cpuPkgF;
        float gpuHotF = sample.gpuTemp > 0f ? sample.gpuTemp : cpuPkgF;
        int cpuHot = deciC(cpuPkgF);
        int gpuHot = deciC(gpuHotF);
        int cpuMax = deciC(cpuMaxF);
        int hot = Math.max(cpuHot, gpuHot);
        if (hot <= 0) hot = in.guardedTemp > 0f ? deciC(in.guardedTemp) : 400;
        if (cpuMax <= 0) cpuMax = hot;
        if (gpuHot <= 0) gpuHot = hot;
        int batt = deciC(in.batteryTemp);

        if (tempN < tempRing.length) tempN++;
        for (int i = tempRing.length - 1; i > 0; i--) tempRing[i] = tempRing[i - 1];
        tempRing[0] = hot;
        int[] sorted = Arrays.copyOf(tempRing, tempN);
        Arrays.sort(sorted);
        tempFast = (tempN & 1) == 1 ? sorted[tempN / 2]
                : (sorted[tempN / 2 - 1] + sorted[tempN / 2]) / 2;

        if (tempSmooth == 0) {
            tempSmooth = tempFast;
            slopeH = 0;
        } else {
            int tau = tempFast > tempSmooth ? 5000 : 10000;
            int prev = tempSmooth;
            int alpha = Math.min(256, (256 * dt) / (tau + dt));
            tempSmooth += ((tempFast - tempSmooth) * alpha) / 256;
            slopeH = (slopeH * 4 + ((tempSmooth - prev) * 10000 / dt)) / 5;
        }
        lastTempMs = now;

        // 2) Asymmetric load smoothing (400 ms attack, 1600 ms release).
        boolean hasEff = in.effLoad >= 0;
        boolean hasPerf = in.perfLoad >= 0;
        boolean hasGpu = in.gpuBusy >= 0;
        int effAvg = hasEff ? permille(in.effLoad) : effAvgS;
        int effMax = in.effMaxCoreLoad >= 0 ? permille(in.effMaxCoreLoad) : effAvg;
        int perfAvg = hasPerf ? permille(in.perfLoad) : perfAvgS;
        int perfMax = in.perfMaxCoreLoad >= 0 ? permille(in.perfMaxCoreLoad) : perfAvg;
        int rawGpu = hasGpu ? permille(in.gpuBusy) : gpuLoadS;
        if (!loadInit) {
            if (hasEff || hasPerf || hasGpu) {
                effAvgS = effAvg; effMaxS = effMax;
                perfAvgS = perfAvg; perfMaxS = perfMax;
                gpuLoadS = rawGpu;
                loadInit = true;
            }
        } else {
            if (hasEff) {
                effAvgS = smoothIir(effAvgS, effAvg, dt, effAvg > effAvgS ? 400 : 1600);
                effMaxS = smoothIir(effMaxS, effMax, dt, effMax > effMaxS ? 400 : 1600);
            }
            if (hasPerf) {
                perfAvgS = smoothIir(perfAvgS, perfAvg, dt, perfAvg > perfAvgS ? 400 : 1600);
                perfMaxS = smoothIir(perfMaxS, perfMax, dt, perfMax > perfMaxS ? 400 : 1600);
            }
            if (hasGpu) {
                gpuLoadS = smoothIir(gpuLoadS, rawGpu, dt, rawGpu > gpuLoadS ? 400 : 1600);
            }
        }
        int effDemand = Math.max(effAvgS, effMaxS);
        int perfDemand = Math.max(perfAvgS, perfMaxS);
        int cpuDemand = Math.max(effDemand, perfDemand);
        int gpuLoad = Math.max(gpuLoadS, rawGpu);

        // 3) Cap-saturation check against actual current frequencies.
        int capC0 = effFreqs.length > 0 ? effFreqs[effIdx] : 0;
        int capC6 = split && perfFreqs.length > 0 ? perfFreqs[perfIdx] : 0;
        int capGpu = gpuFreqs.length > 0 ? gpuFreqs[gpuIdx] : 0;
        boolean c0Capped = capC0 > 0 && sample.effCur >= (int) (capC0 * 0.90f);
        boolean c6Capped = capC6 > 0 && sample.perfCur >= (int) (capC6 * 0.90f);
        boolean gpuCapped = capGpu > 0 && sample.gpuCur >= (int) (capGpu * 0.90f);

        // 4) Live display FPS, 8-sample jitter spread, & auto target (30/40/60/90/120).
        int fps = !in.screenOn ? 0
                : (in.liveFpsDeci > 0 ? in.liveFpsDeci : Math.max(0, in.liveFps) * 10);
        fpsCur = fps;
        fpsSmooth = fpsSmooth != 0 ? smoothIir(fpsSmooth, fps, dt, 500) : fps;
        int maxDisplayDeci = (in.displayRefreshHz >= 30 ? in.displayRefreshHz : 120) * 10;

        if (fps >= 150) {
            int lo = fps, hi = fps;
            fpsRing[fpsRingI] = fps;
            fpsRingI = (fpsRingI + 1) & 7;
            if (fpsRingN < fpsRing.length) fpsRingN++;
            for (int i = 0; i < fpsRingN; i++) {
                if (fpsRing[i] < lo) lo = fpsRing[i];
                if (fpsRing[i] > hi) hi = fpsRing[i];
            }
            fpsJitter = hi - lo;
            if (gameActiveSince == 0L) gameActiveSince = now;
            gameIdleSince = 0L;

            if (in.targetFps > 0) {
                fpsTarget = in.targetFps * 10;
            } else if (fps > 950) {
                fpsTarget = Math.min(1200, maxDisplayDeci);
                fps30Since = fps40Since = fps90Since = 0L;
            } else if (fps >= 875 && fps <= 925) {
                fps30Since = fps40Since = 0L;
                if (fps90Since == 0L) fps90Since = now;
                if (now - fps90Since >= 3000L) fpsTarget = 900;
                else if (fpsTarget < 900) fpsTarget = Math.min(1200, maxDisplayDeci);
            } else if (fps > 650) {
                fps30Since = fps40Since = fps90Since = 0L;
                if (fpsTarget != 900) fpsTarget = Math.min(1200, maxDisplayDeci);
            } else if (fps >= 388 && fps <= 412) {
                fps30Since = fps90Since = 0L;
                if (fps40Since == 0L) fps40Since = now;
                if (now - fps40Since >= 3000L) fpsTarget = 400;
            } else if (fps >= 288 && fps <= 312) {
                fps40Since = fps90Since = 0L;
                if (fps30Since == 0L) fps30Since = now;
                if (now - fps30Since >= 3000L) fpsTarget = 300;
            } else {
                fps30Since = fps40Since = fps90Since = 0L;
                if ((fpsTarget == 300 && fps > 330)
                        || (fpsTarget == 400 && fps > 430)
                        || (fpsTarget != 300 && fpsTarget != 400)) {
                    fpsTarget = 600;
                }
            }
        } else {
            gameActiveSince = 0L;
            fps30Since = fps40Since = fps90Since = 0L;
            fpsRingN = 0;
            fpsJitter = 0;
            if (fps < 100) {
                if (gameIdleSince == 0L) gameIdleSince = now;
                if (now - gameIdleSince >= 4000L) {
                    lastProbeRail = 0;
                    Arrays.fill(probeCoolUntil, 0L);
                    fpsTarget = 600;
                }
            }
        }

        boolean gameRendering = in.screenOn
                && ((gameActiveSince != 0L && now - gameActiveSince >= 1000L) || in.foregroundGame)
                && (gpuLoad >= 250 || cpuDemand >= 550);

        // v15: Instant scene / game-switch reset when GPU drops < 15% for 1.5 s.
        if (gpuLoad < 150) {
            if (lowGpuSince == 0L) lowGpuSince = now;
            if (now - lowGpuSince >= 1500L && lastProbeRail == 0) {
                Arrays.fill(probeCoolUntil, 0L);
                fps30Since = fps40Since = fps90Since = 0L;
            }
        } else {
            lowGpuSince = 0L;
        }

        // v15: Static-screen tracker (fps < 5 while screen is on) for ultra-low-power standby.
        if (in.screenOn && fpsCur < 50 && gpuLoad < 150 && cpuDemand < 350) {
            if (staticSince == 0L) staticSince = now;
        } else {
            staticSince = 0L;
        }

        int missM = fpsTarget >= 1200 ? 50 : 18;
        int lockM = fpsTarget >= 1200 ? 35 : 12;
        int jitM = fpsTarget >= 1200 ? 60 : 35;
        boolean fpsMiss = gameRendering && fpsCur > 0 && fpsCur < (fpsTarget - missM);
        boolean fpsLocked = gameRendering && fpsCur >= (fpsTarget - lockM);
        boolean fpsJittery = gameRendering && fpsRingN >= 4 && fpsJitter > jitM;
        boolean wantBus = gameRendering && (gpuLoad >= 700 || fpsMiss || fpsJittery);

        // 5) Smooth thermal envelope anchored on package temp + junction/battery safety.
        boolean thermalPressure = batt >= 435 || (in.charging && batt >= 420);
        boolean hotCpu = !in.bypassSoftThrottle && (tempSmooth >= 840 || cpuMax >= 1060);
        boolean hotGpu = !in.bypassSoftThrottle && gpuHot >= 820;
        boolean hardHot = !in.bypassHardLimit
                && (tempSmooth >= 900 || cpuMax >= 1090 || thermalPressure
                        || in.thermalStatus >= 3 || in.tempFailsafe);

        boolean changed = false;

        // 5b) Marginal-FPS ("diminishing returns") 1.5 s probe verification.
        if (lastProbeRail != 0 && now - lastProbeMs >= 1500L) {
            int r = lastProbeRail;
            int steps = Math.max(1, lastProbeSteps);
            lastProbeRail = 0;
            lastProbeSteps = 1;
            if (gameRendering && fpsSmooth < probeFpsBefore + 15) {
                if (r == 4 && gpuMinIdx > 0) {
                    gpuMinIdx = Math.max(0, gpuMinIdx - steps);
                    changed = true;
                } else if (r == 3 && split && perfIdx > perfFloor) {
                    perfIdx = Math.max(perfFloor, perfIdx - steps);
                    changed = true;
                } else if (r == 2 && effFreqs.length > 0 && effIdx > effFloor) {
                    effIdx = Math.max(effFloor, effIdx - steps);
                    changed = true;
                } else if (r == 1 && gpuCanSave()) {
                    gpuIdx = Math.max(gpuFloor, gpuIdx - steps);
                    changed = true;
                }
                if (changed) {
                    probeCoolUntil[r] = now + 10_000L;
                    lastDown = now;
                    reason = "rollback (0 FPS gain)";
                }
            }
        }

        // Device-agnostic efficiency knees (matching Odin 3: C0 2.45 GHz, C6 3.28 GHz, GPU 607 MHz).
        int c0KneeIdx = idxForFrac(effFreqs, 0.696f);
        int c6KneeIdx = split ? idxForFrac(perfFreqs, 0.760f) : 0;
        int gpuKneeIdx = idxForFrac(gpuFreqs, 0.552f);
        int c6EnvIdx = split ? idxForFrac(perfFreqs,
                (tempSmooth < 780 && cpuMax < 1030) ? 0.950f
                        : (tempSmooth < 820 && cpuMax < 1050) ? 0.815f
                        : (tempSmooth < 860 && cpuMax < 1070) ? 0.760f : 0.660f) : 0;

        // 5c) Unloaded & GPU-bound rail trim (runs ALWAYS, even during fpsMiss!).
        if (!changed && now - lastDown >= 1200L) {
            boolean gpuBoundWarm = gpuLoadS >= 900 && tempSmooth >= 800;
            boolean invertedC0 = capC6 > 0 && capC0 > capC6 && tempSmooth >= 780;
            if (gpuMinIdx > 0 && gpuLoadS < 550) {
                gpuMinIdx--;
                changed = true;
                lastDown = now;
                reason = "trim idle GPUmin";
            } else if (effFreqs.length > 0 && effIdx > c0KneeIdx
                    && (effAvgS < 500 || gpuBoundWarm || invertedC0)) {
                effIdx--;
                changed = true;
                lastDown = now;
                reason = gpuBoundWarm ? "trim C0 (GPU-bound)" : "trim idle C0";
            }
        }

        if (changed) {
            // Probe rollback or unloaded-rail trim already acted this tick.
        } else if (hardHot || hotCpu || hotGpu) {
            // 1-OPP-at-a-time thermal equilibrium (no 100% <-> 80% cliff sawtooth!).
            long tInt = hardHot ? 1000L : 1800L;
            if (lastThermal == 0L || now - lastThermal >= tInt) {
                if (hotGpu && gpuMinIdx > 0) {
                    gpuMinIdx--;
                    changed = true;
                    reason = "thermal GPUmin-";
                } else if (hotGpu && gpuCanSave()) {
                    gpuIdx--;
                    changed = true;
                    reason = "thermal GPU-";
                } else if (split && perfIdx > c6EnvIdx) {
                    perfIdx--;
                    changed = true;
                    reason = "thermal C6-";
                } else if (effFreqs.length > 0 && effIdx > c0KneeIdx) {
                    effIdx--;
                    changed = true;
                    reason = "thermal C0-";
                } else if (hardHot && effFreqs.length > 0 && effIdx > effFloor && effAvgS < 550) {
                    effIdx--;
                    changed = true;
                    reason = "thermal C0-";
                } else if (hardHot && split && perfIdx > perfFloor) {
                    perfIdx--;
                    changed = true;
                    reason = "thermal C6-";
                } else if (hardHot && gpuFreqs.length > 0 && gpuIdx > 0) {
                    gpuIdx--;
                    changed = true;
                    reason = "thermal GPU--";
                } else if (hardHot && split && perfIdx > 0) {
                    perfIdx--;
                    changed = true;
                    reason = "thermal C6--";
                } else if (hardHot && effFreqs.length > 0 && effIdx > 0) {
                    effIdx--;
                    changed = true;
                    reason = "thermal C0--";
                }
                if (changed) {
                    lastThermal = now;
                    lastDown = now;
                }
            }
        } else if (fpsMiss) {
            // 6) FPS-MISS: boost ONLY cap-saturated rails.
            boolean severeMiss = fpsCur < fpsTarget - 120;
            long boostInt = (fpsCur < fpsTarget - 80) ? 350L : 500L;
            stableSince = 0L;
            if (probeFpsBefore > 0 && fpsCur < probeFpsBefore - 60) {
                Arrays.fill(probeCoolUntil, 0L);
            }
            if (lastProbeRail == 0 && (lastUp == 0L || now - lastUp >= boostInt)) {
                int gpuMinCap = gpuFreqs.length > 0
                        ? Math.min(gpuIdx, idxForFrac(gpuFreqs, 0.600f)) : 0;
                int boostedRail = 0;

                if (gpuCapped && gpuLoad >= 600 && gpuHot < 790
                        && gpuCanUp() && now >= probeCoolUntil[1]) {
                    int steps = (severeMiss && gpuIdx < gpuKneeIdx) ? 2 : 1;
                    int before = gpuIdx;
                    for (int s = 0; s < steps && gpuCanUp(); s++) gpuIdx++;
                    boostedRail = 1;
                    if (gpuIdx > gpuKneeIdx) {
                        lastProbeRail = 1;
                        lastProbeSteps = Math.max(1, gpuIdx - before);
                        probeFpsBefore = fpsSmooth;
                        lastProbeMs = now;
                    }
                } else if (c6Capped && split && perfIdx < c6EnvIdx
                        && now >= probeCoolUntil[3]) {
                    int steps = (severeMiss && perfIdx < c6KneeIdx) ? 2 : 1;
                    int before = perfIdx;
                    for (int s = 0; s < steps && perfIdx < c6EnvIdx; s++) perfIdx++;
                    boostedRail = 3;
                    if (perfIdx > c6KneeIdx) {
                        lastProbeRail = 3;
                        lastProbeSteps = Math.max(1, perfIdx - before);
                        probeFpsBefore = fpsSmooth;
                        lastProbeMs = now;
                    }
                } else if (c0Capped && effFreqs.length > 0 && effIdx < effFreqs.length - 1
                        && (effIdx < c0KneeIdx || effAvgS >= 550)
                        && now >= probeCoolUntil[2]) {
                    effIdx++;
                    boostedRail = 2;
                    if (effIdx > c0KneeIdx) {
                        lastProbeRail = 2;
                        probeFpsBefore = fpsSmooth;
                        lastProbeMs = now;
                    }
                } else if (gpuLoad >= 650 && !gpuCapped && gpuHot < 790
                        && gpuFreqs.length > 0 && now >= probeCoolUntil[4]) {
                    int curGi = idxForCap(gpuFreqs, sample.gpuCur);
                    int nextMin = Math.min(gpuMinCap, Math.max(gpuMinIdx, curGi) + 1);
                    if (nextMin > gpuMinIdx) {
                        gpuMinIdx = nextMin;
                        boostedRail = 4;
                        lastProbeRail = 4;
                        probeFpsBefore = fpsSmooth;
                        lastProbeMs = now;
                    }
                }

                if (boostedRail != 0) {
                    changed = true;
                    lastUp = now;
                    reason = boostedRail == 4 ? "FPS probe GPUmin"
                            : boostedRail == 3 ? "FPS boost C6"
                            : boostedRail == 2 ? "FPS boost C0" : "FPS boost GPU";
                } else {
                    reason = "FPS efficiency knee";
                }
            }
        } else if (!in.screenOn) {
            // v14: Screen-off pocket sleep.
            int slC0 = idxForFrac(effFreqs, 0.440f);
            int slC6 = split ? idxForFrac(perfFreqs, 0.391f) : 0;
            int slGpu = idxForFrac(gpuFreqs, 0.311f);
            if (gpuMinIdx > 0) { gpuMinIdx = 0; changed = true; }
            if (effIdx != slC0) { effIdx = slC0; changed = true; }
            if (split && perfIdx != slC6) { perfIdx = slC6; changed = true; }
            if (gpuIdx != slGpu) { gpuIdx = slGpu; changed = true; }
            reason = "screen off (sleep)";
        } else if (fpsLocked) {
            // 7) FPS-LOCKED: proactive jitter-aware headroom or smooth +2 OPP glide-down.
            int gpuHr = fpsJittery ? 780 : 840;
            int c6Hr = fpsJittery ? 800 : 850;
            int c0Hr = fpsJittery ? 550 : 600;
            if (stableSince == 0L) stableSince = now;
            if (gpuCapped && gpuLoadS >= gpuHr && gpuHot < 780
                    && gpuCanUp() && now - lastUp >= 1200L) {
                gpuIdx++;
                changed = true;
                lastUp = now;
                stableSince = now;
                reason = fpsJittery ? "jitter GPU+" : "headroom GPU+";
            } else if (c6Capped && split && perfIdx < c6KneeIdx
                    && perfMaxS >= c6Hr && tempSmooth < 780
                    && now - lastUp >= 1200L) {
                perfIdx++;
                changed = true;
                lastUp = now;
                stableSince = now;
                reason = fpsJittery ? "jitter C6+" : "headroom C6+";
            } else if (c0Capped && effFreqs.length > 0 && effIdx < c0KneeIdx
                    && effAvgS >= c0Hr && now - lastUp >= 1200L) {
                effIdx++;
                changed = true;
                lastUp = now;
                stableSince = now;
                reason = fpsJittery ? "jitter C0+" : "headroom C0+";
            } else if (!fpsJittery && now - stableSince >= 3000L
                    && now - lastDown >= 1500L && now - lastUp >= 3000L) {
                int wantC0 = effFreqs.length > 0
                        ? Math.min(effFreqs.length - 1, Math.max(effFloor, idxForCap(effFreqs, sample.effCur) + 2)) : 0;
                int wantC6 = split && perfFreqs.length > 0
                        ? Math.min(perfFreqs.length - 1, Math.max(perfFloor, idxForCap(perfFreqs, sample.perfCur) + 2)) : 0;
                int wantGpu = gpuFreqs.length > 0
                        ? Math.min(gpuFreqs.length - 1, Math.max(gpuFloor, idxForCap(gpuFreqs, sample.gpuCur) + 1)) : 0;
                if (gpuMinIdx > 0 && gpuLoadS < 650) { gpuMinIdx--; changed = true; }
                else if (effIdx > wantC0 && !(c0Capped && effAvgS >= 500)) { effIdx--; changed = true; }
                else if (split && perfIdx > wantC6 && !(c6Capped && perfAvgS >= 600)) { perfIdx--; changed = true; }
                else if (gpuIdx > wantGpu && gpuLoadS < 700) { gpuIdx--; changed = true; }
                if (changed) {
                    lastDown = now;
                    reason = "FPS locked (glide)";
                } else {
                    reason = "FPS locked (opt)";
                }
            } else {
                reason = "FPS locked";
            }
        } else if (gameRendering && fpsCur <= 0) {
            // A foreground game with no FPS telemetry must not fall into the
            // UI/non-game branch. Use load and saturation to stay in game mode.
            int c0Knee = idxForFrac(effFreqs, 0.696f);
            int c6Knee = split ? idxForFrac(perfFreqs, 0.760f) : 0;
            int gpuKnee = idxForFrac(gpuFreqs, 0.552f);
            int c6GameEnv = split ? idxForFrac(perfFreqs,
                    (tempSmooth < 780 && cpuMax < 1030) ? 0.950f
                            : (tempSmooth < 820 && cpuMax < 1050) ? 0.815f
                            : 0.760f) : 0;
            if (!hardHot && gpuCapped && gpuLoad >= 600 && gpuIdx < gpuKnee && gpuCanUp()) {
                gpuIdx++;
                changed = true;
                lastUp = now;
                reason = "game boost GPU (no FPS)";
            } else if (!hardHot && split && c6Capped && perfIdx < c6GameEnv
                    && perfIdx < perfFreqs.length - 1) {
                perfIdx++;
                changed = true;
                lastUp = now;
                reason = "game boost C6 (no FPS)";
            } else if (!hardHot && c0Capped && effIdx < c0Knee
                    && effIdx < effFreqs.length - 1) {
                effIdx++;
                changed = true;
                lastUp = now;
                reason = "game boost C0 (no FPS)";
            } else {
                reason = "game (no FPS telemetry)";
            }
            // Keep rails at or above the game knees while load remains high.
            if (gpuLoad >= 600 && gpuIdx < gpuKnee && !hardHot) {
                gpuIdx = gpuKnee; changed = true;
            }
            if (split && perfAvgS >= 550 && perfIdx < c6Knee && !hardHot) {
                perfIdx = c6Knee; changed = true;
            }
            if (effAvgS >= 550 && effIdx < c0Knee && !hardHot) {
                effIdx = c0Knee; changed = true;
            }
        } else {
            // 8) IDLE / UI / NON-GAME (v15 static-screen idle + calm +1 OPP UI burst/relax).
            int uiC0 = idxForFrac(effFreqs, 0.696f); // 2.45 GHz on Odin 3
            int uiC6 = split ? idxForFrac(perfFreqs, 0.587f) : 0; // 2.53 GHz on Odin 3
            int uiGpu = idxForFrac(gpuFreqs, 0.500f); // 550 MHz on Odin 3
            boolean staticIdle = staticSince != 0L && (now - staticSince >= 2000L);
            if (gpuMinIdx > 0) {
                gpuMinIdx = 0;
                changed = true;
            }
            if (staticIdle) {
                int stC0 = idxForFrac(effFreqs, 0.386f); // 1.36 GHz
                int stC6 = split ? idxForFrac(perfFreqs, 0.325f) : 0; // 1.40 GHz
                int stGpu = idxForFrac(gpuFreqs, 0.311f); // 342 MHz
                if (effIdx > stC0) { effIdx = stC0; changed = true; }
                if (split && perfIdx > stC6) { perfIdx = stC6; changed = true; }
                if (gpuIdx > stGpu) { gpuIdx = stGpu; changed = true; }
                reason = "static idle";
            } else {
                if (effIdx < uiC0) { effIdx = uiC0; changed = true; }
                if (split && perfIdx < uiC6) { perfIdx = uiC6; changed = true; }
                if (gpuIdx < uiGpu) { gpuIdx = uiGpu; changed = true; }
                if (stableSince == 0L) stableSince = now;
                // Require cluster load (not just 1 idle background thread) and thermal headroom
                // (8 s recovery hysteresis below 80 C) to burst above UI ready.
                boolean uiThermalOk = tempSmooth < 800
                        && (lastThermal == 0L || now - lastThermal >= 8000L);
                if (uiThermalOk && c0Capped && effAvgS >= 650 && effFreqs.length > 0
                        && effIdx < effFreqs.length - 1 && now - lastUp >= 500L) {
                    effIdx++; changed = true; lastUp = now;
                    reason = "UI burst C0";
                } else if (uiThermalOk && c6Capped && split && perfAvgS >= 650
                        && perfIdx < c6EnvIdx && now - lastUp >= 500L) {
                    perfIdx++; changed = true; lastUp = now;
                    reason = "UI burst C6";
                } else if (now - stableSince >= 2500L && now - lastDown >= 1000L) {
                    if (effIdx > uiC0) { effIdx--; changed = true; }
                    else if (split && perfIdx > uiC6) { perfIdx--; changed = true; }
                    else if (gpuIdx > uiGpu) { gpuIdx--; changed = true; }
                    if (changed) {
                        lastDown = now;
                        reason = "UI relax";
                    } else {
                        reason = "UI ready";
                    }
                } else if (changed) {
                    reason = "UI wake";
                }
            }
        }

        // Enforce user/eco ceilings and valid array bounds.
        if (effFreqs.length > 0) {
            int maxE = effFreqs.length - 1;
            if (in.effCeilingKhz > 0) maxE = Math.min(maxE, idxForCap(effFreqs, in.effCeilingKhz));
            if (in.ecoMode) maxE = Math.min(maxE, idxForFrac(effFreqs, 0.65f));
            effIdx = clampInt(effIdx, 0, maxE);
        }
        if (split && perfFreqs.length > 0) {
            int maxP = perfFreqs.length - 1;
            if (in.perfCeilingKhz > 0) maxP = Math.min(maxP, idxForCap(perfFreqs, in.perfCeilingKhz));
            if (in.ecoMode) maxP = Math.min(maxP, idxForFrac(perfFreqs, 0.68f));
            perfIdx = clampInt(perfIdx, 0, maxP);
        }
        if (gpuFreqs.length > 0) {
            int maxG = gpuFreqs.length - 1;
            if (in.gpuCeilingHz > 0) maxG = Math.min(maxG, idxForCap(gpuFreqs, in.gpuCeilingHz));
            if (in.ecoMode) maxG = Math.min(maxG, idxForFrac(gpuFreqs, 0.85f));
            gpuIdx = clampInt(gpuIdx, 0, maxG);
            gpuMinIdx = clampInt(gpuMinIdx, 0, gpuIdx);
        }

        int effCap = effFreqs.length > 0 ? effFreqs[effIdx] : 0;
        int perfCap = split && perfFreqs.length > 0 ? perfFreqs[perfIdx] : 0;
        int gpuCap = gpuFreqs.length > 0 ? gpuFreqs[gpuIdx] : 0;
        int gpuMin = gpuFreqs.length > 0 ? gpuFreqs[gpuMinIdx] : 0;

        boolean clockChanged = effCap != lastEffCap || perfCap != lastPerfCap
                || gpuCap != lastGpuCap || gpuMin != lastGpuMin;
        lastEffCap = effCap;
        lastPerfCap = perfCap;
        lastGpuCap = gpuCap;
        lastGpuMin = gpuMin;

        // ---- Quiet SM8750-aware v15 fan controller ----
        int fanOut = stepFanV15(hot, cpuMax, gpuHot, batt, gpuLoad, cpuDemand, sample, in, now);
        boolean fanChanged = fanOut >= 0;
        int fanTargetPct = Math.round(fanTarget10 / 10f);

        boolean thermalLimited = hardHot || hotCpu || hotGpu;
        boolean loading = gameRendering && fpsCur > 0 && fpsCur < 150;
        String bottleneck;
        if (!in.screenOn) bottleneck = "sleep";
        else if (!gameRendering) bottleneck = thermalLimited ? "thermal" : "UI";
        else if (thermalLimited) bottleneck = "thermal";
        else if (gpuLoad >= cpuDemand + 80 && gpuLoad >= 450) bottleneck = "GPU";
        else if (cpuDemand >= gpuLoad + 80 && cpuDemand >= 450) bottleneck = "CPU";
        else if (Math.max(gpuLoad, cpuDemand) >= 550) bottleneck = "balanced";
        else bottleneck = "light";

        int actualEff = sample.effCur > 0 ? sample.effCur : effCap;
        int actualPerf = sample.perfCur > 0 ? sample.perfCur : perfCap;
        int actualGpu = sample.gpuCur > 0 ? sample.gpuCur : gpuCap;
        float tdpLoad = tdpProxy(actualEff, actualPerf, actualGpu, gpuLoad, effDemand, perfDemand);

        return new Decision(effCap, perfCap, gpuCap, gpuMin,
                gameRendering, gameRendering, wantBus,
                fanOut, fanTargetPct, reason, bottleneck,
                tempSmooth / 10f, tempFast / 10f, slopeH / 100f,
                fpsSmooth / 10f, in.liveFps, in.low1Fps, fpsTarget / 10,
                clockChanged, fanChanged, thermalLimited, loading,
                tdpLoad, DEFAULT_TDP_BUDGET);
    }

    /**
     * Port of {@code odin3_ctl.c} {@code fan_tick} (v14/v15):
     * package-anchored 5-sample median + asymmetric IIR, slope pre-cooling,
     * charging battery cushion, screen-off sleep, dwell/deadband/reversal guards,
     * and fast cooldown all the way to 0%.
     */
    private int stepFanV15(int hotDeci, int cpuMaxDeci, int gpuMaxDeci, int battDeci,
                           int loadGpu, int loadCore, Sample sample, Input in, long now) {
        String activeBias = normalizeFanBias(in.fanBias);
        String curve = fanCurveForBias(activeBias);
        boolean biasChanged = !activeBias.equals(lastFanBias);
        lastFanBias = activeBias;

        int dt = fanLastTickMs != 0L ? clampInt((int) (now - fanLastTickMs), 50, 5000) : 500;
        fanLastTickMs = now;

        int raw = in.tempFailsafe ? Math.round(FanTempGuard.FAILSAFE_C * 10f) : hotDeci;
        fanTempRing[fanRingI] = raw;
        fanRingI = (fanRingI + 1) % fanTempRing.length;
        if (fanRingN < fanTempRing.length) fanRingN++;
        int[] tmp = Arrays.copyOf(fanTempRing, fanRingN);
        Arrays.sort(tmp);
        int fast = tmp[fanRingN / 2];

        if (!fanInit) {
            fanInit = true;
            fanSmoothTemp = fast;
            fanFastTemp = fast;
            fanSlopeH = 0;
            int curPct = sample.fanPercent();
            fanApplied10 = curPct >= 0 ? curPct * 10 : 0;
            fanTarget10 = fanApplied10;
            fanOn = fanApplied10 >= 50;
            fanLastStateChange = now - 60_000L;
            fanLastTargetMs = now - 60_000L;
            fanLastDirMs = now - 60_000L;
            fanLastTargetTemp = fanSmoothTemp;
        } else {
            int sm = clampInt(in.fanResponse, 0, 3);
            int tau = fast > fanSmoothTemp ? FAN_ATK_MS[sm] : FAN_REL_MS[sm];
            int alpha = Math.min(256, (256 * dt) / (tau + dt));
            int prev = fanSmoothTemp;
            fanSmoothTemp += ((fast - fanSmoothTemp) * alpha) / 256;
            fanSlopeH = (fanSlopeH * 4 + ((fanSmoothTemp - prev) * 10000 / dt)) / 5;
            fanFastTemp = fast;
        }

        boolean emergency = in.tempFailsafe || fanSmoothTemp >= 920 || fast >= 950
                || cpuMaxDeci >= 1090 || gpuMaxDeci >= 920 || battDeci >= 450;
        boolean hard = emergency || fanSmoothTemp >= 880 || fast >= 910 || cpuMaxDeci >= 1060;

        boolean highLoad = loadCore >= 850 || loadGpu >= 850;
        if (highLoad) {
            if (fanLoadHighSince == 0L) fanLoadHighSince = now;
        } else {
            fanLoadHighSince = 0L;
        }
        boolean sustained = highLoad && fanLoadHighSince != 0L && now - fanLoadHighSince >= 5000L;

        // v14: Smooth thermal-slope pre-cooling (+3%..+8% early when >= 72 C and rising >= +0.8 C/s).
        int extra = 0;
        if (in.screenOn && fanSmoothTemp >= 720 && fanSlopeH >= 80) {
            extra = Math.min(80, 30 + (fanSlopeH - 80) / 2);
        } else if (sustained && fanSmoothTemp >= 680 && fanSlopeH > 8) {
            extra = Math.min(30, (fanSlopeH - 8) * 3 / 2);
        }
        fanPreRamp += (extra - fanPreRamp) / 4;
        if (fanPreRamp < 1) fanPreRamp = 0;

        int desired = FanCurve.dutyAt(curve, fanSmoothTemp / 10f) * 10 + fanPreRamp;
        if (hard && (emergency || fast >= 900)) {
            int fd = FanCurve.dutyAt(curve, fast / 10f) * 10;
            if (fd > desired) desired = fd;
        }
        if (emergency) desired = 1000;

        // v14: Charging-aware battery cushion (25%..35% floor when charging and batt >= 39 C).
        if (in.charging && battDeci >= 390 && in.screenOn) {
            int chgFloor = Math.min(350, 250 + (battDeci - 390) * 10 / 3);
            if (desired < chgFloor) desired = chgFloor;
        }
        // v14: Screen-off pocket sleep — park fan off unless genuinely hot (>= 75 C or batt >= 42 C).
        if (!in.screenOn && !emergency && fanSmoothTemp < 750 && battDeci < 420) {
            desired = 0;
        }
        desired = clampInt(desired, 0, 1000);

        if (!fanOn) {
            boolean dwellOk = now - fanLastStateChange >= FAN_MIN_OFF_MS;
            if (emergency || biasChanged || (dwellOk && desired >= 20)) {
                if (desired >= 20 || emergency) {
                    fanOn = true;
                    fanLastStateChange = now;
                    fanTarget10 = desired;
                    fanLastTargetMs = now;
                    fanLastTargetTemp = fanSmoothTemp;
                    fanTargetDir = 0;
                    fanLastDirMs = now - 60_000L;
                } else {
                    fanTarget10 = 0;
                }
            }
        } else {
            boolean dwellOk = now - fanLastStateChange >= FAN_MIN_ON_MS;
            if ((dwellOk || biasChanged) && !emergency && desired < 10) {
                fanOn = false;
                fanLastStateChange = now;
                fanTarget10 = 0;
                fanTargetDir = -1;
                fanLastDirMs = now;
                fanLastTargetMs = now;
            }
        }

        if (fanOn) {
            boolean update = false;
            boolean cooling = desired < fanTarget10 - FAN_DEADBAND_DUTY
                    && fanSmoothTemp <= fanLastTargetTemp - FAN_DEADBAND_TEMP;
            if (biasChanged) {
                update = true;
            } else if (hard) {
                if (fanLastTargetMs == 0L || now - fanLastTargetMs >= 1000L
                        || Math.abs(desired - fanTarget10) >= 100) {
                    update = true;
                }
            } else if (cooling && now - fanLastTargetMs >= 2000L) {
                update = true;
            } else if (fanLastTargetMs == 0L || now - fanLastTargetMs >= FAN_MIN_DWELL_MS) {
                if (Math.abs(desired - fanTarget10) >= FAN_DEADBAND_DUTY) {
                    int newDir = desired > fanTarget10 + 5 ? 1
                            : desired < fanTarget10 - 5 ? -1 : 0;
                    long guard = newDir < 0 ? FAN_COOL_GUARD_MS : FAN_REV_GUARD_MS;
                    if (!(newDir != 0 && fanTargetDir != 0 && newDir != fanTargetDir
                            && now - fanLastDirMs < guard)) {
                        update = true;
                    }
                }
            }
            if (update) {
                int newDir = desired > fanTarget10 + 5 ? 1
                        : desired < fanTarget10 - 5 ? -1 : 0;
                if (newDir != 0 && newDir != fanTargetDir) {
                    fanTargetDir = newDir;
                    fanLastDirMs = now;
                }
                fanTarget10 = desired;
                fanLastTargetMs = now;
                fanLastTargetTemp = fanSmoothTemp;
            }
        }

        int maxUp = emergency ? FAN_FAST_RISE_TENTHS_S
                : (hard ? FAN_HARD_RISE_TENTHS_S : FAN_RISE_TENTHS_S);
        int maxDown = FAN_FALL_TENTHS_S;
        if (!hard && fanSmoothTemp < 640 && fanApplied10 - fanTarget10 > 80) {
            maxDown = FAN_COOL_FALL_TENTHS_S;
        }
        if (!hard && fanSmoothTemp < 760 && fanApplied10 - fanTarget10 > 200) {
            maxDown = FAN_COOL_FALL_TENTHS_S;
        }
        if (!fanOn) maxDown = FAN_COOL_FALL_TENTHS_S;

        if (fanTarget10 > fanApplied10) {
            int step = Math.max(1, maxUp * dt / 1000);
            fanApplied10 = Math.min(fanTarget10, fanApplied10 + step);
        } else if (fanTarget10 < fanApplied10) {
            int step = Math.max(1, maxDown * dt / 1000);
            fanApplied10 = Math.max(fanTarget10, fanApplied10 - step);
        }
        fanApplied10 = clampInt(fanApplied10, 0, 1000);

        int outPct = Math.round(fanApplied10 / 10f);
        if (!fanOn && fanApplied10 < 10) outPct = 0;

        if (outPct != fanLastWrittenPct || biasChanged) {
            fanLastWrittenPct = outPct;
            return outPct;
        }
        return -1;
    }
}
