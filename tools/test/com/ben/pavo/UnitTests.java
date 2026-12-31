package com.ben.pavo;

/** Plain-Java checks for the fan logic. Run with tools/test/run.sh. */
public final class UnitTests {
    private static int failures;
    private static int checks;

    public static void main(String[] args) {
        fanTempGuard();
        fanCurveDuty();
        controllerMedianUsesAllFiveSamples();
        controllerSpikeIsIgnored();
        controllerRiseAndFallAreRateLimited();
        controllerSeedKeepsCurrentDutyOnFirstTick();
        autoPerfTunerUiAndSleep();
        autoPerfTunerGame120HzAndThermal();
        autoPerfFanBiasCurves();
        fanStockVendorCurveParsing();
        fanCustomProfileMode();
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
        check(g.resolve(0f) == 40f, "no history: a failed read counts as 40");
        check(g.resolve(70f) == 70f, "a good read passes through");
        check(g.resolve(0f) == 70f, "a failed read holds the last good value");
        for (int i = 0; i < 3; i++) g.resolve(0f);
        check(g.resolve(0f) == 70f, "five failures still hold the last value");
        check(g.resolve(0f) == FanTempGuard.FAILSAFE_C, "the sixth failure falls back to 75");
        check(g.resolve(55f) == 55f, "a good read recovers");
        check(g.resolve(0f) == 55f, "failure count restarts after a good read");
        g.reset();
        check(g.resolve(0f) == 40f, "reset forgets the last value");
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
}
