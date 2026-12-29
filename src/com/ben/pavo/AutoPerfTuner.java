package com.ben.pavo;

import java.util.Arrays;

/**
 * System-wide closed-loop Auto performance &amp; fan controller.
 *
 * <p>Designed for global Android use rather than a single fixed PC game:
 * <ul>
 * <li><b>UI / non-game apps:</b> leaves CPU/GPU ceilings uncapped (full stock
 *     max, bounded only by the smooth thermal envelope) so Android's WALT,
 *     Adreno-TZ, and touch-boost keep scrolling and app launches instant.</li>
 * <li><b>Games &amp; sustained 3D workloads:</b> starts from device-agnostic
 *     table fractions (70% eff / 65% perf / 75% GPU), tracks the real display
 *     refresh rate (60/90/120 Hz) as the upper FPS target, and uses fast
 *     proportional step-ups when a rail is actually bottlenecked paired with
 *     slow headroom glide-downs once FPS is locked.</li>
 * <li><b>Thermal &amp; battery envelope:</b> maps smoothed SoC + junction +
 *     battery temperature smoothly to per-rail ceiling limits with hysteresis
 *     so thermal protection and performance boosting never fight each other.</li>
 * <li><b>Fan control:</b> delegates to Pavo's shared {@link FanCurveController}
 *     (5-sample median, 3 s warm-up, seeded start, Silent/Auto/Cool curves).</li>
 * </ul>
 *
 * <p>Pure JVM logic: no Android calls, so the state machine is unit-tested.
 */
final class AutoPerfTuner {
    // Thermal envelope thresholds (smoothed max of CPU / GPU sensors, in C).
    static final float THERMAL_SOFT_C = 78f;
    static final float THERMAL_MID_C = 84f;
    static final float THERMAL_HARD_C = 90f;
    static final float THERMAL_HYST_C = 2.0f;
    static final float JUNCTION_SOFT_C = 98f;
    static final float JUNCTION_HARD_C = 106f;
    static final float BATT_PRESSURE_C = 43.5f;
    static final float BATT_CHARGING_PRESSURE_C = 42.0f;

    /** Warm-up window after start before writing fan duties (matches FanEngine). */
    static final long FAN_WARMUP_MS = 3000L;
    static final long FAN_WRITE_INTERVAL_MS = 1000L;

    /** Status display default for TDP proxy compatibility. */
    static final float DEFAULT_TDP_BUDGET = 52f;

    // Fan curves for Silent, Auto, and Cool bias modes (35-100 C in 5 C steps).
    static final String AUTO_FAN_CURVE_SILENT =
            "35:0,40:0,45:0,50:0,55:0,60:0,65:0,70:0,75:5,80:10,85:15,90:25,95:35,100:65";
    static final String AUTO_FAN_CURVE =
            "35:0,40:0,45:0,50:0,55:0,60:0,65:0,70:5,75:10,80:20,85:35,90:50,95:70,100:100";
    static final String AUTO_FAN_CURVE_COOL =
            "35:0,40:0,45:0,50:0,55:0,60:0,65:5,70:15,75:25,80:45,85:70,90:95,95:100,100:100";

    static final String FAN_BIAS_SILENT = "silent";
    static final String FAN_BIAS_AUTO = "auto";
    static final String FAN_BIAS_COOL = "cool";
    static final String[] FAN_BIAS_IDS = {
            FAN_BIAS_SILENT, FAN_BIAS_AUTO, FAN_BIAS_COOL
    };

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
        /** Optional deci-FPS (e.g. 598 = 59.8 FPS); 0 falls back to liveFps * 10. */
        public int liveFpsDeci;
        public int low1Fps;
        /** Explicit target FPS, or 0 to use displayRefreshHz with auto cap-detection. */
        public int targetFps;
        /** Active display refresh rate (60/90/120 Hz); 0 defaults to 60. */
        public int displayRefreshHz;
        /** True when the foreground package is a recognized game or emulator. */
        public boolean foregroundGame;
        /** Per-cluster CPU busy percent (0-100), or -1 when unknown. */
        public int effLoad = -1;
        public int perfLoad = -1;
        /** Highest single-core busy percent in each cluster, or -1 when unknown. */
        public int effMaxCoreLoad = -1;
        public int perfMaxCoreLoad = -1;
        /** KGSL GPU busy percent (0-100), or -1 when unknown. */
        public int gpuBusy = -1;
        /** Sensor-failsafe guarded hottest temperature; 0 falls back to sample temps. */
        public float guardedTemp;
        public boolean tempFailsafe;
        public boolean tempDegraded;
        public float batteryTemp;
        public boolean charging;
        /** PowerManager thermal status (0 none .. 6 shutdown), or -1 when unknown. */
        public int thermalStatus = -1;
        public boolean screenOn = true;
        /** Optional user ceilings (0 = device top). */
        public int effCeilingKhz;
        public int perfCeilingKhz;
        public int gpuCeilingHz;
        public float tdpBudget;
        public int startEffKhz, startPerfKhz, startGpuHz;
        public float initialTdpBudget;
        public boolean frameGenActive;
        public int presentedFps;
        /** Selected Auto fan bias mode: silent, auto, or cool. */
        public String fanBias = FAN_BIAS_AUTO;
        /** FanCurveController response index (default SMOOTH = 2). */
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
        /** Duty percent to write now, or -1 when the current fan duty still fits. */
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

    // ---- State ----
    private boolean initialized;
    private boolean split;
    private int[] effFreqs = new int[0];
    private int[] perfFreqs = new int[0];
    private int[] gpuFreqs = new int[0];

    private int effIdx, perfIdx, gpuIdx, gpuMinIdx;
    private int effFloor, perfFloor, gpuFloor;
    private int lastEffCap, lastPerfCap, lastGpuCap, lastGpuMin;

    // Mode tracking
    private boolean inGameMode;
    private long heavyRenderSince;
    private long idleExitSince;

    // Thermal filter (5-sample median + asymmetric low-pass)
    private final float[] tempRing = new float[5];
    private int tempCount;
    private float tempFast, tempSmoothed, tempSlope;
    private long lastTickMs;
    private int thermalTier; // 0 = cool, 1 = soft, 2 = mid, 3 = hard

    // Load smoothing (0..1000 permille)
    private boolean loadInit;
    private int effAvgS, effMaxS, perfAvgS, perfMaxS, gpuLoadS;

    // FPS tracking (deci-FPS)
    private int fpsSmooth;
    private int fpsTarget = 600;
    private int lastMaxTarget = 60;
    private final int[] fpsRing = new int[6];
    private int fpsRingN, fpsRingI, fpsJitter;
    private long capDetectSince;
    private int capDetectCandidate;
    private long stableSince;
    private long uiBurstUntilMs;
    private long lastUpMs, lastDownMs;

    // Unified fan controller
    private final FanCurveController fanController = new FanCurveController();
    private boolean fanStarted;
    private long fanStartMs;
    private long lastFanWriteMs;
    private String lastFanBias = FAN_BIAS_AUTO;

    private String reason = "initializing";

    void reset() {
        initialized = false;
        split = false;
        effFreqs = new int[0];
        perfFreqs = new int[0];
        gpuFreqs = new int[0];
        effIdx = perfIdx = gpuIdx = gpuMinIdx = 0;
        effFloor = perfFloor = gpuFloor = 0;
        lastEffCap = lastPerfCap = lastGpuCap = lastGpuMin = -1;
        inGameMode = false;
        heavyRenderSince = 0L;
        idleExitSince = 0L;
        Arrays.fill(tempRing, 0f);
        tempCount = 0;
        tempFast = tempSmoothed = tempSlope = 0f;
        lastTickMs = 0L;
        thermalTier = 0;
        loadInit = false;
        effAvgS = effMaxS = perfAvgS = perfMaxS = gpuLoadS = 0;
        fpsSmooth = 0;
        fpsTarget = 600;
        lastMaxTarget = 60;
        Arrays.fill(fpsRing, 0);
        fpsRingN = fpsRingI = fpsJitter = 0;
        capDetectSince = 0L;
        capDetectCandidate = 0;
        stableSince = 0L;
        uiBurstUntilMs = 0L;
        lastUpMs = lastDownMs = 0L;
        fanController.reset();
        fanStarted = false;
        fanStartMs = 0L;
        lastFanWriteMs = 0L;
        lastFanBias = FAN_BIAS_AUTO;
        reason = "initializing";
    }

    // ---- Helpers ----

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** Largest OPP index whose frequency <= cap, or 0 if none fits. */
    private static int idxForCap(int[] freqs, int cap) {
        if (freqs == null || freqs.length == 0) return 0;
        int idx = 0;
        for (int i = 0; i < freqs.length; i++) {
            if (freqs[i] <= cap) idx = i;
        }
        return idx;
    }

    /** OPP index at a fraction (0..1) of the rail's top frequency. */
    private static int idxForFraction(int[] freqs, float fraction) {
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

    private void initTables(Tables tables, Input in, long now) {
        initialized = true;
        split = tables.perf != null && tables.perf != tables.eff
                && tables.perf.freqs != null && tables.perf.freqs.length > 0;
        effFreqs = tables.eff != null && tables.eff.freqs != null ? tables.eff.freqs : new int[0];
        perfFreqs = split ? tables.perf.freqs : new int[0];
        gpuFreqs = tables.gpuFreqs != null ? tables.gpuFreqs : new int[0];

        effFloor = idxForFraction(effFreqs, 0.45f);
        perfFloor = split ? idxForFraction(perfFreqs, 0.45f) : 0;
        gpuFloor = idxForFraction(gpuFreqs, 0.36f);

        // Start at lean UI ceilings (bursts immediately to 100% on heavy app/scroll demand).
        effIdx = idxForFraction(effFreqs, 0.58f);
        perfIdx = split ? idxForFraction(perfFreqs, 0.56f) : 0;
        gpuIdx = idxForFraction(gpuFreqs, 0.48f);
        gpuMinIdx = 0;

        int maxTarget = resolveMaxTarget(in);
        lastMaxTarget = maxTarget;
        fpsTarget = maxTarget * 10;
        lastTickMs = now;
        lastUpMs = now - 60_000L;
        lastDownMs = now - 60_000L;
        reason = "UI stock";
    }

    private void seedGameStart(Input in, long now) {
        effIdx = in.startEffKhz > 0
                ? clampInt(idxForCap(effFreqs, in.startEffKhz), effFloor, Math.max(0, effFreqs.length - 1))
                : idxForFraction(effFreqs, 0.70f);
        if (split) {
            perfIdx = in.startPerfKhz > 0
                    ? clampInt(idxForCap(perfFreqs, in.startPerfKhz), perfFloor, Math.max(0, perfFreqs.length - 1))
                    : idxForFraction(perfFreqs, 0.65f);
        }
        gpuIdx = in.startGpuHz > 0
                ? clampInt(idxForCap(gpuFreqs, in.startGpuHz), gpuFloor, Math.max(0, gpuFreqs.length - 1))
                : idxForFraction(gpuFreqs, 0.75f);
        gpuMinIdx = 0;
        stableSince = 0L;
        capDetectSince = 0L;
        capDetectCandidate = 0;
        fpsRingN = fpsRingI = fpsJitter = 0;
        fpsTarget = resolveMaxTarget(in) * 10;
        lastUpMs = now - 10_000L;
        lastDownMs = now - 10_000L;
    }

    private static int resolveMaxTarget(Input in) {
        if (in.targetFps > 0) return in.targetFps;
        if (in.displayRefreshHz >= 30) return in.displayRefreshHz;
        return 60;
    }

    private void updateTemperature(Sample sample, Input in, long now, int dtMs) {
        float cpuPkg = sample.cpuPkgTemp > 0f ? sample.cpuPkgTemp : sample.cpuTemp;
        float hot = Math.max(cpuPkg, sample.gpuTemp);
        if (hot <= 0f && in.guardedTemp > 0f) hot = in.guardedTemp;
        if (hot <= 0f) hot = 40f;

        for (int i = tempRing.length - 1; i > 0; i--) tempRing[i] = tempRing[i - 1];
        tempRing[0] = hot;
        if (tempCount < tempRing.length) tempCount++;
        float[] tmp = Arrays.copyOf(tempRing, tempCount);
        Arrays.sort(tmp);
        tempFast = (tempCount & 1) == 1 ? tmp[tempCount / 2]
                : (tmp[tempCount / 2 - 1] + tmp[tempCount / 2]) * 0.5f;

        if (tempSmoothed <= 0f) {
            tempSmoothed = tempFast;
            tempSlope = 0f;
        } else {
            float tauMs = tempFast > tempSmoothed ? 4000f : 9000f;
            float alpha = Math.min(1f, dtMs / (tauMs + dtMs));
            float prev = tempSmoothed;
            tempSmoothed += (tempFast - tempSmoothed) * alpha;
            float inst = (tempSmoothed - prev) / Math.max(0.05f, dtMs / 1000f);
            tempSlope = tempSlope * 0.8f + inst * 0.2f;
        }

        float junction = sample.cpuMaxTemp > 0f ? sample.cpuMaxTemp : cpuPkg;
        boolean battHot = in.batteryTemp >= BATT_PRESSURE_C
                || (in.charging && in.batteryTemp >= BATT_CHARGING_PRESSURE_C);
        boolean hardSignal = !in.bypassHardLimit && (tempSmoothed >= THERMAL_HARD_C
                || junction >= JUNCTION_HARD_C
                || battHot
                || in.thermalStatus >= 4
                || in.tempFailsafe);
        boolean midSignal = !in.bypassSoftThrottle && tempSmoothed >= THERMAL_MID_C;
        boolean softSignal = !in.bypassSoftThrottle
                && (tempSmoothed >= THERMAL_SOFT_C || junction >= JUNCTION_SOFT_C);

        // Hysteresis prevents bouncing between thermal tiers.
        if (hardSignal) {
            thermalTier = 3;
        } else if (thermalTier == 3 && !in.bypassHardLimit
                && (tempSmoothed >= THERMAL_HARD_C - THERMAL_HYST_C
                        || junction >= JUNCTION_HARD_C - 3f)) {
            thermalTier = 3;
        } else if (midSignal) {
            thermalTier = 2;
        } else if (thermalTier >= 2 && !in.bypassSoftThrottle
                && tempSmoothed >= THERMAL_MID_C - THERMAL_HYST_C) {
            thermalTier = 2;
        } else if (softSignal) {
            thermalTier = 1;
        } else if (thermalTier >= 1 && !in.bypassSoftThrottle
                && (tempSmoothed >= THERMAL_SOFT_C - THERMAL_HYST_C
                        || junction >= JUNCTION_SOFT_C - 3f)) {
            thermalTier = 1;
        } else {
            thermalTier = 0;
        }
    }

    private int thermalMaxIdx(int[] freqs, float softFrac, float midFrac, float hardFrac,
                              int userCeiling, boolean eco, float ecoFrac) {
        if (freqs == null || freqs.length == 0) return 0;
        int limit = freqs.length - 1;
        if (userCeiling > 0) limit = Math.min(limit, idxForCap(freqs, userCeiling));
        if (eco) limit = Math.min(limit, idxForFraction(freqs, ecoFrac));
        if (thermalTier == 1) limit = Math.min(limit, idxForFraction(freqs, softFrac));
        else if (thermalTier == 2) limit = Math.min(limit, idxForFraction(freqs, midFrac));
        else if (thermalTier >= 3) limit = Math.min(limit, idxForFraction(freqs, hardFrac));
        return clampInt(limit, 0, freqs.length - 1);
    }

    // ---- Main tick ----

    Decision step(Tables tables, Sample sample, Input in, long now) {
        if (tables == null || sample == null || in == null || !tables.hasClocks()) {
            return new Decision(0, 0, 0, 0, false, false, false, -1, 0,
                    "no clocks", "unknown", tempSmoothed, tempFast, tempSlope,
                    fpsSmooth / 10f, in != null ? in.liveFps : 0, in != null ? in.low1Fps : 0,
                    in != null ? resolveMaxTarget(in) : 60,
                    false, false, false, false, 0f, DEFAULT_TDP_BUDGET);
        }
        if (!initialized) initTables(tables, in, now);

        int dtMs = lastTickMs == 0L ? 300 : clampInt((int) (now - lastTickMs), 50, 3000);
        lastTickMs = now;
        updateTemperature(sample, in, now, dtMs);

        // Smooth CPU and GPU utilization (0..1000 permille).
        boolean hasEff = in.effLoad >= 0;
        boolean hasPerf = in.perfLoad >= 0;
        boolean hasGpu = in.gpuBusy >= 0;
        int rawEff = hasEff ? permille(in.effLoad) : effAvgS;
        int rawEffMax = in.effMaxCoreLoad >= 0 ? permille(in.effMaxCoreLoad) : rawEff;
        int rawPerf = hasPerf ? permille(in.perfLoad) : perfAvgS;
        int rawPerfMax = in.perfMaxCoreLoad >= 0 ? permille(in.perfMaxCoreLoad) : rawPerf;
        int rawGpu = hasGpu ? permille(in.gpuBusy) : gpuLoadS;
        if (!loadInit) {
            if (hasEff || hasPerf || hasGpu) {
                effAvgS = rawEff; effMaxS = rawEffMax;
                perfAvgS = rawPerf; perfMaxS = rawPerfMax;
                gpuLoadS = rawGpu;
                loadInit = true;
            }
        } else {
            if (hasEff) {
                effAvgS = smoothIir(effAvgS, rawEff, dtMs, rawEff > effAvgS ? 350 : 1500);
                effMaxS = smoothIir(effMaxS, rawEffMax, dtMs, rawEffMax > effMaxS ? 350 : 1500);
            }
            if (hasPerf) {
                perfAvgS = smoothIir(perfAvgS, rawPerf, dtMs, rawPerf > perfAvgS ? 350 : 1500);
                perfMaxS = smoothIir(perfMaxS, rawPerfMax, dtMs, rawPerfMax > perfMaxS ? 350 : 1500);
            }
            if (hasGpu) {
                gpuLoadS = smoothIir(gpuLoadS, rawGpu, dtMs, rawGpu > gpuLoadS ? 350 : 1500);
            }
        }
        int effDemand = Math.max(effAvgS, effMaxS);
        int perfDemand = Math.max(perfAvgS, perfMaxS);
        int cpuDemand = Math.max(effDemand, perfDemand);
        int gpuLoad = Math.max(gpuLoadS, rawGpu);

        // FPS tracking in deci-FPS.
        int fpsCur = !in.screenOn ? 0
                : (in.liveFpsDeci > 0 ? in.liveFpsDeci : Math.max(0, in.liveFps) * 10);
        fpsSmooth = fpsSmooth == 0 ? fpsCur : smoothIir(fpsSmooth, fpsCur, dtMs, 450);
        if (fpsCur >= 150) {
            fpsRing[fpsRingI] = fpsCur;
            fpsRingI = (fpsRingI + 1) % fpsRing.length;
            if (fpsRingN < fpsRing.length) fpsRingN++;
            int lo = fpsCur, hi = fpsCur;
            for (int i = 0; i < fpsRingN; i++) {
                if (fpsRing[i] < lo) lo = fpsRing[i];
                if (fpsRing[i] > hi) hi = fpsRing[i];
            }
            fpsJitter = hi - lo;
        } else {
            fpsRingN = 0;
            fpsJitter = 0;
        }

        // Foreground-aware mode selection:
        // 1) Screen off -> sleep
        // 2) Known game/emulator OR sustained game load (GPU >= 40%, or GPU >= 20% + CPU >= 70%
        //    with FPS >= 15 for 3 s) -> gameMode
        // 3) Otherwise -> lean UI mode (with instant burst on heavy CPU demand)
        boolean sustained3d = in.screenOn && fpsCur >= 150
                && (gpuLoad >= 400 || (gpuLoad >= 200 && cpuDemand >= 700));
        if (sustained3d) {
            if (heavyRenderSince == 0L) heavyRenderSince = now;
        } else {
            heavyRenderSince = 0L;
        }
        boolean wantGame = in.screenOn && (in.foregroundGame
                || (heavyRenderSince != 0L && now - heavyRenderSince >= 3000L));
        if (wantGame) {
            idleExitSince = 0L;
            if (!inGameMode) {
                inGameMode = true;
                seedGameStart(in, now);
            }
        } else if (inGameMode) {
            if (!in.screenOn) {
                inGameMode = false;
                idleExitSince = 0L;
            } else if (gpuLoad < 250 && cpuDemand < 500) {
                if (idleExitSince == 0L) idleExitSince = now;
                if (now - idleExitSince >= 2000L) {
                    inGameMode = false;
                    idleExitSince = 0L;
                }
            } else {
                idleExitSince = 0L;
            }
        }

        // Compute smooth thermal & user ceilings per rail.
        int effMaxAllowed = thermalMaxIdx(effFreqs, 0.95f, 0.78f, 0.60f,
                in.effCeilingKhz, in.ecoMode, 0.65f);
        int perfMaxAllowed = split ? thermalMaxIdx(perfFreqs, 0.82f, 0.64f, 0.50f,
                in.perfCeilingKhz, in.ecoMode, 0.68f) : 0;
        int gpuMaxAllowed = thermalMaxIdx(gpuFreqs, 1.00f, 0.78f, 0.60f,
                in.gpuCeilingHz, in.ecoMode, 0.85f);

        // Update FPS target (honors displayRefreshHz up to 120 Hz!).
        int maxTarget = resolveMaxTarget(in);
        if (maxTarget != lastMaxTarget) {
            lastMaxTarget = maxTarget;
            fpsTarget = maxTarget * 10;
            capDetectSince = 0L;
            capDetectCandidate = 0;
        }
        boolean autoTarget = in.targetFps <= 0;
        if (!autoTarget) {
            fpsTarget = in.targetFps * 10;
        } else if (inGameMode && fpsCur >= 150) {
            boolean notStruggling = gpuLoad < 800 && cpuDemand < 800;
            int detected = detectInternalCap(fpsCur, maxTarget);
            if (detected > 0 && detected * 10 < maxTarget * 10
                    && notStruggling && fpsRingN >= 4 && fpsJitter <= 30) {
                if (capDetectCandidate != detected) {
                    capDetectCandidate = detected;
                    capDetectSince = now;
                } else if (now - capDetectSince >= 2500L) {
                    fpsTarget = detected * 10;
                }
            } else {
                capDetectCandidate = 0;
                capDetectSince = 0L;
                if (fpsCur > fpsTarget + 30 || (!notStruggling && fpsTarget < maxTarget * 10)) {
                    fpsTarget = maxTarget * 10;
                }
            }
        } else {
            fpsTarget = maxTarget * 10;
            capDetectCandidate = 0;
            capDetectSince = 0L;
        }

        // ---- Clock decision ----
        boolean sensorBoostOk = !in.tempDegraded && !in.tempFailsafe;
        if (!in.screenOn) {
            effIdx = idxForFraction(effFreqs, 0.45f);
            if (split) perfIdx = idxForFraction(perfFreqs, 0.42f);
            gpuIdx = idxForFraction(gpuFreqs, 0.35f);
            gpuMinIdx = 0;
            reason = "sleep";
        } else if (!inGameMode) {
            // Non-game UI / library / video: keep lean ceilings that defeat vendor
            // benchmark/boost pins, while bursting instantly to full max on real CPU load.
            if (sensorBoostOk && (Math.max(effDemand, rawEffMax) >= 750
                    || Math.max(perfDemand, rawPerfMax) >= 750)) {
                uiBurstUntilMs = now + 2000L;
            }
            if (now < uiBurstUntilMs) {
                effIdx = effMaxAllowed;
                if (split) perfIdx = perfMaxAllowed;
                gpuIdx = Math.min(gpuMaxAllowed, idxForFraction(gpuFreqs, 0.65f));
                gpuMinIdx = 0;
                reason = "UI burst";
            } else {
                effIdx = Math.min(effMaxAllowed, idxForFraction(effFreqs, 0.58f));
                if (split) perfIdx = Math.min(perfMaxAllowed, idxForFraction(perfFreqs, 0.56f));
                gpuIdx = Math.min(gpuMaxAllowed, idxForFraction(gpuFreqs, 0.48f));
                gpuMinIdx = 0;
                reason = thermalTier > 0 ? "UI thermal cap" : "UI lean";
            }
        } else {
            stepGameClocks(sample, in, now, effDemand, perfDemand, cpuDemand, gpuLoad,
                    effMaxAllowed, perfMaxAllowed, gpuMaxAllowed,
                    hasEff, hasPerf, hasGpu, fpsCur, sensorBoostOk);
        }

        // Enforce thermal/user ceilings and valid bounds.
        if (effFreqs.length > 0) effIdx = clampInt(effIdx, 0, effMaxAllowed);
        if (split && perfFreqs.length > 0) perfIdx = clampInt(perfIdx, 0, perfMaxAllowed);
        if (gpuFreqs.length > 0) {
            gpuIdx = clampInt(gpuIdx, 0, gpuMaxAllowed);
            int maxGpuMin = thermalTier >= 2 ? 0 : Math.min(gpuIdx, idxForFraction(gpuFreqs, 0.65f));
            gpuMinIdx = clampInt(gpuMinIdx, 0, maxGpuMin);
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

        // ---- Unified fan control via FanCurveController ----
        int fanOut = stepFan(sample, in, now);
        boolean fanChanged = fanOut >= 0;
        String activeCurve = fanCurveForBias(normalizeFanBias(in.fanBias));
        int fanTargetDuty = FanCurve.dutyAt(activeCurve,
                in.tempFailsafe ? FanTempGuard.FAILSAFE_C : tempSmoothed);

        boolean thermalLimited = thermalTier > 0;
        boolean loading = inGameMode && fpsCur > 0 && fpsCur < 150;
        String bottleneck;
        if (!in.screenOn) {
            bottleneck = "sleep";
        } else if (!inGameMode) {
            bottleneck = thermalLimited ? "thermal" : "UI";
        } else if (thermalLimited) {
            bottleneck = "thermal";
        } else if (gpuLoad >= cpuDemand + 80 && gpuLoad >= 450) {
            bottleneck = "GPU";
        } else if (cpuDemand >= gpuLoad + 80 && cpuDemand >= 450) {
            bottleneck = "CPU";
        } else if (Math.max(gpuLoad, cpuDemand) >= 550) {
            bottleneck = "balanced";
        } else {
            bottleneck = "light";
        }

        int actualEff = sample.effCur > 0 ? sample.effCur : effCap;
        int actualPerf = sample.perfCur > 0 ? sample.perfCur : perfCap;
        int actualGpu = sample.gpuCur > 0 ? sample.gpuCur : gpuCap;
        float tdpLoad = tdpProxy(actualEff, actualPerf, actualGpu,
                gpuLoad, effDemand, perfDemand);

        return new Decision(effCap, perfCap, gpuCap, gpuMin,
                inGameMode, inGameMode, inGameMode && fpsCur > 0 && fpsCur < fpsTarget - 20,
                fanOut, fanTargetDuty, reason, bottleneck,
                tempSmoothed, tempFast, tempSlope,
                fpsSmooth / 10f, in.liveFps, in.low1Fps, fpsTarget / 10,
                clockChanged, fanChanged, thermalLimited, loading,
                tdpLoad, DEFAULT_TDP_BUDGET);
    }

    private void stepGameClocks(Sample sample, Input in, long now,
                                int effDemand, int perfDemand, int cpuDemand, int gpuLoad,
                                int effMaxAllowed, int perfMaxAllowed, int gpuMaxAllowed,
                                boolean hasEff, boolean hasPerf, boolean hasGpu,
                                int fpsCur, boolean sensorBoostOk) {
        int capEff = effFreqs.length > 0 ? effFreqs[effIdx] : 0;
        int capPerf = split && perfFreqs.length > 0 ? perfFreqs[perfIdx] : 0;
        int capGpu = gpuFreqs.length > 0 ? gpuFreqs[gpuIdx] : 0;

        // Only treat a rail as cap-saturated when cur is near cap AND load is actually high
        // (avoids vendor floor boosts at 20% load blocking glide-down).
        boolean effSat = capEff > 0 && sample.effCur >= (int) (capEff * 0.88f)
                && (!hasEff || effDemand >= 600);
        boolean perfSat = capPerf > 0 && sample.perfCur >= (int) (capPerf * 0.88f)
                && (!hasPerf || perfDemand >= 600);
        boolean gpuSat = capGpu > 0 && sample.gpuCur >= (int) (capGpu * 0.88f)
                && (!hasGpu || gpuLoad >= 600);

        int missMargin = fpsTarget >= 900 ? 40 : 20;
        int lockMargin = fpsTarget >= 900 ? 25 : 15;
        boolean low1Drop = in.low1Fps > 0 && in.low1Fps * 10 < fpsTarget - Math.max(80, fpsTarget * 15 / 100);
        boolean fpsJittery = (fpsRingN >= 4 && fpsJitter > (fpsTarget >= 900 ? 55 : 35)) || low1Drop;
        boolean fpsMiss = fpsCur > 0 && fpsCur < fpsTarget - missMargin;
        boolean fpsLocked = fpsCur >= fpsTarget - lockMargin;

        if (fpsMiss || fpsJittery) {
            stableSince = 0L;
            if (!sensorBoostOk) {
                reason = "sensor guard";
                return;
            }
            long boostInterval = (fpsCur < fpsTarget - 100) ? 300L : 450L;
            if (now - lastUpMs < boostInterval) return;

            int deficit = Math.max(0, fpsTarget - fpsCur);
            int step = deficit >= 120 ? 3 : (deficit >= 50 ? 2 : 1);
            boolean boosted = false;

            boolean gpuNeed = gpuFreqs.length > 0 && gpuIdx < gpuMaxAllowed
                    && ((hasGpu && gpuLoad >= 750) || (!hasGpu && gpuSat) || gpuSat);
            boolean perfNeed = split && perfFreqs.length > 0 && perfIdx < perfMaxAllowed
                    && ((hasPerf && perfDemand >= 750) || (!hasPerf && perfSat) || perfSat);
            boolean effNeed = effFreqs.length > 0 && effIdx < effMaxAllowed
                    && ((hasEff && effDemand >= 750) || (!hasEff && effSat) || effSat);

            if (gpuNeed && (!perfNeed || gpuLoad >= perfDemand)) {
                gpuIdx = Math.min(gpuMaxAllowed, gpuIdx + step);
                boosted = true;
                reason = "boost GPU";
            }
            if (perfNeed) {
                perfIdx = Math.min(perfMaxAllowed, perfIdx + step);
                boosted = true;
                reason = gpuNeed ? "boost CPU+GPU" : "boost Perf";
            }
            if (effNeed && (!perfNeed || effDemand >= 820)) {
                effIdx = Math.min(effMaxAllowed, effIdx + Math.min(2, step));
                boosted = true;
                if (!perfNeed && !gpuNeed) reason = "boost Eff";
            }
            // If GPU is busy on a miss but Adreno-TZ isn't reaching the ceiling, nudge GPU min up.
            if (!boosted && gpuFreqs.length > 0 && hasGpu && gpuLoad >= 720
                    && !gpuSat && thermalTier < 2) {
                int maxMin = Math.min(gpuIdx, idxForFraction(gpuFreqs, 0.65f));
                int curGi = sample.gpuCur > 0 ? idxForCap(gpuFreqs, sample.gpuCur) : gpuMinIdx;
                int nextMin = Math.min(maxMin, Math.max(gpuMinIdx, curGi) + 1);
                if (nextMin > gpuMinIdx) {
                    gpuMinIdx = nextMin;
                    boosted = true;
                    reason = "raise GPU min";
                }
            }
            if (boosted) {
                lastUpMs = now;
            } else if (thermalTier > 0) {
                reason = "thermal ceiling";
            } else {
                reason = "FPS hold";
            }
        } else if (fpsLocked) {
            if (stableSince == 0L) stableSince = now;
            // Slow glide-down once FPS has been locked smoothly for >= 3 s.
            if (now - stableSince >= 3000L && now - lastDownMs >= 1500L && now - lastUpMs >= 2500L) {
                int wantPerf = (!hasPerf || perfDemand < 350) ? perfFloor
                        : (sample.perfCur > 0
                                ? Math.max(perfFloor, idxForCap(perfFreqs, sample.perfCur) + 2)
                                : perfFloor);
                int wantEff = (!hasEff || effDemand < 350) ? effFloor
                        : (sample.effCur > 0
                                ? Math.max(effFloor, idxForCap(effFreqs, sample.effCur) + 2)
                                : effFloor);
                int wantGpu = (hasGpu && gpuLoad < 400) ? gpuFloor
                        : (sample.gpuCur > 0
                                ? Math.max(gpuFloor, idxForCap(gpuFreqs, sample.gpuCur) + 1)
                                : gpuFloor);
                boolean trimmed = false;
                if (gpuMinIdx > 0 && (!hasGpu || gpuLoad < 550)) {
                    gpuMinIdx--;
                    trimmed = true;
                }
                if (split && perfFreqs.length > 0 && perfIdx > wantPerf
                        && (!hasPerf || perfDemand < 600) && !perfSat) {
                    perfIdx--;
                    trimmed = true;
                }
                if (effFreqs.length > 0 && effIdx > wantEff
                        && (!hasEff || effDemand < 600) && !effSat) {
                    effIdx--;
                    trimmed = true;
                }
                if (gpuFreqs.length > 0 && gpuIdx > wantGpu
                        && (!hasGpu || gpuLoad < 600) && !gpuSat) {
                    gpuIdx--;
                    trimmed = true;
                }
                if (trimmed) {
                    lastDownMs = now;
                    reason = "FPS locked (glide)";
                } else {
                    reason = thermalTier > 0 ? "thermal ceiling" : "FPS locked";
                }
            } else {
                reason = thermalTier > 0 ? "thermal ceiling" : "FPS locked";
            }
        } else {
            // Loading screen or hysteresis band between miss and lock: hold steady.
            reason = fpsCur == 0 ? "game idle" : "FPS hold";
        }
    }

    private int stepFan(Sample sample, Input in, long now) {
        String activeBias = normalizeFanBias(in.fanBias);
        String curve = fanCurveForBias(activeBias);
        fanController.setResponse(in.fanResponse);

        if (!fanStarted) {
            fanStarted = true;
            fanStartMs = now;
            lastFanBias = activeBias;
            int currentDuty = sample.fanPercent();
            if (currentDuty >= 0) fanController.seed(currentDuty);
            return -1;
        }
        boolean biasChanged = !activeBias.equals(lastFanBias);
        lastFanBias = activeBias;

        float sensorC = in.tempFailsafe ? FanTempGuard.FAILSAFE_C
                : (sample.cpuMaxTemp > 0f || sample.gpuTemp > 0f
                        ? Math.max(sample.cpuMaxTemp, sample.gpuTemp)
                        : tempSmoothed);
        // Feed every tick into the 5-sample median, but hold writes during the 3 s warm-up
        // (unless the user explicitly switched Silent/Auto/Cool bias or hit emergency temp).
        int duty = fanController.next(curve, sensorC, now);
        if (!biasChanged && !in.tempFailsafe && tempFast < THERMAL_HARD_C
                && now - fanStartMs < FAN_WARMUP_MS) {
            return -1;
        }
        if (biasChanged && duty < 0) {
            duty = FanCurve.dutyAt(curve, Math.max(tempSmoothed, sensorC));
        }
        if (duty >= 0 && (biasChanged || now - lastFanWriteMs >= FAN_WRITE_INTERVAL_MS)) {
            lastFanWriteMs = now;
            return duty;
        }
        return -1;
    }

    private static int detectInternalCap(int fpsDeci, int maxTarget) {
        if (fpsDeci >= 875 && fpsDeci <= 925 && maxTarget > 90) return 90;
        if (fpsDeci >= 575 && fpsDeci <= 625 && maxTarget > 60) return 60;
        if (fpsDeci >= 385 && fpsDeci <= 415 && maxTarget > 40) return 40;
        if (fpsDeci >= 285 && fpsDeci <= 315 && maxTarget > 30) return 30;
        return 0;
    }
}
