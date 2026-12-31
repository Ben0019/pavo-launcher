package com.ben.pavo;

/** Plain-Java checks for the fan logic. Run with tools/test/run.sh. */
public final class UnitTests {
    private static int failures;
    private static int checks;

    public static void main(String[] args) {
        fanTempGuard();
        fanCurveDuty();
        fanCurveValidation();
        controllerMedianUsesAllFiveSamples();
        controllerSpikeIsIgnored();
        controllerEarlySpikeIsRejected();
        controllerResetClearsSeed();
        controllerNonFiniteTemperatureIsSafe();
        controllerRiseAndFallAreRateLimited();
        controllerSeedKeepsCurrentDutyOnFirstTick();
        autoPerfTunerUiAndSleep();
        autoPerfTunerGame120HzAndThermal();
        autoPerfFanBiasCurves();
        fanStockVendorCurveParsing();
        fanStockFahrenheitAndMalformedPoints();
        fanCustomProfileMode();
        fanProfileRoundTrip();
        fanHoldAndPerAppCurves();
        tuneConfigValidation();
        perfProfilesPresets();
        autoPerfNoFpsGameBranch();
        touchMapModels();
        perfSamplerEmulatorGameParse();
        System.out.println(checks + " checks, " + failures + " failed");
        if (failures > 0) System.exit(1);
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    private static void fanTempGuard() {
        FanTempGuard g = new FanTempGuard();
        check(g.resolve(0f) == FanTempGuard.FAILSAFE_C,
                "no history: a failed read immediately uses the 75 C fail-safe");
        check(g.resolve(70f) == 70f, "a good read passes through");
        check(g.resolve(0f) == 70f, "a failed read holds the last good value");
        for (int i = 0; i < 4; i++) g.resolve(0f);
        check(g.resolve(0f) == FanTempGuard.FAILSAFE_C, "the sixth failure falls back to 75");
        check(g.resolve(55f) == 55f, "a good read recovers");
        check(g.resolve(Float.NaN) == 55f, "NaN holds the last good value");
        check(g.resolve(Float.POSITIVE_INFINITY) == 55f, "Infinity holds the last good value");
        g.reset();
        check(g.resolve(0f) == FanTempGuard.FAILSAFE_C, "reset without history uses fail-safe");
    }

    private static void fanCurveDuty() {
        check(FanCurve.dutyAt(FanCurve.DEFAULT, 20f) == 0, "below the first point");
        check(FanCurve.dutyAt(FanCurve.DEFAULT, 50f) == 12, "exact point");
        int mid = FanCurve.dutyAt(FanCurve.DEFAULT, 52.5f);
        check(mid >= 12 && mid <= 20, "interpolates between points");
        check(FanCurve.dutyAt(FanCurve.DEFAULT, 120f) == 100, "above the last point");
        int last = -1;
        boolean monotonic = true;
        for (float t = 30f; t <= 100f; t += 1f) {
            int d = FanCurve.dutyAt(FanCurve.DEFAULT, t);
            if (d < last) monotonic = false;
            last = d;
        }
        check(monotonic, "default curve never decreases with temperature");
        check(FanCurve.dutyAt(FanCurve.flat(40), 77f) == 40, "flat curve is flat");
        check(FanCurve.dutyAt(FanCurve.DEFAULT, Float.NaN) == 100,
                "NaN temperature uses the last/safe duty");
        check(FanCurve.dutyAt(FanCurve.DEFAULT, Float.POSITIVE_INFINITY) == 100,
                "Infinity temperature uses the last/safe duty");
    }

    private static void fanCurveValidation() {
        java.util.List<int[]> pts = FanCurve.points(
                "NaN:50,Infinity:Infinity,50:20,50:80,70:90,-5:95,50:150,50:40,60:60");
        check(pts.size() == 4 && pts.get(0)[0] == 50 && pts.get(0)[1] == 80
                        && pts.get(2)[0] == 70 && pts.get(2)[1] == 90
                        && pts.get(3)[0] == 100 && pts.get(3)[1] == 90,
                "parser rejects non-finite/out-of-range tokens, sorts and keeps max duplicate");
        check(FanCurve.dutyAt(
                        "NaN:50,Infinity:Infinity,50:20,50:80,70:90,-5:95,50:150,50:40,60:60",
                        55f) == 70,
                "deduplicated curve interpolates continuously");
        check(FanCurve.points("50:50").size() == FanCurve.points(FanCurve.DEFAULT).size(),
                "single-point curve falls back to default");
        check(FanCurve.ensureTerminal("70:40,50:10").equals("50:10,70:40,100:40"),
                "ensureTerminal sorts, de-duplicates and adds the 100 C stop");
        check(FanCurve.sanitizeCurve("bad", "60:20,70:30").equals("60:20,70:30,100:30"),
                "sanitizeCurve repairs with validated fallback");
        check(FanCurve.isValidCurve("50:10,60:20") && !FanCurve.isValidCurve("50:10"),
                "curve validity requires at least two valid points");
        check(FanCurve.dutyAt(FanCurve.sanitizeCurve("50:50", FanCurve.DEFAULT), 50f)
                        == FanCurve.dutyAt(FanCurve.DEFAULT, 50f),
                "single-point input falls back instead of becoming one point");
        check(FanCurve.points("50:10,50:80").size() == FanCurve.points(FanCurve.DEFAULT).size(),
                "duplicate-temperature-only curve falls back to two+ distinct points");
    }

    /** Regression: the window used to be filled in only three of five slots. */
    private static void controllerMedianUsesAllFiveSamples() {
        FanCurveController c = new FanCurveController();
        c.setResponse(FanCurveController.RESPONSE_SMOOTH);
        String curve = FanCurve.flat(50);
        long t = 1000;
        for (int i = 0; i < 5; i++) {
            c.next(curve, 80f, t);
            t += 500;
        }
        // One cool sample must not drag the filtered temperature down: the
        // median of 80,80,80,80,50 is 80. With three slots it was min(80,80,50).
        c.next(curve, 50f, t);
        check(c.filteredTemp() >= 79.9f,
                "one low sample is ignored by the five-sample median (got " + c.filteredTemp() + ")");
    }

    private static void controllerSpikeIsIgnored() {
        FanCurveController c = new FanCurveController();
        c.setResponse(FanCurveController.RESPONSE_SMOOTH);
        String curve = FanCurve.flat(30);
        long t = 1000;
        for (int i = 0; i < 6; i++) {
            c.next(curve, 60f, t);
            t += 500;
        }
        c.next(curve, 95f, t);
        check(c.filteredTemp() < 62f,
                "a single hot sample does not move the filtered temperature (got "
                        + c.filteredTemp() + ")");
    }

    private static void controllerRiseAndFallAreRateLimited() {
        FanCurveController up = new FanCurveController();
        up.setResponse(FanCurveController.RESPONSE_SMOOTH);
        up.seed(10);
        String hot = FanCurve.flat(100);
        long t = 1000;
        up.next(hot, 60f, t);           // first tick keeps the seeded duty
        t += 500;
        int duty = up.next(hot, 60f, t);
        check(duty >= 0 && duty <= 10 + 5,
                "SMOOTH climbs at most about 10 %/s (got " + duty + ")");

        FanCurveController down = new FanCurveController();
        down.setResponse(FanCurveController.RESPONSE_SMOOTH);
        down.seed(80);
        String cool = FanCurve.flat(20);
        t = 1000;
        down.next(cool, 40f, t);
        t += 500;
        int fall = down.next(cool, 40f, t);
        check(fall >= 80 - 3, "the fall is limited to about 5 %/s (got " + fall + ")");
    }

    private static void controllerEarlySpikeIsRejected() {
        FanCurveController c = new FanCurveController();
        c.setResponse(FanCurveController.RESPONSE_SMOOTH);
        String curve = FanCurve.flat(30);
        c.next(curve, 60f, 1000);
        c.next(curve, 95f, 1500);
        check(c.filteredTemp() < 62f,
                "a second-sample spike is rejected by the partial median (got "
                        + c.filteredTemp() + ")");
    }

    private static void controllerResetClearsSeed() {
        FanCurveController c = new FanCurveController();
        c.seed(30);
        c.reset();
        int duty = c.next(FanCurve.flat(70), 60f, 1000);
        check(duty == 70, "reset clears seeded so the next tick returns the curve duty");
        check(c.primed(), "reset leaves the controller ready to prime");
    }

    private static void controllerNonFiniteTemperatureIsSafe() {
        FanCurveController c = new FanCurveController();
        c.setResponse(FanCurveController.RESPONSE_SMOOTH);
        c.next(FanCurve.flat(50), 60f, 1000);
        c.next(FanCurve.flat(50), Float.POSITIVE_INFINITY, 1500);
        check(Float.isFinite(c.filteredTemp()) && !Float.isNaN(c.filteredTemp()),
                "Infinity raw sample cannot poison the filtered temperature");
        c.next(FanCurve.flat(50), 60f, 2000);
        c.next(FanCurve.flat(50), 60f, 2500);
        check(Float.isFinite(c.filteredTemp()) && c.filteredTemp() > 50f,
                "controller recovers after a non-finite sample");
    }

    private static void controllerSeedKeepsCurrentDutyOnFirstTick() {
        FanCurveController c = new FanCurveController();
        c.seed(35);
        check(c.next(FanCurve.flat(90), 70f, 1000) == -1,
                "the first tick after seeding keeps the current duty");
    }

    private static void autoPerfFanBiasCurves() {
        check(AutoPerfTuner.FAN_BIAS_SILENT.equals(
                        AutoPerfTuner.normalizeFanBias("silent")),
                "Silent is a valid Auto fan bias");
        check(AutoPerfTuner.FAN_BIAS_COOL.equals(
                        AutoPerfTuner.normalizeFanBias("cool")),
                "Cool is a valid Auto fan bias");
        check(AutoPerfTuner.FAN_BIAS_AUTO.equals(
                        AutoPerfTuner.normalizeFanBias("bogus")),
                "Unknown Auto fan bias falls back to Auto");
        int silent = FanCurve.dutyAt(
                AutoPerfTuner.fanCurveForBias(AutoPerfTuner.FAN_BIAS_SILENT), 80f);
        int auto = FanCurve.dutyAt(
                AutoPerfTuner.fanCurveForBias(AutoPerfTuner.FAN_BIAS_AUTO), 80f);
        int cool = FanCurve.dutyAt(
                AutoPerfTuner.fanCurveForBias(AutoPerfTuner.FAN_BIAS_COOL), 80f);
        check(silent < auto && auto < cool,
                "Auto fan biases are ordered Silent < Auto < Cool at 80 C ("
                        + silent + "/" + auto + "/" + cool + ")");
    }

    private static void fanStockVendorCurveParsing() {
        String xml = "<map><string name=\"fan_temp_control_curve_point_key\">"
                + "[{&quot;a&quot;:0,&quot;b&quot;:20},{&quot;a&quot;:25,&quot;b&quot;:20},"
                + "{&quot;a&quot;:45,&quot;b&quot;:20},{&quot;a&quot;:65,&quot;b&quot;:45},"
                + "{&quot;a&quot;:85,&quot;b&quot;:70},{&quot;a&quot;:105,&quot;b&quot;:100}]"
                + "</string></map>";
        String parsed = FanCurve.vendorStockCurveFromXml(xml);
        check(FanCurve.STOCK_DEFAULT.equals(parsed),
                "Odin default fan curve is read from vendor settings (" + parsed + ")");
        check(FanCurve.dutyAt(FanCurve.STOCK_DEFAULT, 65f) == 45,
                "Stock curve keeps the 65 C / 45% point");
        check(FanCurve.dutyAt(FanCurve.STOCK_DEFAULT, 100f) == 93,
                "Stock curve reaches 93% at the 100 C editor limit");
        String custom = "<string name=\"fan_temp_control_curve_point_key\">"
                + "[{&quot;a&quot;:0,&quot;b&quot;:10},{&quot;a&quot;:60,&quot;b&quot;:30},"
                + "{&quot;a&quot;:90,&quot;b&quot;:100}]</string>";
        String curve = FanCurve.vendorStockCurveFromXml(custom);
        check(curve != null && FanCurve.dutyAt(curve, 60f) == 30
                        && FanCurve.dutyAt(curve, 90f) == 100,
                "A user-edited Odin stock curve is parsed and sampled");
        check(FanCurve.dutyAt(curve, 75f) == 65,
                "Odin stock curve keeps its linear segments");
    }

    private static void fanCustomProfileMode() {
        check(FanProfile.MODE_CUSTOM != PerfTuner.FAN_SMART,
                "CUSTOM has its own fan profile mode");
        check(FanProfile.normalizeMode(FanProfile.MODE_CUSTOM) == FanProfile.MODE_CUSTOM,
                "CUSTOM survives profile normalization");
        check(FanProfile.isLoopMode(FanProfile.MODE_CUSTOM),
                "CUSTOM drives Pavo's fan loop");
        check(!FanProfile.isLoopMode(PerfTuner.FAN_SMART),
                "Untouched STOCK stays firmware-owned without a stock override");
    }

    private static void fanStockFahrenheitAndMalformedPoints() {
        java.util.List<int[]> shortF = new java.util.ArrayList<>();
        shortF.add(new int[]{32, 0});
        shortF.add(new int[]{68, 20});
        shortF.add(new int[]{104, 40});
        String parsed = FanCurve.sampleVendorPoints(shortF);
        check(parsed != null && FanCurve.dutyAt(parsed, 40f) == 40,
                "short Fahrenheit curve under 140 F is detected and converted");
        java.util.List<int[]> malformed = new java.util.ArrayList<>();
        malformed.add(null);
        malformed.add(new int[]{50, 20});
        check(FanCurve.sampleVendorPoints(malformed) == null,
                "malformed vendor points are skipped safely");
    }

    private static void fanProfileRoundTrip() {
        String custom = "50:33,65:47,72:68,100:88";
        FanProfile p = new FanProfile(FanProfile.MODE_CUSTOM, 55, 82, 73, custom, null);
        check(custom.equals(p.curve),
                "profile preserves sub-5-degree points without densifying");
        FanProfile q = FanProfile.decode(p.encode());
        check(q != null && q.mode == FanProfile.MODE_CUSTOM && q.manualPct == 55
                        && q.holdTargetC == 82 && q.holdDutyPct == 73
                        && custom.equals(q.curve),
                "profile round-trip preserves mode, manual, hold and curve");
        FanProfile s = new FanProfile(PerfTuner.FAN_SMART, 50, 65, 100,
                FanCurve.DEFAULT, "40:20,70:50,100:90");
        FanProfile sd = FanProfile.decode(s.encode());
        check(sd != null && sd.stockCurve != null
                        && sd.stockCurve.equals("40:20,70:50,100:90"),
                "profile round-trip preserves per-app stock curve");
        FanProfile legacy = FanProfile.decode("1|12|44|45:10,60:70");
        check(legacy != null && legacy.mode == FanProfile.MODE_CUSTOM
                        && legacy.manualPct == 44
                        && legacy.curve.equals("45:10,60:70,100:70"),
                "legacy profile decodes and normalizes its curve");
        check(FanProfile.decode("99|4|50|65|100|-|30:0,100:100") == null,
                "unknown profile version rejected");
        check(FanProfile.decode("3|99|50|65|100|-|30:0,100:100") == null,
                "unknown profile mode rejected");
        check(FanProfile.decode("3|12|50|65|100|-|50:10") == null,
                "corrupt profile curve rejected");
        check(FanProfile.decode("3|12|50|65|100|bad|30:0,100:100") == null,
                "corrupt profile stock curve rejected");
        check(FanProfile.normalizeMode(99) == PerfTuner.FAN_SMART
                        && FanProfile.normalizeMode(7) == PerfTuner.FAN_SMART,
                "unknown/retired modes normalize to STOCK");
        FanProfile clamped = new FanProfile(FanProfile.MODE_HOLD, 5, 200, 150,
                FanCurve.DEFAULT, null);
        check(clamped.manualPct == 10 && clamped.holdTargetC == 95
                        && clamped.holdDutyPct == 100,
                "profile clamps manual, hold target and hold duty");
    }

    private static void fanHoldAndPerAppCurves() {
        check(FanCurve.holdDisplayCurve(80, 55).equals(FanCurve.holdFlatCurve(80, 55)),
                "HOLD graph and controller use the same flat+guard curve");
        check(FanCurve.holdServiceCurve(null, 80, 55).equals(FanCurve.holdFlatCurve(80, 55)),
                "HOLD service curve matches the display curve");
        String h = FanCurve.holdFlatCurve(70, 40);
        check(FanCurve.dutyAt(h, 30f) == 40 && FanCurve.dutyAt(h, 70f) == 40
                        && FanCurve.dutyAt(h, 80f) == 90 && FanCurve.dutyAt(h, 90f) == 100,
                "HOLD stays flat at target duty then guards 5 %/C above target");
        check(FanCurve.dutyAt(FanCurve.holdFlatCurve(95, 50), 100f) == 75,
                "HOLD target range extends to 95 C with bounded guard");
        FanProfile custom = new FanProfile(FanProfile.MODE_CUSTOM, 50, 65, 100,
                "45:25,70:60,100:100", null);
        check(FanCurve.managedCurve(null, custom, true).equals(custom.curve),
                "per-app CUSTOM uses its own profile curve");
        FanProfile hold = new FanProfile(FanProfile.MODE_HOLD, 50, 72, 35,
                FanCurve.DEFAULT, null);
        check(FanCurve.managedCurve(null, hold, true)
                        .equals(FanCurve.holdFlatCurve(72, 35)),
                "per-app HOLD uses its own target/duty");
        FanProfile stockOff = new FanProfile(PerfTuner.FAN_SMART, 50, 65, 100,
                FanCurve.DEFAULT, null);
        check(FanCurve.managedCurve(null, stockOff, true) == null,
                "per-app untouched STOCK stays firmware-owned");
        FanProfile stockOn = new FanProfile(PerfTuner.FAN_SMART, 50, 65, 100,
                FanCurve.DEFAULT, "40:20,70:50,100:90");
        check(FanCurve.managedCurve(null, stockOn, true).equals("40:20,70:50,100:90"),
                "per-app edited STOCK uses its saved stock curve");
        FanProfile high = new FanProfile(PerfTuner.FAN_HIGH, 50, 65, 100,
                FanCurve.DEFAULT, null);
        check(FanCurve.managedCurve(null, high, true).equals(FanCurve.flat(100)),
                "HIGH resolves to full duty through the managed curve");
    }

    private static PerfTuner.State tunerState(int[] eff, int effMin, int effFloor,
                                              String effGov, String[] effGovs,
                                              int[] perf, int perfMin, int perfFloor,
                                              String perfGov, String[] perfGovs,
                                              int[] gpu, int gpuMax, int gpuMin) {
        PerfTuner.State s = new PerfTuner.State();
        PerfTuner.Cpu e = new PerfTuner.Cpu();
        e.freqs = eff;
        e.min = effMin;
        e.max = eff[eff.length - 1];
        e.floorMin = effFloor;
        e.governor = effGov;
        e.governors = effGovs;
        PerfTuner.Cpu p = new PerfTuner.Cpu();
        p.freqs = perf;
        p.min = perfMin;
        p.max = perf[perf.length - 1];
        p.floorMin = perfFloor;
        p.governor = perfGov;
        p.governors = perfGovs;
        PerfTuner.Gpu g = new PerfTuner.Gpu();
        g.freqs = gpu;
        g.max = gpuMax;
        g.min = gpuMin;
        g.governor = "msm-adreno-tz";
        s.efficiency = e;
        s.performance = p;
        s.gpu = g;
        return s;
    }

    private static void tuneConfigValidation() {
        TuneConfig c = new TuneConfig();
        c.p0Max = 2400000;
        c.p0Min = 1000000;
        c.p6Max = 3200000;
        c.p6Min = 1200000;
        c.gpuMax = 800000000;
        c.gpuMin = 300000000;
        c.p0Gov = "walt";
        c.p6Gov = "schedutil";
        c.fanMode = PerfTuner.FAN_SMART;
        c.fanPct = 60;
        c.fanSpeed = 25000;
        c.performanceMode = 1;
        c.profile = PerfProfiles.CUSTOM;
        check(c.isUsable(), "valid TuneConfig is usable");
        TuneConfig d = TuneConfig.decode(c.encode());
        check(d != null && d.p0Max == c.p0Max && d.p6Gov.equals("schedutil")
                        && d.profile.equals(PerfProfiles.CUSTOM)
                        && d.performanceMode == 1 && d.fanPct == 60,
                "TuneConfig encode/decode round-trip preserves clocks and per-cluster governor");
        check(TuneConfig.decode(c.encode() + "|extra") == null,
                "TuneConfig rejects trailing fields");
        check(TuneConfig.decode("1|0|0|walt|3200000|1200000|walt|800000000|300000000|4|60|25000|1|CUSTOM") == null,
                "TuneConfig rejects zero maxima");
        check(TuneConfig.decode("1|2400000|3000000|walt|3200000|1200000|walt|800000000|300000000|4|60|25000|1|CUSTOM") == null,
                "TuneConfig rejects min greater than max");
        check(TuneConfig.decode("1|2400000|1000000|walt|3200000|1200000|walt|800000000|300000000|4|60|25000|9|CUSTOM") == null,
                "TuneConfig rejects invalid performance mode");
        check(TuneConfig.decode("1|2400000|1000000|walt|3200000|1200000|walt|800000000|300000000|4|60|25000|1|BOGUS") == null,
                "TuneConfig rejects unknown profile");
        int[] eff = {500000, 1000000, 1500000, 2000000, 2500000};
        int[] perf = {1000000, 1500000, 2000000, 2500000};
        int[] gpu = {300000000, 500000000, 800000000};
        PerfTuner.State s = tunerState(eff, 1000000, 500000, "walt",
                new String[]{"walt", "schedutil"}, perf, 1000000, 1000000,
                "walt", new String[]{"walt", "schedutil"}, gpu, 800000000, 300000000);
        TuneConfig n = new TuneConfig();
        n.p0Max = 2400000;
        n.p0Min = 900000;
        n.p6Max = 1900000;
        n.p6Min = 1100000;
        n.gpuMax = 600000000;
        n.gpuMin = 350000000;
        n.p0Gov = "performance";
        n.p6Gov = "schedutil";
        n.profile = PerfProfiles.CUSTOM;
        check(n.normalizeForState(s), "config normalizes against live tables");
        check(n.p0Max == 2000000 && n.p0Min == 1000000
                        && n.p6Max == 1500000 && n.gpuMax == 500000000
                        && n.gpuMin == 500000000,
                "normalizeForState snaps max down and min up safely");
        check("walt".equals(n.p0Gov) && "schedutil".equals(n.p6Gov),
                "normalizeForState replaces unsupported governor and keeps cluster-specific one");
        TuneConfig stock = TuneConfig.systemDefaults(s, PerfTuner.FAN_SMART, 50,
                0, PerfProfiles.STOCK);
        check(stock.p0Max == 2500000 && stock.p6Max == 2500000
                        && stock.p0Min == 500000 && stock.gpuMax == 800000000,
                "systemDefaults uses full CPU/GPU ranges");
    }

    private static void perfProfilesPresets() {
        int[] eff = {384000, 1000000, 1500000, 2000000, 2500000, 3000000};
        int[] perf = {1000000, 1500000, 2000000, 2500000, 3000000};
        int[] gpu = {300000000, 500000000, 800000000, 1000000000};
        PerfTuner.State s = tunerState(eff, 1500000, 384000, "walt",
                new String[]{"walt", "schedutil"}, perf, 1500000, 1000000,
                "schedutil", new String[]{"walt", "schedutil"}, gpu, 1000000000, 500000000);
        PerfProfiles.Spec small = PerfProfiles.get(PerfProfiles.SMALL, s);
        check(small != null && small.p0Max == 2000000 && small.p6Max == 2000000,
                "SMALL lands on supported steps below fraction");
        check(small != null && small.p0Min == 1500000 && small.p6Min == 1500000,
                "SMALL preserves a valid current minimum");
        check(small != null && "walt".equals(small.p0Gov) && "schedutil".equals(small.p6Gov),
                "preset preserves each cluster's own governor");
        PerfProfiles.Spec stock = PerfProfiles.get(PerfProfiles.STOCK, s);
        check(stock != null && stock.p0Max == 3000000 && stock.p6Max == 3000000
                        && stock.gpuMax == 1000000000,
                "STOCK uses full supported maxima");
        check(PerfProfiles.get(PerfProfiles.CUSTOM, s) == null
                        && PerfProfiles.get("bogus", s) == null,
                "unknown/CUSTOM profile names are rejected");
        PerfTuner.State desc = tunerState(new int[]{3000000, 2000000, 1000000, 3000000},
                1000000, 1000000, "walt", new String[]{"walt"},
                new int[]{3000000, 2000000, 1000000}, 1000000, 1000000, "walt",
                new String[]{"walt"}, gpu, 1000000000, 300000000);
        PerfProfiles.Spec d = PerfProfiles.get(PerfProfiles.SMALL, desc);
        check(d != null && d.p0Max > 0 && d.p0Max <= 3000000,
                "preset handles unsorted/duplicate CPU tables safely");
    }

    private static void autoPerfNoFpsGameBranch() {
        AutoPerfTuner t = new AutoPerfTuner();
        AutoPerfTuner.Tables tables = autoTables();
        AutoPerfTuner.Sample sample = new AutoPerfTuner.Sample();
        sample.cpuTemp = sample.cpuPkgTemp = sample.cpuMaxTemp = 68f;
        sample.gpuTemp = 66f;
        sample.effCur = 3_000_000;
        sample.perfCur = 3_600_000;
        sample.gpuCur = 900_000_000;
        sample.fanDuty = 0;
        sample.fanPeriod = 100;
        AutoPerfTuner.Input in = new AutoPerfTuner.Input();
        in.screenOn = true;
        in.foregroundGame = true;
        in.liveFps = 0;
        in.displayRefreshHz = 120;
        in.effLoad = 85;
        in.perfLoad = 85;
        in.effMaxCoreLoad = 90;
        in.perfMaxCoreLoad = 90;
        in.gpuBusy = 90;
        in.fanBias = AutoPerfTuner.FAN_BIAS_AUTO;
        AutoPerfTuner.Decision d = null;
        long ts = 10_000L;
        for (int i = 0; i < 3; i++) {
            d = t.step(tables, sample, in, ts);
            ts += 500L;
        }
        check(d != null && d.gameMode,
                "foreground game with no FPS telemetry remains in game mode");
        check(d != null && !"UI".equals(d.bottleneck) && !"sleep".equals(d.bottleneck),
                "game with no FPS does not fall through to UI branch (" + (d == null ? "null" : d.bottleneck) + ")");
        check(d != null && d.gpuCapHz > 550_000_000,
                "game with no FPS keeps game-level GPU ceiling (" + (d == null ? 0 : d.gpuCapHz) + ")");
    }

    private static AutoPerfTuner.Tables autoTables() {
        AutoPerfTuner.Tables t = new AutoPerfTuner.Tables();
        t.eff = new AutoPerfTuner.Cluster();
        t.eff.freqs = new int[]{384_000, 556_800, 748_800, 960_000, 1_152_000,
                1_363_200, 1_555_200, 1_785_600, 1_996_800, 2_227_200, 2_400_000,
                2_745_600, 2_918_400, 3_072_000, 3_321_600, 3_532_800};
        t.perf = new AutoPerfTuner.Cluster();
        t.perf.freqs = new int[]{1_017_600, 1_209_600, 1_401_600, 1_689_600,
                1_958_400, 2_246_400, 2_438_400, 2_649_600, 2_841_600, 3_072_000,
                3_283_200, 3_513_600, 3_801_600, 4_089_600, 4_204_800, 4_320_000};
        t.gpuFreqs = new int[]{160_000_000, 222_000_000, 342_000_000, 389_000_000,
                443_000_000, 525_000_000, 607_000_000, 660_000_000, 734_000_000,
                832_000_000, 900_000_000, 967_000_000, 1_050_000_000, 1_100_000_000};
        return t;
    }

    private static void autoPerfTunerUiAndSleep() {
        AutoPerfTuner t = new AutoPerfTuner();
        AutoPerfTuner.Tables tables = autoTables();
        AutoPerfTuner.Sample sample = new AutoPerfTuner.Sample();
        sample.cpuTemp = sample.cpuPkgTemp = sample.cpuMaxTemp = 55f;
        sample.gpuTemp = 52f;
        sample.effCur = 1_200_000;
        sample.perfCur = 1_500_000;
        sample.gpuCur = 443_000_000;
        sample.fanDuty = 0;
        sample.fanPeriod = 100;
        AutoPerfTuner.Input in = new AutoPerfTuner.Input();
        in.liveFps = 0;
        in.displayRefreshHz = 120;
        in.foregroundGame = false;
        in.effLoad = in.perfLoad = 5;
        in.effMaxCoreLoad = in.perfMaxCoreLoad = 5;
        in.gpuBusy = 5;
        in.screenOn = true;
        in.fanBias = AutoPerfTuner.FAN_BIAS_AUTO;

        // UI ready starts at snappy v15 ceilings (~2.45/2.53 GHz / 550 MHz) and fan off at 55 C.
        AutoPerfTuner.Decision d = t.step(tables, sample, in, 10_000L);
        check(!d.gameMode, "UI app stays out of game mode");
        check(d.effCapKhz <= 2_457_600 && d.perfCapKhz <= 2_841_600
                        && d.gpuCapHz <= 832_000_000,
                "UI ready uses balanced ceilings (" + d.effCapKhz + "/" + d.perfCapKhz + "/" + d.gpuCapHz + ")");
        check(d.fanTargetDuty == 0, "Fan stays at 0% at 55 C");

        // After 2 s of static screen (fps < 5, low load), drops to ultra-lean static standby.
        d = t.step(tables, sample, in, 12_500L);
        check(d.effCapKhz <= 1_459_200 && d.perfCapKhz <= 1_536_000
                        && d.gpuCapHz <= 350_000_000,
                "Static screen drops to ultra-lean standby (" + d.effCapKhz + "/" + d.perfCapKhz + "/" + d.gpuCapHz + ")");

        // Single-core background spike (17% cluster avg, 100% 1-core) must NOT burst above UI ready.
        in.liveFps = 60;
        in.effLoad = 17;
        in.effMaxCoreLoad = 100;
        d = t.step(tables, sample, in, 13_000L);
        check(d.effCapKhz <= 2_457_600,
                "Single-core background spike does not burst above UI ready (" + d.effCapKhz + ")");

        // Screen off drops to pocket sleep ceilings.
        in.screenOn = false;
        d = t.step(tables, sample, in, 14_000L);
        check(d.effCapKhz <= 1_651_200 && d.perfCapKhz <= 1_766_400
                        && d.gpuCapHz <= 350_000_000,
                "Screen off drops to lean sleep caps (" + d.effCapKhz + "/" + d.perfCapKhz + "/" + d.gpuCapHz + ")");
    }

    private static void autoPerfTunerGame120HzAndThermal() {
        AutoPerfTuner t = new AutoPerfTuner();
        AutoPerfTuner.Tables tables = autoTables();
        AutoPerfTuner.Sample sample = new AutoPerfTuner.Sample();
        sample.cpuTemp = sample.cpuPkgTemp = sample.cpuMaxTemp = 65f;
        sample.gpuTemp = 62f;
        sample.effCur = 2_200_000;
        sample.perfCur = 2_600_000;
        sample.gpuCur = 832_000_000;
        sample.fanDuty = 0;
        sample.fanPeriod = 100;

        AutoPerfTuner.Input in = new AutoPerfTuner.Input();
        in.displayRefreshHz = 120;
        in.foregroundGame = true;
        in.liveFps = 98;
        in.liveFpsDeci = 980;
        in.low1Fps = 92;
        in.effLoad = 45;
        in.effMaxCoreLoad = 55;
        in.perfLoad = 55;
        in.perfMaxCoreLoad = 65;
        in.gpuBusy = 92;
        in.screenOn = true;
        in.fanBias = AutoPerfTuner.FAN_BIAS_AUTO;

        // Entering game mode at 98 FPS targets 120 FPS and boosts cap-saturated GPU immediately.
        AutoPerfTuner.Decision d1 = t.step(tables, sample, in, 10_000L);
        check(d1.gameMode, "Foreground game enters game mode immediately");
        check(d1.targetFps == 120, "High FPS on 120 Hz display sets 120 FPS target (got " + d1.targetFps + ")");
        check(d1.gpuCapHz > 832_000_000, "Cap-saturated GPU-bound FPS miss boosts GPU cap (" + d1.gpuCapHz + ")");

        // Sustained 87 C trims 1 OPP at a time smoothly (no cliff) and ramps fan up.
        sample.cpuTemp = sample.cpuPkgTemp = 87f;
        sample.cpuMaxTemp = 96f;
        sample.gpuTemp = 86f;
        AutoPerfTuner.Decision dHot = d1;
        for (long ts = 11_000L; ts <= 26_000L; ts += 500L) {
            dHot = t.step(tables, sample, in, ts);
        }
        check(dHot.thermalLimited, "Sustained 87 C engages v15 thermal trim");
        check(dHot.gpuCapHz < d1.gpuCapHz,
                "Thermal trim steps GPU down smoothly (" + dHot.gpuCapHz + " < " + d1.gpuCapHz + ")");
        check(dHot.fanTargetDuty >= 30, "Hot SoC ramps fan target up (" + dHot.fanTargetDuty + "%)");

        // Cool down to 55 C: fan shuts cleanly back down to 0%.
        sample.cpuTemp = sample.cpuPkgTemp = sample.cpuMaxTemp = 55f;
        sample.gpuTemp = 52f;
        in.liveFps = 120;
        in.liveFpsDeci = 1200;
        in.low1Fps = 118;
        in.effLoad = in.effMaxCoreLoad = 20;
        in.perfLoad = in.perfMaxCoreLoad = 20;
        in.gpuBusy = 20;
        AutoPerfTuner.Decision dCool = dHot;
        for (long ts = 26_500L; ts <= 70_000L; ts += 500L) {
            dCool = t.step(tables, sample, in, ts);
        }
        check(dCool.fanTargetDuty == 0,
                "Cooldown to 55 C drops fan target cleanly to 0% (got " + dCool.fanTargetDuty + "%)");
    }
    private static void touchMapModels() {
        java.util.List<TouchTarget> bad = TouchTarget.decode("304:NaN:0.5:0.05:1:0");
        check(bad.size() == TouchTarget.defaults().size(),
                "corrupt touch layout falls back to defaults");
        java.util.List<TouchTarget> unknown = TouchTarget.decode("999999:0.5:0.5:0.05:0.5:0");
        check(unknown.size() == TouchTarget.defaults().size(),
                "unknown-only touch layout falls back to defaults");
        java.util.List<TouchTarget> clamped = TouchTarget.decode("304:2:2:9:5:0");
        check(clamped.size() == 1, "valid touch target decodes");
        if (clamped.size() == 1) {
            TouchTarget t = clamped.get(0);
            check(t.x >= 0f && t.x <= 1f && t.y >= 0f && t.y <= 1f,
                    "touch target coordinates stay in bounds");
            check(Float.isFinite(t.radius) && t.radius >= TouchTarget.MIN_RADIUS
                    && t.radius <= TouchTarget.MAX_RADIUS,
                    "touch target radius clamps to valid range");
            check(t.alpha >= 0f && t.alpha <= 1f, "touch target alpha clamps to valid range");
        }
        TouchStick stick = TouchStick.decode("NaN:NaN:NaN");
        check(Float.isFinite(stick.x) && Float.isFinite(stick.y) && Float.isFinite(stick.radius),
                "touch stick rejects non-finite values");
        check(TouchCombo.decode("304:304:0.5:0.5:0.1:1:0").isEmpty(),
                "touch combo rejects duplicate buttons");
        check(TouchCombo.decode("304:305:NaN:0.5:0.1:1:0").isEmpty(),
                "touch combo rejects NaN coordinates");
        check(TouchCombo.decode("304:305:0.5:0.5:0.1:0.5:0").size() == 1,
                "valid touch combo decodes");
        check(TouchTarget.decode("").isEmpty(), "empty target preference is preserved");
        check(TouchTarget.decode(null).size() == TouchTarget.defaults().size(),
                "missing target preference uses defaults");
    }

    private static void perfSamplerEmulatorGameParse() {
        try {
            PerfSampler sampler = new PerfSampler();
            PerfStats stats = new PerfStats();
            java.lang.reflect.Method parse = PerfSampler.class.getDeclaredMethod(
                    "parseFpsLatency", PerfStats.class, String.class,
                    boolean.class, long.class, long.class);
            parse.setAccessible(true);
            long now = 10_000_000_000L;
            StringBuilder out = new StringBuilder();
            out.append("TOKEN:test\n");
            out.append("APP:com.ludashi.benchmark/com.winlator.cmod.XServerDisplayActivity\n");
            out.append("GAME:Need for Speed Most Wanted Vanilla+ Edition\n");
            out.append("RSS:603280\n");
            out.append("LAYER:SurfaceView[com.ludashi.benchmark/com.winlator.cmod.XServerDisplayActivity](BLAST)#1\n");
            out.append("16666667\n");
            for (int i = 0; i < 40; i++) {
                long t = now - (40 - i) * 16_666_667L;
                out.append(t).append('\t').append(t).append('\t').append(t).append('\n');
            }
            parse.invoke(sampler, stats, out.toString(), true, now, 3_500_000_000L);
            check("Need for Speed Most Wanted Vanilla+ Edition".equals(stats.gameLabel),
                    "PerfSampler reads Winplay guest game title");
            check("com.ludashi.benchmark".equals(stats.targetPkg)
                    && "com.winlator.cmod.XServerDisplayActivity".equals(stats.targetCls),
                    "PerfSampler keeps emulator host package/activity");
            check(stats.appRamKb == 603280L, "PerfSampler parses aggregated app RSS");
            check(stats.fpsValid && stats.fps >= 55 && stats.fps <= 65,
                    "PerfSampler parses SurfaceFlinger latency FPS (got " + stats.fps + ")");
            PerfStats missing = new PerfStats();
            parse.invoke(sampler, missing,
                    "TOKEN:x\nAPP:/\nLAYER:SurfaceView[bad]#1\n16666667\n", true, now, 1_000_000L);
            check(missing.gameLabel == null && !missing.fpsValid,
                    "missing top activity clears game target and does not report FPS");
        } catch (Throwable t) {
            check(false, "PerfSampler parse test threw " + t);
        }
    }
}
