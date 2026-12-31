package com.ben.pavo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One saved performance session for an app. */
final class PerfLogEntry {
    /** Upper bound kept per time-series so one long session cannot grow forever. */
    static final int MAX_HISTORY = 480;
    private static final int MAX_TEXT = 160;

    long id;
    String appLabel = "";
    String pkg = "";
    String cls = "";
    /** Host emulator app name when appLabel is a game running inside it. */
    String emulatorLabel = "";
    long startMs;
    long endMs;
    long durationMs;

    int samples;
    int fpsSamples;
    long fpsSum;
    int avgFps;
    int minFps;
    int maxFps;
    final List<Integer> history = new ArrayList<>();
    final List<Integer> cpuTempHistory = new ArrayList<>();
    final List<Integer> gpuTempHistory = new ArrayList<>();
    final List<Integer> cpuUsageHistory = new ArrayList<>();
    final List<Integer> gpuUsageHistory = new ArrayList<>();

    float powerSum;
    int powerSamples;
    float peakPowerW;
    float avgPowerW;
    float maxCpuTemp;
    float maxGpuTemp;
    long cpuUsageSum;
    long gpuUsageSum;
    int usageSamples;
    int avgCpuUsage;
    int avgGpuUsage;
    String throttle = "NONE";

    int batteryStart = -1;
    int batteryEnd = -1;
    float batteryUsedPct;
    float batteryUsedMah;
    long appRamKb;
    int memPercent;
    long chargeStartUah = -1;
    int fanSamples;
    long fanSum;
    int avgFanDuty = -1;
    int maxFanDuty = -1;
    String fanMode = "";
    /** False while the session is still live; true once finalized. */
    boolean complete;

    PerfLogEntry copy() {
        PerfLogEntry e = new PerfLogEntry();
        e.id = id;
        e.appLabel = appLabel;
        e.pkg = pkg;
        e.cls = cls;
        e.emulatorLabel = emulatorLabel;
        e.startMs = startMs;
        e.endMs = endMs;
        e.durationMs = durationMs;
        e.samples = samples;
        e.fpsSamples = fpsSamples;
        e.fpsSum = fpsSum;
        e.avgFps = avgFps;
        e.minFps = minFps;
        e.maxFps = maxFps;
        copyInto(history, e.history);
        copyInto(cpuTempHistory, e.cpuTempHistory);
        copyInto(gpuTempHistory, e.gpuTempHistory);
        copyInto(cpuUsageHistory, e.cpuUsageHistory);
        copyInto(gpuUsageHistory, e.gpuUsageHistory);
        e.powerSum = powerSum;
        e.powerSamples = powerSamples;
        e.peakPowerW = peakPowerW;
        e.avgPowerW = avgPowerW;
        e.maxCpuTemp = maxCpuTemp;
        e.maxGpuTemp = maxGpuTemp;
        e.cpuUsageSum = cpuUsageSum;
        e.gpuUsageSum = gpuUsageSum;
        e.usageSamples = usageSamples;
        e.avgCpuUsage = avgCpuUsage;
        e.avgGpuUsage = avgGpuUsage;
        e.throttle = throttle;
        e.batteryStart = batteryStart;
        e.batteryEnd = batteryEnd;
        e.batteryUsedPct = batteryUsedPct;
        e.batteryUsedMah = batteryUsedMah;
        e.appRamKb = appRamKb;
        e.memPercent = memPercent;
        e.chargeStartUah = chargeStartUah;
        e.fanSamples = fanSamples;
        e.fanSum = fanSum;
        e.avgFanDuty = avgFanDuty;
        e.maxFanDuty = maxFanDuty;
        e.fanMode = fanMode;
        e.complete = complete;
        return e;
    }

    private static void copyInto(List<Integer> from, List<Integer> to) {
        if (from == null) return;
        int start = Math.max(0, from.size() - MAX_HISTORY);
        for (int i = start; i < from.size(); i++) {
            Integer v = from.get(i);
            if (v != null) to.add(v);
        }
    }

    /** Trim every history list to the bounded cap, keeping the newest samples. */
    void trimHistories() {
        trim(history);
        trim(cpuTempHistory);
        trim(gpuTempHistory);
        trim(cpuUsageHistory);
        trim(gpuUsageHistory);
    }

    private static void trim(List<Integer> list) {
        if (list == null) return;
        int extra = list.size() - MAX_HISTORY;
        if (extra > 0) list.subList(0, extra).clear();
    }

    private static String safeText(String value, int max) {
        if (value == null) return "";
        String out = value.trim();
        if (out.length() > max) out = out.substring(0, max).trim();
        return out;
    }

    private static void putHistory(JSONObject o, String key, List<Integer> list)
            throws org.json.JSONException {
        JSONArray arr = new JSONArray();
        if (list != null) {
            int start = Math.max(0, list.size() - MAX_HISTORY);
            for (int i = start; i < list.size(); i++) {
                Integer v = list.get(i);
                if (v != null) arr.put(v);
            }
        }
        o.put(key, arr);
    }

    private static void readHistory(JSONArray arr, List<Integer> out) {
        if (arr == null) return;
        int start = Math.max(0, arr.length() - MAX_HISTORY);
        for (int i = start; i < arr.length(); i++) {
            out.add(arr.optInt(i, 0));
        }
    }

    JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("label", safeText(appLabel, MAX_TEXT));
            o.put("pkg", safeText(pkg, MAX_TEXT));
            o.put("cls", safeText(cls, MAX_TEXT));
            if (emulatorLabel != null && !emulatorLabel.isEmpty()) {
                o.put("emulator", safeText(emulatorLabel, MAX_TEXT));
            }
            o.put("start", startMs);
            o.put("end", endMs);
            o.put("duration", durationMs);
            o.put("samples", samples);
            o.put("fpsSamples", fpsSamples);
            o.put("avgFps", avgFps);
            o.put("minFps", minFps);
            o.put("maxFps", maxFps);
            putHistory(o, "history", history);
            putHistory(o, "cpuHistory", cpuTempHistory);
            putHistory(o, "gpuHistory", gpuTempHistory);
            putHistory(o, "cpuUsageHistory", cpuUsageHistory);
            putHistory(o, "gpuUsageHistory", gpuUsageHistory);
            o.put("peakPower", peakPowerW);
            o.put("avgPower", avgPowerW);
            o.put("maxCpuTemp", maxCpuTemp);
            o.put("maxGpuTemp", maxGpuTemp);
            o.put("avgCpuUsage", avgCpuUsage);
            o.put("avgGpuUsage", avgGpuUsage);
            o.put("throttle", throttle);
            o.put("batteryStart", batteryStart);
            o.put("batteryEnd", batteryEnd);
            o.put("batteryUsedPct", batteryUsedPct);
            o.put("batteryUsedMah", batteryUsedMah);
            o.put("appRamKb", appRamKb);
            o.put("memPercent", memPercent);
            if (fanSamples > 0) {
                o.put("avgFanDuty", avgFanDuty);
                o.put("maxFanDuty", maxFanDuty);
            }
            if (fanMode != null && !fanMode.isEmpty()) {
                o.put("fanMode", safeText(fanMode, 32));
            }
            o.put("complete", complete);
            return o;
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    static PerfLogEntry fromJson(JSONObject o) {
        PerfLogEntry e = new PerfLogEntry();
        e.id = o.optLong("id", 0);
        e.appLabel = safeText(o.optString("label", ""), MAX_TEXT);
        e.pkg = safeText(o.optString("pkg", ""), MAX_TEXT);
        e.cls = safeText(o.optString("cls", ""), MAX_TEXT);
        e.emulatorLabel = safeText(o.optString("emulator", ""), MAX_TEXT);
        e.startMs = o.optLong("start", 0);
        e.endMs = o.optLong("end", 0);
        e.durationMs = o.optLong("duration", 0);
        e.samples = o.optInt("samples", 0);
        e.fpsSamples = o.optInt("fpsSamples", 0);
        e.avgFps = o.optInt("avgFps", 0);
        e.minFps = o.optInt("minFps", 0);
        e.maxFps = o.optInt("maxFps", 0);
        readHistory(o.optJSONArray("history"), e.history);
        readHistory(o.optJSONArray("cpuHistory"), e.cpuTempHistory);
        readHistory(o.optJSONArray("gpuHistory"), e.gpuTempHistory);
        readHistory(o.optJSONArray("cpuUsageHistory"), e.cpuUsageHistory);
        readHistory(o.optJSONArray("gpuUsageHistory"), e.gpuUsageHistory);
        e.peakPowerW = (float) o.optDouble("peakPower", 0);
        e.avgPowerW = (float) o.optDouble("avgPower", 0);
        e.maxCpuTemp = (float) o.optDouble("maxCpuTemp", 0);
        e.maxGpuTemp = (float) o.optDouble("maxGpuTemp", 0);
        e.avgCpuUsage = o.optInt("avgCpuUsage", 0);
        e.avgGpuUsage = o.optInt("avgGpuUsage", 0);
        e.throttle = safeText(o.optString("throttle", "NONE"), 24);
        if (e.throttle.isEmpty()) e.throttle = "NONE";
        e.batteryStart = o.optInt("batteryStart", -1);
        e.batteryEnd = o.optInt("batteryEnd", -1);
        e.batteryUsedPct = (float) o.optDouble("batteryUsedPct", 0);
        e.batteryUsedMah = (float) o.optDouble("batteryUsedMah", 0);
        e.appRamKb = o.optLong("appRamKb", 0);
        e.memPercent = o.optInt("memPercent", 0);
        e.avgFanDuty = o.optInt("avgFanDuty", -1);
        e.maxFanDuty = o.optInt("maxFanDuty", -1);
        e.fanMode = safeText(o.optString("fanMode", ""), 32);
        e.complete = o.optBoolean("complete", true);
        if (e.durationMs < 0) e.durationMs = 0;
        if (e.samples < 0) e.samples = 0;
        if (e.fpsSamples < 0) e.fpsSamples = 0;
        if (e.minFps < 0) e.minFps = 0;
        if (e.maxFps < 0) e.maxFps = 0;
        if (e.avgFps < 0) e.avgFps = 0;
        if (e.powerSamples < 0) e.powerSamples = 0;
        if (e.usageSamples < 0) e.usageSamples = 0;
        if (e.avgCpuUsage < 0) e.avgCpuUsage = 0;
        if (e.avgGpuUsage < 0) e.avgGpuUsage = 0;
        if (e.batteryStart < -1 || e.batteryStart > 100) e.batteryStart = -1;
        if (e.batteryEnd < -1 || e.batteryEnd > 100) e.batteryEnd = -1;
        if (e.memPercent < 0 || e.memPercent > 100) e.memPercent = 0;
        if (e.avgFanDuty < -1 || e.avgFanDuty > 100) e.avgFanDuty = -1;
        if (e.maxFanDuty < -1 || e.maxFanDuty > 100) e.maxFanDuty = -1;
        e.trimHistories();
        return e;
    }
}
