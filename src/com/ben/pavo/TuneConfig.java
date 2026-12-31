package com.ben.pavo;

import android.content.Context;

/** Full CPU, GPU, fan and performance-mode snapshot used by the tuner and per-app watcher. */
final class TuneConfig {

    int p0Max;
    int p0Min;
    int p6Max;
    int p6Min;
    int gpuMax;
    int gpuMin;
    String p0Gov = "walt";
    String p6Gov = "walt";
    int fanMode = PerfTuner.FAN_SMART;
    int fanPct = 50;
    int fanSpeed = 25000;
    int performanceMode = 0;
    String profile = "CUSTOM";

    TuneConfig copy() {
        TuneConfig c = new TuneConfig();
        c.p0Max = p0Max;
        c.p0Min = p0Min;
        c.p6Max = p6Max;
        c.p6Min = p6Min;
        c.gpuMax = gpuMax;
        c.gpuMin = gpuMin;
        c.p0Gov = p0Gov;
        c.p6Gov = p6Gov;
        c.fanMode = fanMode;
        c.fanPct = fanPct;
        c.fanSpeed = fanSpeed;
        c.performanceMode = performanceMode;
        c.profile = profile;
        return c;
    }

    static TuneConfig fromState(PerfTuner.State s, int fanMode, int fanPct,
                                int performanceMode, String profile) {
        TuneConfig c = new TuneConfig();
        c.fanMode = normalizeFanMode(fanMode);
        c.fanPct = clampPct(fanPct);
        c.performanceMode = clampPerformanceMode(performanceMode);
        c.profile = normalizeProfile(profile);
        if (s == null) return c;
        if (s.efficiency != null && s.efficiency.freqs.length > 0) {
            c.p0Max = s.efficiency.max > 0
                    ? PerfTuner.snapMax(s.efficiency.freqs, s.efficiency.max)
                    : s.efficiency.freqs[s.efficiency.freqs.length - 1];
            c.p0Min = s.efficiency.min > 0
                    ? PerfTuner.snapMin(s.efficiency.freqs, s.efficiency.min)
                    : s.efficiency.freqs[0];
            c.p0Gov = PerfTuner.resolveGovernor(s.efficiency, s.efficiency.governor);
        }
        if (s.performance != null && s.performance.freqs.length > 0) {
            c.p6Max = s.performance.max > 0
                    ? PerfTuner.snapMax(s.performance.freqs, s.performance.max)
                    : s.performance.freqs[s.performance.freqs.length - 1];
            c.p6Min = s.performance.min > 0
                    ? PerfTuner.snapMin(s.performance.freqs, s.performance.min)
                    : s.performance.freqs[0];
            c.p6Gov = PerfTuner.resolveGovernor(s.performance, s.performance.governor);
        }
        if (s.gpu != null && s.gpu.freqs.length > 0) {
            c.gpuMax = s.gpu.max > 0
                    ? PerfTuner.snapMax(s.gpu.freqs, s.gpu.max)
                    : s.gpu.freqs[s.gpu.freqs.length - 1];
            c.gpuMin = s.gpu.min > 0
                    ? PerfTuner.snapMin(s.gpu.freqs, s.gpu.min)
                    : s.gpu.freqs[0];
        }
        if (s.fan != null) c.fanSpeed = clampRawSpeed(s.fan.speedPref);
        c.performanceMode = clampPerformanceMode(s.performanceMode);
        return c;
    }

    /**
     * Stock/system configuration: full CPU range (lowest available minimum,
     * top maximum, a supported default governor), full GPU range and the
     * Odin 3 660 MHz GPU floor where available, without inheriting a cap.
     */
    static TuneConfig systemDefaults(PerfTuner.State s, int fanMode, int fanPct,
                                     int performanceMode, String profile) {
        TuneConfig c = fromState(s, fanMode, fanPct, performanceMode, profile);
        c.profile = normaliseProfileOr(profile, PerfProfiles.STOCK);
        if (s == null) return c;
        if (s.efficiency != null && s.efficiency.freqs.length > 0) {
            int[] f = s.efficiency.freqs;
            c.p0Max = f[f.length - 1];
            c.p0Min = f[0];
            c.p0Gov = PerfTuner.resolveGovernor(s.efficiency, "walt");
        }
        if (s.performance != null && s.performance.freqs.length > 0) {
            int[] f = s.performance.freqs;
            c.p6Max = f[f.length - 1];
            c.p6Min = f[0];
            c.p6Gov = PerfTuner.resolveGovernor(s.performance, "walt");
        }
        if (s.gpu != null && s.gpu.freqs.length > 0) {
            int[] f = s.gpu.freqs;
            int min = f[0];
            for (int freq : f) {
                if (freq == 660000000) { min = freq; break; }
            }
            c.gpuMax = f[f.length - 1];
            c.gpuMin = min;
        }
        return c;
    }

    static TuneConfig fromState(PerfTuner.State s) {
        int mode = s != null && s.fan != null ? s.fan.mode : PerfTuner.FAN_SMART;
        int pct = fanPercent(s);
        int perf = s == null ? 0 : s.performanceMode;
        return fromState(s, mode, pct, perf, "CUSTOM");
    }

    static int fanPercent(PerfTuner.State s) {
        if (s == null || s.fan == null) return 50;
        int period = s.fan.period > 0 ? s.fan.period : 50000;
        if (s.fan.mode == PerfTuner.FAN_MANUAL && s.fan.speedPref >= 0) {
            return clampPct(Math.round(s.fan.speedPref * 100f / period));
        }
        if (s.fan.period > 0 && s.fan.duty > 0) {
            return clampPct(Math.round(s.fan.duty * 100f / s.fan.period));
        }
        return 50;
    }

    static int clampPct(int pct) {
        return Math.max(10, Math.min(100, pct));
    }

    static int clampRawSpeed(int speed) {
        return Math.max(0, Math.min(50000, speed));
    }

    static int clampPerformanceMode(int mode) {
        return Math.max(0, Math.min(2, mode));
    }

    static int normalizeFanMode(int mode) {
        if (mode == PerfTuner.FAN_OFF || mode == PerfTuner.FAN_LOW
                || mode == PerfTuner.FAN_SMART || mode == PerfTuner.FAN_HIGH
                || mode == PerfTuner.FAN_MANUAL || mode == FanProfile.MODE_SMALL
                || mode == FanProfile.MODE_MEDIUM || mode == FanProfile.MODE_LARGE
                || mode == FanProfile.MODE_HOLD || mode == FanProfile.MODE_CUSTOM) {
            return mode;
        }
        return PerfTuner.FAN_SMART;
    }

    static boolean isValidFanMode(int mode) {
        return mode == PerfTuner.FAN_OFF || mode == PerfTuner.FAN_LOW
                || mode == PerfTuner.FAN_SMART || mode == PerfTuner.FAN_HIGH
                || mode == PerfTuner.FAN_MANUAL || mode == FanProfile.MODE_SMALL
                || mode == FanProfile.MODE_MEDIUM || mode == FanProfile.MODE_LARGE
                || mode == FanProfile.MODE_HOLD || mode == FanProfile.MODE_CUSTOM;
    }

    static String normalizeProfile(String name) {
        return normaliseProfileOr(name, PerfProfiles.CUSTOM);
    }

    private static String normaliseProfileOr(String name, String fallback) {
        if (name == null || name.isEmpty()) return fallback;
        String upper = name.trim().toUpperCase(java.util.Locale.US);
        for (String p : PerfProfiles.PRESETS) {
            if (p.equals(upper)) return p;
        }
        return fallback;
    }

    static boolean isValidProfileName(String name) {
        if (name == null) return false;
        for (String p : PerfProfiles.PRESETS) {
            if (p.equals(name)) return true;
        }
        return false;
    }

    /** True when all clock maxima/minima and enums are safe to apply. */
    boolean isUsable() {
        return p0Max > 0 && p6Max > 0 && gpuMax > 0
                && p0Min >= 0 && p0Min <= p0Max
                && p6Min >= 0 && p6Min <= p6Max
                && gpuMin >= 0 && gpuMin <= gpuMax
                && p0Max <= 10_000_000 && p6Max <= 10_000_000
                && gpuMax <= 2_000_000_000
                && (p0Gov == null || p0Gov.isEmpty()
                    || p0Gov.matches("[A-Za-z0-9_\\-]+"))
                && (p6Gov == null || p6Gov.isEmpty()
                    || p6Gov.matches("[A-Za-z0-9_\\-]+"))
                && isValidFanMode(fanMode)
                && fanPct >= 10 && fanPct <= 100
                && fanSpeed >= 0 && fanSpeed <= 50000
                && performanceMode >= 0 && performanceMode <= 2
                && isValidProfileName(profile);
    }

    /**
     * Clamp and snap the config to the live device tables. Returns false when
     * the state or config is not safe to apply.
     */
    boolean normalizeForState(PerfTuner.State state) {
        if (state == null) return false;
        if (state.efficiency == null || state.efficiency.freqs.length == 0
                || state.performance == null || state.performance.freqs.length == 0
                || state.gpu == null || state.gpu.freqs.length == 0) {
            return false;
        }
        PerfTuner.Cpu e = state.efficiency;
        PerfTuner.Cpu p = state.performance;
        PerfTuner.Gpu g = state.gpu;
        if (p0Max <= 0) p0Max = e.max > 0 ? e.max : e.freqs[e.freqs.length - 1];
        if (p6Max <= 0) p6Max = p.max > 0 ? p.max : p.freqs[p.freqs.length - 1];
        if (gpuMax <= 0) gpuMax = g.max > 0 ? g.max : g.freqs[g.freqs.length - 1];
        p0Max = PerfTuner.snapMax(e.freqs, p0Max);
        p6Max = PerfTuner.snapMax(p.freqs, p6Max);
        gpuMax = PerfTuner.snapMax(g.freqs, gpuMax);
        int eMin = p0Min > 0 ? p0Min : (e.min > 0 ? e.min : e.freqs[0]);
        int pMin = p6Min > 0 ? p6Min : (p.min > 0 ? p.min : p.freqs[0]);
        int gMin = gpuMin > 0 ? gpuMin : (g.min > 0 ? g.min : g.freqs[0]);
        p0Min = Math.min(p0Max,
                PerfTuner.snapMin(e.freqs, Math.max(e.floorMin, eMin)));
        p6Min = Math.min(p6Max,
                PerfTuner.snapMin(p.freqs, Math.max(p.floorMin, pMin)));
        gpuMin = Math.min(gpuMax,
                PerfTuner.snapMin(g.freqs, Math.max(g.freqs[0], gMin)));
        p0Gov = PerfTuner.resolveGovernor(e, p0Gov);
        p6Gov = PerfTuner.resolveGovernor(p, p6Gov);
        fanMode = normalizeFanMode(fanMode);
        fanPct = clampPct(fanPct);
        fanSpeed = clampRawSpeed(fanSpeed);
        performanceMode = clampPerformanceMode(performanceMode);
        if (!isValidProfileName(profile)) profile = PerfProfiles.CUSTOM;
        return isUsable();
    }

    /** Apply the clock part only; returns true only when every write succeeded. */
    boolean apply(Context context, PerfTuner.State state) {
        if (!normalizeForState(state)) return false;
        synchronized (PerfTuner.CLOCK_LOCK) {
            boolean ok = true;
            if (state.efficiency != null) {
                ok &= PerfTuner.setCpu(state.efficiency, p0Max, p0Min, p0Gov);
            }
            if (state.performance != null) {
                ok &= PerfTuner.setCpu(state.performance, p6Max, p6Min, p6Gov);
            }
            if (state.gpu != null) {
                ok &= PerfTuner.setGpu(state.gpu, gpuMax, gpuMin);
            }
            return ok;
        }
    }

    String encode() {
        return "1|" + p0Max + "|" + p0Min + "|" + safe(p0Gov)
                + "|" + p6Max + "|" + p6Min + "|" + safe(p6Gov)
                + "|" + gpuMax + "|" + gpuMin
                + "|" + fanMode + "|" + fanPct + "|" + fanSpeed
                + "|" + performanceMode + "|" + safe(profile);
    }

    static TuneConfig decode(String value) {
        if (value == null) return null;
        String[] p = value.split("\\|", -1);
        if (p.length != 14 || !"1".equals(p[0])) return null;
        try {
            TuneConfig c = new TuneConfig();
            c.p0Max = Integer.parseInt(p[1]);
            c.p0Min = Integer.parseInt(p[2]);
            c.p0Gov = validateGovernorToken(p[3]);
            c.p6Max = Integer.parseInt(p[4]);
            c.p6Min = Integer.parseInt(p[5]);
            c.p6Gov = validateGovernorToken(p[6]);
            c.gpuMax = Integer.parseInt(p[7]);
            c.gpuMin = Integer.parseInt(p[8]);
            c.fanMode = Integer.parseInt(p[9]);
            c.fanPct = Integer.parseInt(p[10]);
            c.fanSpeed = Integer.parseInt(p[11]);
            c.performanceMode = Integer.parseInt(p[12]);
            c.profile = p[13] == null ? "" : p[13].trim();
            if (!c.isUsable()) return null;
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String validateGovernorToken(String value) {
        if (value == null) return "";
        String v = value.trim();
        if (v.isEmpty()) return "";
        if (!v.matches("[A-Za-z0-9_\\-]+")) throw new IllegalArgumentException("governor");
        return v;
    }

    private static String safe(String value) {
        if (value == null) return "";
        String cleaned = value.replace('|', ' ').trim();
        return cleaned.matches("[A-Za-z0-9_\\- ]*") ? cleaned : "";
    }
}
