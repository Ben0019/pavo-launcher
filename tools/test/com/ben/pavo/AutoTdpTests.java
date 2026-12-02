package com.ben.pavo;

import static com.ben.pavo.UnitTests.check;

/** Rule-by-rule checks for AutoTdpController. */
final class AutoTdpTests {
    private static final int TARGET = 60;

    static void run() {
        tripTrimsEverything();
        thermalCeilingTrimsTheHotSide();
        invalidFpsHolds();
        harvestNeedsSteadyFps();
        harvestPicksTheIdlestDomain();
        headroomHarvestsWithoutASteadyWindow();
        belowTargetRaisesTheBusiestDomain();
        undoRestoresTheTrimAndRatchetsTheFloor();
        cooldownAfterUndo();
        floorsAreNeverCrossed();
        raiseIsBlockedNearTheThermalCeiling();
        stallRaisesEverything();
        resetRestoresTheCeilings();
        undoIsNotUsedForThermalTrims();
    }

    /** Three domains, ten entries each (1000..10000); ceiling is the top entry. */
    static AutoTdpController controller(int target, int bias) {
        int[][] tables = new int[3][10];
        for (int d = 0; d < 3; d++) {
            for (int i = 0; i < 10; i++) tables[d][i] = (i + 1) * 1000;
        }
        AutoTdpController c = new AutoTdpController(new AutoTdpParams(), target, bias);
        c.configure(tables, new int[]{9, 9, 9}, new int[]{0, 0, 0});
        return c;
    }

    static AutoTdpController.Inputs in(int fps, boolean valid, float cpuT, float gpuT,
                                       float uEff, float uPerf, float uGpu) {
        AutoTdpController.Inputs i = new AutoTdpController.Inputs();
        i.fps = fps;
        i.fpsValid = valid;
        i.cpuTempC = cpuT;
        i.gpuTempC = gpuT;
        i.util[AutoTdpController.EFF] = uEff;
        i.util[AutoTdpController.PERF] = uPerf;
        i.util[AutoTdpController.GPU] = uGpu;
        return i;
    }

    static AutoTdpController.Inputs ok(int fps) {
        return in(fps, true, 60f, 60f, 50f, 50f, 50f);
    }

    /** Feed steady on-target FPS until the first harvest happens; returns that decision. */
    private static AutoTdpController.Decision untilFirstHarvest(AutoTdpController c,
                                                                AutoTdpController.Inputs i) {
        for (int n = 0; n < 12; n++) {
            AutoTdpController.Decision d = c.step(i);
            if (d.rule == AutoTdpController.Rule.HARVEST) return d;
        }
        return null;
    }

    private static void tripTrimsEverything() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        AutoTdpController.Decision d = c.step(in(60, true, 91f, 70f, 50f, 50f, 50f));
        check(d.rule == AutoTdpController.Rule.TRIP, "trip: rule");
        check(d.index[0] == 8 && d.index[1] == 8 && d.index[2] == 8, "trip: every domain one step down");
    }

    private static void thermalCeilingTrimsTheHotSide() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        // GPU is the hotter side and above the 84 C balanced ceiling.
        AutoTdpController.Decision d = c.step(in(60, true, 70f, 85f, 90f, 90f, 40f));
        check(d.rule == AutoTdpController.Rule.THERMAL, "thermal: rule");
        check(d.index[2] == 8, "thermal: the hot GPU is trimmed");
        check(d.index[0] == 9 && d.index[1] == 9, "thermal: CPU clusters untouched");
        // CPU hotter: the busier CPU cluster goes down, not the GPU.
        AutoTdpController c2 = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        AutoTdpController.Decision d2 = c2.step(in(60, true, 86f, 70f, 30f, 80f, 90f));
        check(d2.index[1] == 8 && d2.index[2] == 9, "thermal: hotter CPU trims its busiest cluster");
    }

    private static void invalidFpsHolds() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        AutoTdpController.Decision d = c.step(in(0, false, 60f, 60f, 50f, 50f, 50f));
        check(d.rule == AutoTdpController.Rule.INVALID && !d.changed, "invalid fps: hold, nothing changes");
    }

    private static void harvestNeedsSteadyFps() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        int[] wobble = {60, 64, 58, 61, 57, 63, 59, 62};
        boolean harvested = false;
        for (int fps : wobble) {
            if (c.step(ok(fps)).rule == AutoTdpController.Rule.HARVEST) harvested = true;
        }
        check(!harvested, "harvest: not while fps swings by more than the steady spread");
        AutoTdpController c2 = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        check(untilFirstHarvest(c2, ok(60)) != null, "harvest: happens once fps is steady on target");
    }

    private static void harvestPicksTheIdlestDomain() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        AutoTdpController.Decision d = untilFirstHarvest(c, in(60, true, 60f, 60f, 80f, 20f, 70f));
        check(d != null && d.index[1] == 8 && d.index[0] == 9 && d.index[2] == 9,
                "harvest: trims the domain with the lowest utilisation");
    }

    private static void headroomHarvestsWithoutASteadyWindow() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        boolean harvested = false;
        int[] noisyHigh = {75, 90, 70, 100, 68, 95, 72, 88};
        for (int fps : noisyHigh) {
            if (c.step(ok(fps)).rule == AutoTdpController.Rule.HARVEST) harvested = true;
        }
        check(harvested, "harvest: well above target it trims even when fps is noisy");
    }

    private static void belowTargetRaisesTheBusiestDomain() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        // Settle with the two CPU clusters lowered and the GPU at its ceiling.
        for (int n = 0; n < 14; n++) c.step(in(60, true, 60f, 60f, 10f, 15f, 70f));
        int[] lowered = c.caps();
        check(lowered[0] < 9 && lowered[1] < 9 && lowered[2] == 9, "raise setup: CPU clusters were lowered");
        // Below target: an undo of the last trim may come first; the raise that follows
        // must go to the busiest raisable domain (PERF at 90 %).
        AutoTdpController.Decision d = null;
        int[] pre = null;
        for (int n = 0; n < 8; n++) {
            pre = c.caps();
            d = c.step(in(50, true, 60f, 60f, 40f, 90f, 95f));
            if (d.rule == AutoTdpController.Rule.RAISE) break;
        }
        check(d != null && d.rule == AutoTdpController.Rule.RAISE, "raise: happens when fps is below the low band");
        check(d != null && pre != null && d.index[1] == pre[1] + 1 && d.index[0] == pre[0],
                "raise: the busiest raisable domain goes up first");
    }

    private static void undoRestoresTheTrimAndRatchetsTheFloor() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        AutoTdpController.Decision h = untilFirstHarvest(c, in(60, true, 60f, 60f, 80f, 20f, 70f));
        check(h != null && h.index[1] == 8, "undo setup: PERF was trimmed");
        AutoTdpController.Decision d = c.step(ok(50));
        check(d.rule == AutoTdpController.Rule.UNDO && d.index[1] == 9, "undo: the trim is reverted");
        check(c.floorOf(1) == 9, "undo: the floor is ratcheted to the restored cap");
        // With the floor in place the same domain is never trimmed again.
        boolean trimmedAgain = false;
        for (int n = 0; n < 30; n++) {
            AutoTdpController.Decision x = c.step(in(60, true, 60f, 60f, 80f, 20f, 70f));
            if (x.index[1] < 9) trimmedAgain = true;
        }
        check(!trimmedAgain, "undo: a ratcheted domain stays at its floor");
    }

    private static void cooldownAfterUndo() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        untilFirstHarvest(c, ok(60));
        c.step(ok(50)); // undo
        int harvestsInCooldown = 0;
        for (int n = 0; n < 3; n++) {
            if (c.step(ok(60)).rule == AutoTdpController.Rule.HARVEST) harvestsInCooldown++;
        }
        check(harvestsInCooldown == 0, "cooldown: no harvest for three steps after an undo");
    }

    private static void floorsAreNeverCrossed() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        int lowest = 99;
        for (int n = 0; n < 200; n++) {
            c.step(ok(100)); // endless headroom
            for (int d = 0; d < 3; d++) lowest = Math.min(lowest, c.cap(d));
        }
        // 35 % of 10000 -> index 3 (4000); GPU 40 % -> index 3 (4000).
        check(lowest == 3, "floors: caps stop at the minimum percentage (got index " + lowest + ")");
    }

    private static void raiseIsBlockedNearTheThermalCeiling() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        untilFirstHarvest(c, in(60, true, 60f, 60f, 10f, 10f, 70f));
        for (int n = 0; n < 8; n++) c.step(in(60, true, 60f, 60f, 10f, 10f, 70f));
        int[] before = c.caps();
        boolean raised = false;
        for (int n = 0; n < 6; n++) {
            // 83 C is under the 84 C ceiling but inside the 2 C raise gate.
            AutoTdpController.Decision d = c.step(in(50, true, 83f, 70f, 60f, 60f, 60f));
            if (d.rule == AutoTdpController.Rule.RAISE) raised = true;
        }
        check(!raised, "thermal gate: no raise within 2 C of the ceiling");
        int[] after = c.caps();
        boolean sameOrLower = true;
        for (int d = 0; d < 3; d++) if (after[d] > before[d]) sameOrLower = false;
        check(sameOrLower, "thermal gate: caps do not rise while hot");
    }

    private static void stallRaisesEverything() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        for (int n = 0; n < 12; n++) c.step(ok(100)); // harvest down a few steps
        int[] low = c.caps();
        AutoTdpController.Decision first = c.step(ok(10));
        check(first.rule != AutoTdpController.Rule.STALL, "stall: needs two bad steps in a row");
        int[] mid = c.caps();
        AutoTdpController.Decision d = c.step(ok(10));
        check(d.rule == AutoTdpController.Rule.STALL, "stall: rule after two bad steps");
        boolean up = true;
        for (int i = 0; i < 3; i++) if (d.index[i] != Math.min(9, mid[i] + 2)) up = false;
        check(up, "stall: every domain goes up two entries");
    }

    private static void resetRestoresTheCeilings() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        for (int n = 0; n < 12; n++) c.step(ok(100));
        c.reset();
        check(c.cap(0) == 9 && c.cap(1) == 9 && c.cap(2) == 9, "reset: back to the profile caps");
    }

    private static void undoIsNotUsedForThermalTrims() {
        AutoTdpController c = controller(TARGET, AutoTdpParams.BIAS_BALANCED);
        c.step(in(60, true, 70f, 85f, 90f, 90f, 40f)); // thermal trim on the GPU
        AutoTdpController.Decision d = c.step(in(50, true, 70f, 70f, 90f, 90f, 40f));
        check(d.rule != AutoTdpController.Rule.UNDO, "thermal trims are not undone as mistakes");
        check(c.floorOf(2) == 3, "thermal trims do not ratchet a floor");
    }
}
