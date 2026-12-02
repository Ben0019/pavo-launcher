package com.ben.pavo;

/**
 * Auto TDP: hold a target FPS with the lowest CPU and GPU caps that manage it.
 *
 * <p>Pure Java with no Android types, so it is unit-testable and can be replayed
 * against logs. It never touches the device: the caller feeds {@link Inputs}
 * every {@link AutoTdpParams#stepMs} and applies the returned cap indices.</p>
 *
 * <p>Domains are the CPU efficiency cluster, the CPU performance cluster and the
 * GPU. Each has an ascending frequency table; a cap is an index into it. The
 * ceiling is the user's profile cap, and Auto only moves at or below it.</p>
 *
 * <p>Rules, first match wins: hard thermal trip, thermal ceiling, invalid FPS,
 * stall, undo of a recent trim, raise when below target, harvest when above.</p>
 */
final class AutoTdpController {
    static final int EFF = 0;
    static final int PERF = 1;
    static final int GPU = 2;
    static final int DOMAINS = 3;

    enum Rule { INVALID, TRIP, THERMAL, STALL, UNDO, RAISE, HARVEST, HOLD }

    /** One sample of everything the controller reads. */
    static final class Inputs {
        int fps;
        boolean fpsValid;
        float cpuTempC;
        float gpuTempC;
        /** Busy percentage per domain, 0-100. */
        final float[] util = new float[DOMAINS];
    }

    /** What to apply after a step. {@link #index} are the new caps. */
    static final class Decision {
        final int[] index = new int[DOMAINS];
        Rule rule = Rule.HOLD;
        boolean changed;
    }

    private final AutoTdpParams params;
    private final int targetFps;
    private final int bias;

    private int[][] tables = new int[DOMAINS][0];
    private final int[] ceiling = new int[DOMAINS];
    private final int[] floorBase = new int[DOMAINS];
    private final int[] floor = new int[DOMAINS];
    private final int[] index = new int[DOMAINS];

    private final int[] fpsRing;
    private int fpsCount;
    private int stepNo;
    private int validSteps;
    private int stallCount;
    private int cooldown;
    private int calmSteps;
    private int lastTrimDomain = -1;
    private int lastTrimStep;

    AutoTdpController(AutoTdpParams params, int targetFps, int bias) {
        this.params = params;
        this.targetFps = Math.max(1, targetFps);
        this.bias = bias;
        this.fpsRing = new int[Math.max(1, params.steadySamples)];
    }

    /**
     * @param tables      ascending frequency table per domain
     * @param ceilingIdx  the user's profile cap per domain (an index into its table)
     * @param minIdx      the user's profile minimum per domain
     */
    void configure(int[][] tables, int[] ceilingIdx, int[] minIdx) {
        this.tables = tables;
        for (int d = 0; d < DOMAINS; d++) {
            int[] t = tables[d];
            int top = Math.max(0, t.length - 1);
            ceiling[d] = clamp(ceilingIdx[d], 0, top);
            int pct = d == GPU ? params.gpuMinPercent : params.cpuMinPercent;
            int base = 0;
            if (t.length > 0) {
                long want = (long) t[top] * pct / 100L;
                while (base < top && t[base] < want) base++;
            }
            floorBase[d] = clamp(Math.max(base, minIdx[d]), 0, ceiling[d]);
        }
        reset();
    }

    /** Back to the profile caps with no memory. Call when the game changes or Auto is re-armed. */
    void reset() {
        for (int d = 0; d < DOMAINS; d++) {
            index[d] = ceiling[d];
            floor[d] = floorBase[d];
        }
        fpsCount = 0;
        stepNo = 0;
        validSteps = 0;
        stallCount = 0;
        cooldown = 0;
        calmSteps = 0;
        lastTrimDomain = -1;
    }

    /** Current caps as indices. */
    int[] caps() {
        return index.clone();
    }

    int cap(int domain) {
        return index[domain];
    }

    int floorOf(int domain) {
        return floor[domain];
    }

    Decision step(Inputs in) {
        stepNo++;
        // A cooldown of N blocks harvesting for exactly the next N steps.
        boolean cooling = cooldown > 0;
        if (cooling) cooldown--;
        Decision out = new Decision();
        int[] before = index.clone();

        float maxTemp = Math.max(in.cpuTempC, in.gpuTempC);
        float ceilingC = params.ceilingFor(bias);

        if (maxTemp >= params.tripC) {
            // Hard trip: every domain one step down, floors do not apply.
            for (int d = 0; d < DOMAINS; d++) {
                if (index[d] > 0) index[d]--;
            }
            lastTrimDomain = -1;
            cooldown = params.cooldownSteps;
            stallCount = 0;
            return finish(out, before, Rule.TRIP);
        }

        if (maxTemp >= ceilingC) {
            int d = hottestTrimmable(in);
            if (d >= 0) index[d]--;
            // A thermal trim is not a mistake to undo later, and it must not
            // ratchet a floor: the heat is the reason, not the frame rate.
            lastTrimDomain = -1;
            cooldown = Math.max(cooldown, 1);
            stallCount = 0;
            return finish(out, before, Rule.THERMAL);
        }

        if (!in.fpsValid) {
            return finish(out, before, Rule.INVALID);
        }

        pushFps(in.fps);
        validSteps++;
        float low = params.lowBandFor(bias) * targetFps;
        boolean raiseAllowed = maxTemp < ceilingC - params.raiseGateC;

        boolean stalled = in.fps < params.stallFps || in.fps < params.stallFraction * targetFps;
        stallCount = stalled ? stallCount + 1 : 0;
        if (stallCount >= params.stallSteps && raiseAllowed) {
            for (int d = 0; d < DOMAINS; d++) {
                index[d] = Math.min(ceiling[d], index[d] + params.stallRaiseSteps);
                floor[d] = floorBase[d];
            }
            lastTrimDomain = -1;
            stallCount = 0;
            calmSteps = 0;
            return finish(out, before, Rule.STALL);
        }

        if (lastTrimDomain >= 0 && stepNo - lastTrimStep <= params.undoWindowSteps
                && in.fps < low && raiseAllowed) {
            int d = lastTrimDomain;
            index[d] = Math.min(ceiling[d], index[d] + 1);
            // This domain cannot go below what just proved to be needed.
            floor[d] = Math.max(floor[d], index[d]);
            lastTrimDomain = -1;
            cooldown = params.cooldownSteps;
            calmSteps = 0;
            return finish(out, before, Rule.UNDO);
        }

        if (in.fps < low) {
            int d = raiseAllowed ? busiestRaisable(in) : -1;
            if (d >= 0) {
                index[d]++;
                lastTrimDomain = -1;
                return finish(out, before, Rule.RAISE);
            }
            return finish(out, before, Rule.HOLD);
        }

        calmSteps++;
        if (calmSteps >= params.floorDecaySteps) {
            calmSteps = 0;
            for (int d = 0; d < DOMAINS; d++) {
                if (floor[d] > floorBase[d]) floor[d]--;
            }
        }

        boolean settled = validSteps > params.settleSteps;
        boolean headroom = in.fps >= params.highBand * targetFps;
        if (settled && !cooling && (headroom || steady())) {
            int d = idlestTrimmable(in);
            if (d >= 0) {
                index[d]--;
                lastTrimDomain = d;
                lastTrimStep = stepNo;
                return finish(out, before, Rule.HARVEST);
            }
        }
        return finish(out, before, Rule.HOLD);
    }

    private Decision finish(Decision out, int[] before, Rule rule) {
        out.rule = rule;
        for (int d = 0; d < DOMAINS; d++) {
            out.index[d] = index[d];
            if (index[d] != before[d]) out.changed = true;
        }
        return out;
    }

    private void pushFps(int fps) {
        fpsRing[fpsCount % fpsRing.length] = fps;
        fpsCount++;
    }

    /** FPS is steady when a full window of recent samples stays within a narrow spread. */
    private boolean steady() {
        if (fpsCount < fpsRing.length) return false;
        int lo = Integer.MAX_VALUE;
        int hi = Integer.MIN_VALUE;
        for (int v : fpsRing) {
            lo = Math.min(lo, v);
            hi = Math.max(hi, v);
        }
        return hi - lo <= Math.max(1f, params.steadySpread * targetFps);
    }

    /** The hotter side's busiest domain that can still go down. */
    private int hottestTrimmable(Inputs in) {
        boolean gpuHot = in.gpuTempC >= in.cpuTempC;
        int best = -1;
        float bestUtil = -1f;
        for (int d = 0; d < DOMAINS; d++) {
            boolean gpuDomain = d == GPU;
            if (gpuHot != gpuDomain) continue;
            if (index[d] <= floor[d]) continue;
            if (in.util[d] > bestUtil) {
                bestUtil = in.util[d];
                best = d;
            }
        }
        if (best >= 0) return best;
        // The hot side is already at its floor: trim anything that can still go down.
        for (int d = 0; d < DOMAINS; d++) {
            if (index[d] > floor[d] && in.util[d] > bestUtil) {
                bestUtil = in.util[d];
                best = d;
            }
        }
        return best;
    }

    private int busiestRaisable(Inputs in) {
        int best = -1;
        float bestUtil = -1f;
        for (int d = 0; d < DOMAINS; d++) {
            if (index[d] >= ceiling[d]) continue;
            if (in.util[d] > bestUtil) {
                bestUtil = in.util[d];
                best = d;
            }
        }
        return best;
    }

    private int idlestTrimmable(Inputs in) {
        int best = -1;
        float bestUtil = Float.MAX_VALUE;
        for (int d = 0; d < DOMAINS; d++) {
            if (index[d] <= floor[d]) continue;
            if (in.util[d] < bestUtil) {
                bestUtil = in.util[d];
                best = d;
            }
        }
        return best;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
