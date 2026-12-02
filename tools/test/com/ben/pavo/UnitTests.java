package com.ben.pavo;

/** Plain-Java checks for the fan logic. Run with tools/test/run.sh. */
public final class UnitTests {
    static int failures;
    static int checks;

    public static void main(String[] args) {
        fanTempGuard();
        fanCurveDuty();
        controllerMedianUsesAllFiveSamples();
        controllerSpikeIsIgnored();
        controllerRiseAndFallAreRateLimited();
        controllerSeedKeepsCurrentDutyOnFirstTick();
        AutoTdpTests.run();
        AutoTdpSimTests.run();
        System.out.println(checks + " checks, " + failures + " failed");
        if (failures > 0) System.exit(1);
    }

    static void check(boolean ok, String what) {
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
}
