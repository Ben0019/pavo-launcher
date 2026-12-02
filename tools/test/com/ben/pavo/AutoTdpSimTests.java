package com.ben.pavo;

import static com.ben.pavo.UnitTests.check;

/**
 * Closed-loop checks: the real controller against a synthetic game whose FPS is
 * limited by the CPU and GPU caps, with power and temperature models. These test
 * behaviour over time (convergence, no oscillation, recovery), not single rules.
 */
final class AutoTdpSimTests {
    private static final int[][] TABLES = {
            {400, 600, 800, 1000, 1200, 1400, 1600, 1800, 2000, 2200},
            {600, 800, 1000, 1200, 1400, 1600, 1800, 2000, 2200, 2400},
            {160, 240, 320, 400, 480, 560, 640, 720, 810, 900},
    };
    private static final double[] WATTS = {2.0, 3.0, 5.0};

    /** A game and its environment over time. */
    abstract static class Scenario {
        /** FPS the game would run at with unlimited hardware (its frame limiter). */
        abstract int want(int step);
        /** MHz needed per FPS for each domain. */
        double[] cost(int step) { return new double[]{20, 30, 12}; }
        double tempOffset(int step) { return 0; }
        boolean valid(int step) { return true; }
    }

    static final class Trace {
        final int steps;
        final int[] fps;
        final int[][] caps;
        final double[] power;
        final double[] temp;
        final AutoTdpController.Rule[] rule;

        Trace(int steps) {
            this.steps = steps;
            fps = new int[steps];
            caps = new int[steps][3];
            power = new double[steps];
            temp = new double[steps];
            rule = new AutoTdpController.Rule[steps];
        }

        int changes(int from, int to) {
            int n = 0;
            for (int i = Math.max(1, from); i < to; i++) {
                for (int d = 0; d < 3; d++) if (caps[i][d] != caps[i - 1][d]) n++;
            }
            return n;
        }

        double minFps(int from, int to) {
            double m = 1e9;
            for (int i = from; i < to; i++) if (fps[i] > 0) m = Math.min(m, fps[i]);
            return m;
        }
    }

    static void run() {
        headroomGameSettlesBelowTheCeilings();
        tightGameKeepsTheCapsItNeeds();
        uncappedGameIsHeldAtAThirtyFpsTarget();
        loadIncreaseIsRecovered();
        hotDeviceOnlyTrims();
        loadingScreenDoesNotMoveTheCaps();
        determinism();
    }

    static Trace simulate(int target, int bias, int steps, Scenario s) {
        AutoTdpParams params = new AutoTdpParams();
        AutoTdpController c = new AutoTdpController(params, target, bias);
        c.configure(TABLES, new int[]{9, 9, 9}, new int[]{0, 0, 0});
        Trace t = new Trace(steps);
        double temp = 45;
        long seed = 12345;
        double[] util = {50, 50, 50};
        for (int i = 0; i < steps; i++) {
            int[] caps = c.caps();
            double[] cost = s.cost(i);
            double want = s.want(i);
            double cap = want;
            double[] capacity = new double[3];
            for (int d = 0; d < 3; d++) {
                capacity[d] = TABLES[d][caps[d]] / cost[d];
                cap = Math.min(cap, capacity[d]);
            }
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            int noise = (int) ((seed >>> 33) % 3) - 1; // -1, 0, +1
            int fps = (int) Math.max(0, Math.round(cap) + noise);
            double power = 0;
            for (int d = 0; d < 3; d++) {
                util[d] = Math.min(100.0, 100.0 * cap / capacity[d]);
                double f = TABLES[d][caps[d]] / (double) TABLES[d][9];
                power += WATTS[d] * Math.pow(f, 2.2) * util[d] / 100.0;
            }
            double eq = 40 + 4.0 * power + s.tempOffset(i);
            temp += (eq - temp) * 0.3;

            AutoTdpController.Inputs in = new AutoTdpController.Inputs();
            in.fps = fps;
            in.fpsValid = s.valid(i);
            in.cpuTempC = (float) temp;
            in.gpuTempC = (float) (temp - 2);
            for (int d = 0; d < 3; d++) in.util[d] = (float) util[d];
            t.fps[i] = fps;
            t.caps[i] = caps;
            t.power[i] = power;
            t.temp[i] = temp;
            AutoTdpController.Decision decision = c.step(in);
            t.rule[i] = decision.rule;
        }
        return t;
    }

    private static void headroomGameSettlesBelowTheCeilings() {
        Trace t = simulate(60, AutoTdpParams.BIAS_BALANCED, 120, new Scenario() {
            int want(int step) { return 60; }
        });
        double early = t.minFps(0, 10);
        double steadyMin = t.minFps(90, 120);
        check(steadyMin >= 0.9 * 60, "sim headroom: fps held near target at the end (min "
                + steadyMin + ", early min " + early + ")");
        int below = 0;
        for (int d = 0; d < 3; d++) if (t.caps[119][d] < 9) below++;
        check(below >= 2, "sim headroom: at least two domains settle below their ceiling (" + below + ")");
        check(t.power[119] < 0.8 * t.power[0],
                "sim headroom: power drops by at least 20 % (" + t.power[0] + " -> " + t.power[119] + " W)");
        check(t.changes(60, 120) <= 8,
                "sim headroom: no hunting once settled (" + t.changes(60, 120) + " cap changes in 60 steps)");
        boolean tripped = false;
        for (AutoTdpController.Rule r : t.rule) if (r == AutoTdpController.Rule.TRIP) tripped = true;
        check(!tripped, "sim headroom: never trips");
    }

    private static void tightGameKeepsTheCapsItNeeds() {
        // The GPU can only just reach 60 FPS at its ceiling (900 / 14.6 = 61.6).
        Trace t = simulate(60, AutoTdpParams.BIAS_BALANCED, 120, new Scenario() {
            int want(int step) { return 60; }
            double[] cost(int step) { return new double[]{20, 30, 14.6}; }
        });
        check(t.caps[119][2] >= 8, "sim tight: the GPU keeps its cap (index " + t.caps[119][2] + ")");
        check(t.minFps(90, 120) >= 0.9 * 60, "sim tight: fps still held (min " + t.minFps(90, 120) + ")");
        check(t.changes(60, 120) <= 8, "sim tight: no hunting (" + t.changes(60, 120) + ")");
    }

    private static void uncappedGameIsHeldAtAThirtyFpsTarget() {
        Trace t = simulate(30, AutoTdpParams.BIAS_EFFICIENT, 140, new Scenario() {
            int want(int step) { return 100; }
        });
        double avg = 0;
        for (int i = 110; i < 140; i++) avg += t.fps[i];
        avg /= 30.0;
        check(avg >= 0.9 * 30 && avg <= 1.35 * 30,
                "sim 30 fps target: uncapped game ends near the target (avg " + avg + ")");
        check(t.power[139] < 0.5 * t.power[0],
                "sim 30 fps target: power at least halves (" + t.power[0] + " -> " + t.power[139] + " W)");
        check(t.changes(100, 140) <= 6, "sim 30 fps target: settled (" + t.changes(100, 140) + " changes)");
    }

    private static void loadIncreaseIsRecovered() {
        // From step 60 the game needs twice the clocks per frame.
        Trace t = simulate(60, AutoTdpParams.BIAS_BALANCED, 140, new Scenario() {
            int want(int step) { return 60; }
            double[] cost(int step) {
                return step < 60 ? new double[]{20, 30, 12} : new double[]{40, 60, 24};
            }
        });
        int recovered = -1;
        for (int i = 60; i < 140; i++) {
            if (t.fps[i] >= 0.95 * 60 && t.fps[Math.min(139, i + 1)] >= 0.95 * 60) {
                recovered = i;
                break;
            }
        }
        // The heavier load may exceed what the ceilings can deliver; what matters is that
        // the controller climbs to give the game what it can and does not stay starved.
        double endMin = t.minFps(120, 140);
        check(recovered >= 0 || endMin >= t.fps[60] + 5 || t.caps[139][0] == 9,
                "sim load increase: the controller raises caps after the load jumps");
        int raises = 0;
        for (int i = 60; i < 80; i++) {
            if (t.rule[i] == AutoTdpController.Rule.RAISE || t.rule[i] == AutoTdpController.Rule.STALL) raises++;
        }
        check(raises >= 1, "sim load increase: a raise or stall response follows the load jump");
    }

    private static void hotDeviceOnlyTrims() {
        // +14 C of ambient puts the device above the 84 C ceiling but below the trip.
        Trace t = simulate(60, AutoTdpParams.BIAS_BALANCED, 100, new Scenario() {
            int want(int step) { return 60; }
            double tempOffset(int step) { return 14; }
        });
        boolean raisedWhileHot = false;
        for (int i = 1; i < 100; i++) {
            boolean hot = t.temp[i - 1] >= 82;
            for (int d = 0; d < 3; d++) if (hot && t.caps[i][d] > t.caps[i - 1][d]) raisedWhileHot = true;
        }
        check(!raisedWhileHot, "sim hot: no cap is raised while the device is at the thermal ceiling");
        int lowestIdx = 9;
        for (int d = 0; d < 3; d++) lowestIdx = Math.min(lowestIdx, t.caps[99][d]);
        check(lowestIdx < 9, "sim hot: the controller trims to bring the temperature down");
        int floorViolations = 0;
        for (int i = 0; i < 100; i++) for (int d = 0; d < 3; d++) {
            if (t.caps[i][d] < 3) floorViolations++;
        }
        boolean tripped = false;
        for (AutoTdpController.Rule r : t.rule) if (r == AutoTdpController.Rule.TRIP) tripped = true;
        check(!tripped, "sim hot: a modest overheat is handled by the thermal ceiling, not a trip");
        check(floorViolations == 0, "sim hot: thermal trimming stays above the floors");
    }

    private static void loadingScreenDoesNotMoveTheCaps() {
        Trace t = simulate(60, AutoTdpParams.BIAS_BALANCED, 100, new Scenario() {
            int want(int step) { return 60; }
            boolean valid(int step) { return step < 40 || step >= 55; }
        });
        boolean moved = false;
        for (int i = 41; i < 55; i++) {
            for (int d = 0; d < 3; d++) if (t.caps[i][d] != t.caps[40][d]) moved = true;
        }
        check(!moved, "sim loading screen: invalid fps holds the caps");
    }

    private static void determinism() {
        Scenario s = new Scenario() {
            int want(int step) { return 60; }
        };
        Trace a = simulate(60, AutoTdpParams.BIAS_BALANCED, 80, s);
        Trace b = simulate(60, AutoTdpParams.BIAS_BALANCED, 80, s);
        boolean same = true;
        for (int i = 0; i < 80; i++) for (int d = 0; d < 3; d++) if (a.caps[i][d] != b.caps[i][d]) same = false;
        check(same, "sim: the controller is deterministic for the same inputs");
    }
}
