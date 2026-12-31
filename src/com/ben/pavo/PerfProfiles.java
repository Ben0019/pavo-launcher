package com.ben.pavo;

/**
 * Presets mirror ClusterTune's bundled underclocks: they cap the CPU maximum
 * frequencies while preserving each cluster's valid current minimum (lowered
 * only when the cap requires it) and keeping per-cluster governors.
 */
final class PerfProfiles {

    static final String SMALL = "SMALL";
    static final String MEDIUM = "MEDIUM";
    static final String LARGE = "LARGE";
    static final String STOCK = "STOCK";
    static final String CUSTOM = "CUSTOM";

    static final String[] NAMES = {SMALL, MEDIUM, LARGE, STOCK};
    /** Preset chips shown by the tuner and quick controls, including the saved custom preset. */
    static final String[] PRESETS = {SMALL, MEDIUM, LARGE, STOCK, CUSTOM};

    static final class Spec {
        final String name;
        final int p0Max;
        final int p0Min;
        final int p6Max;
        final int p6Min;
        final int gpuMax;
        final int gpuMin;
        final int fanMode;
        final int fanSpeed;
        final int fanPct;
        /** Efficiency-cluster governor; p6Gov is the performance cluster. */
        final String governor;
        final String p0Gov;
        final String p6Gov;
        final int performanceMode;

        Spec(String name, int p0Max, int p0Min, int p6Max, int p6Min,
             int gpuMax, int gpuMin, int fanMode, int fanSpeed, int fanPct,
             String p0Gov, String p6Gov, int performanceMode) {
            this.name = name;
            this.p0Max = p0Max;
            this.p0Min = p0Min;
            this.p6Max = p6Max;
            this.p6Min = p6Min;
            this.gpuMax = gpuMax;
            this.gpuMin = gpuMin;
            this.fanMode = fanMode;
            this.fanSpeed = fanSpeed;
            this.fanPct = fanPct;
            this.governor = p0Gov;
            this.p0Gov = p0Gov;
            this.p6Gov = p6Gov;
            this.performanceMode = performanceMode;
        }
    }

    // ClusterTune CQ8725S maxima expressed as fractions of the top step, so
    // the same preset lands on the equivalent step of other devices.
    private static final float SMALL0 = 2745600f / 3532800f;
    private static final float SMALL6 = 3072000f / 4320000f;
    private static final float MEDIUM0 = 2227200f / 3532800f;
    private static final float MEDIUM6 = 2246400f / 4320000f;
    private static final float LARGE0 = 1785600f / 3532800f;
    private static final float LARGE6 = 1958400f / 4320000f;

    private PerfProfiles() {
    }

    /** Returns null for unknown/CUSTOM names instead of silently applying SMALL. */
    static Spec get(String name, PerfTuner.State state) {
        if (state == null || !isProfile(name)) return null;
        PerfTuner.Cpu efficiency = state.efficiency;
        PerfTuner.Cpu performance = state.performance;
        PerfTuner.Gpu gpu = state.gpu;
        if (efficiency == null || efficiency.freqs == null || efficiency.freqs.length == 0
                || performance == null || performance.freqs == null
                || performance.freqs.length == 0
                || gpu == null || gpu.freqs == null || gpu.freqs.length == 0) {
            return null;
        }
        String p0Gov = PerfTuner.resolveGovernor(efficiency, efficiency.governor);
        String p6Gov = PerfTuner.resolveGovernor(performance, performance.governor);
        int perfMode = state.performanceMode;

        if (STOCK.equals(name)) {
            int top0 = highest(efficiency.freqs);
            int top6 = highest(performance.freqs);
            int topG = highest(gpu.freqs);
            int min0 = efficiency.min > 0 ? efficiency.min : efficiency.freqs[0];
            int min6 = performance.min > 0 ? performance.min : performance.freqs[0];
            int minG = 660000000;
            boolean has660 = false;
            for (int f : gpu.freqs) if (f == minG) { has660 = true; break; }
            if (!has660) minG = gpu.freqs[0];
            min0 = Math.min(min0, top0);
            min6 = Math.min(min6, top6);
            minG = Math.min(minG, topG);
            return new Spec(STOCK, top0, min0, top6, min6, topG, minG,
                    PerfTuner.FAN_SMART, 0, 50, p0Gov, p6Gov, perfMode);
        }

        float f0 = SMALL0;
        float f6 = SMALL6;
        if (LARGE.equals(name)) {
            f0 = LARGE0;
            f6 = LARGE6;
        } else if (MEDIUM.equals(name)) {
            f0 = MEDIUM0;
            f6 = MEDIUM6;
        }
        int max0 = maxFrac(efficiency, f0);
        int max6 = maxFrac(performance, f6);
        int min0 = preserveMinimum(efficiency, max0);
        int min6 = preserveMinimum(performance, max6);
        int gpuMax = gpu.max > 0 ? gpu.max : highest(gpu.freqs);
        int gpuMin = gpu.min > 0 ? gpu.min : gpu.freqs[0];
        gpuMin = Math.min(gpuMin, gpuMax);
        return new Spec(name, max0, min0, max6, min6, gpuMax, gpuMin,
                PerfTuner.FAN_SMART, 0, 50, p0Gov, p6Gov, perfMode);
    }

    private static int preserveMinimum(PerfTuner.Cpu cpu, int cap) {
        int cur = cpu.min > 0 ? cpu.min : cpu.freqs[0];
        int floor = Math.max(cpu.floorMin, cpu.freqs[0]);
        int min = Math.min(Math.max(cur, floor), cap);
        if (min <= 0 || min > cap) min = cpu.freqs[0];
        return Math.min(min, cap);
    }

    private static int highest(int[] freqs) {
        int top = 0;
        for (int f : freqs) if (f > top) top = f;
        return top;
    }

    /** Highest supported frequency at or below the fraction of the top step. */
    private static int maxFrac(PerfTuner.Cpu cpu, float fraction) {
        if (cpu == null || cpu.freqs == null || cpu.freqs.length == 0) return 0;
        int top = highest(cpu.freqs);
        if (top <= 0) return 0;
        int target = Math.round(top * Math.max(0.05f, Math.min(1f, fraction)));
        int best = 0;
        for (int freq : cpu.freqs) {
            if (freq <= target && freq > best) best = freq;
        }
        if (best <= 0) {
            for (int freq : cpu.freqs) {
                if (best == 0 || freq < best) best = freq;
            }
        }
        return best;
    }

    static boolean isProfile(String name) {
        return SMALL.equals(name) || MEDIUM.equals(name) || LARGE.equals(name)
                || STOCK.equals(name);
    }

    static boolean isPreset(String name) {
        for (String n : PRESETS) if (n.equals(name)) return true;
        return false;
    }
}
