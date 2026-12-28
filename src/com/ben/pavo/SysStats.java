package com.ben.pavo;

import android.net.TrafficStats;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.util.Locale;

/** Reads CPU load from /proc/stat and device network throughput from TrafficStats. */
final class SysStats {
    private SysStats() {}

    private static final int MAX_CORES = 8;
    private static long lastBusy = -1;
    private static long lastTotal = -1;
    private static long lastBytes = -1;
    private static volatile boolean procStatBlocked;
    private static volatile Boolean cpuidleUsable;
    private static final long[] prevIdleUs = new long[MAX_CORES];
    private static final long[] prevIdleAt = new long[MAX_CORES];
    private static File[][] idleFiles;
    private static boolean idleFilesScanned;

    private static long[] parseCpuLine(String line) {
        if (line == null || !line.startsWith("cpu")) return null;
        try {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 5) return null;
            long total = 0;
            for (int i = 1; i < parts.length; i++) {
                total += Long.parseLong(parts[i]);
            }
            long idle = Long.parseLong(parts[4])
                    + (parts.length > 5 ? Long.parseLong(parts[5]) : 0);
            return new long[]{total - idle, total};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long[] readCpu() {
        if (!procStatBlocked) {
            try (BufferedReader r = new BufferedReader(new FileReader("/proc/stat"))) {
                long[] v = parseCpuLine(r.readLine());
                if (v != null) return v;
            } catch (Throwable ignored) {
            }
            procStatBlocked = true;
        }
        return null;
    }

    private static long[] readCpuRoot() {
        if (!PServer.available()) return null;
        String out = PServer.exec("head -n 1 /proc/stat 2>/dev/null", 700L);
        if (out == null || out.isEmpty()) return null;
        int nl = out.indexOf('\n');
        return parseCpuLine(nl >= 0 ? out.substring(0, nl) : out);
    }

    private static float statPercent(long[] cur) {
        float result = -1;
        if (lastBusy >= 0) {
            long dBusy = cur[0] - lastBusy;
            long dTotal = cur[1] - lastTotal;
            if (dTotal > 0) result = Math.max(0f, Math.min(100f, dBusy * 100f / dTotal));
        }
        lastBusy = cur[0];
        lastTotal = cur[1];
        return result;
    }

    private static void ensureIdleFiles(int cores) {
        if (idleFilesScanned) return;
        idleFilesScanned = true;
        idleFiles = new File[cores][];
        for (int i = 0; i < cores; i++) {
            File base = new File("/sys/devices/system/cpu/cpu" + i + "/cpuidle");
            java.util.ArrayList<File> list = new java.util.ArrayList<>();
            File[] states = base.listFiles();
            if (states != null) {
                for (File st : states) {
                    if (st == null || !st.isDirectory()) continue;
                    String name = readWord(new File(st, "name"));
                    if (name != null && name.toUpperCase(Locale.US).contains("POLL")) {
                        continue;
                    }
                    File time = new File(st, "time");
                    if (time.exists()) list.add(time);
                }
            }
            if (list.isEmpty()) {
                for (int k = 0; k < 4; k++) {
                    File f = new File(base, "state" + k + "/time");
                    if (f.exists()) list.add(f);
                }
            }
            if (!list.isEmpty()) idleFiles[i] = list.toArray(new File[0]);
        }
    }

    private static String readWord(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] data = new byte[64];
            int n = in.read(data);
            return n <= 0 ? null : new String(data, 0, n).trim();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean coreOnline(int core) {
        if (core == 0) return true;
        File f = new File("/sys/devices/system/cpu/cpu" + core + "/online");
        if (!f.exists()) return true;
        return "1".equals(readWord(f));
    }

    private static long idleTimeUs(int core) {
        if (idleFiles == null || core < 0 || core >= idleFiles.length) return -1;
        File[] files = idleFiles[core];
        if (files == null || files.length == 0) return -1;
        long total = 0;
        boolean found = false;
        for (File f : files) {
            String text = readWord(f);
            if (text == null) continue;
            try {
                long v = Long.parseLong(text);
                if (v >= 0) {
                    total += v;
                    found = true;
                }
            } catch (Throwable ignored) {
            }
        }
        return found ? total : -1;
    }

    private static boolean cpuidleUsable() {
        Boolean cached = cpuidleUsable;
        if (cached != null) return cached;
        ensureIdleFiles(MAX_CORES);
        boolean ok = idleTimeUs(0) >= 0;
        cpuidleUsable = ok;
        return ok;
    }

    /** CPU load from cpuidle residency when /proc/stat is hidden from apps. */
    private static float idlePercent() {
        long now = SystemClock.elapsedRealtime();
        int cores = Math.min(MAX_CORES, Math.max(1,
                Runtime.getRuntime().availableProcessors()));
        ensureIdleFiles(cores);
        int measured = 0;
        float sum = 0f;
        boolean any = false;
        for (int i = 0; i < cores; i++) {
            if (!coreOnline(i)) {
                prevIdleAt[i] = 0;
                continue;
            }
            long idleUs = idleTimeUs(i);
            if (idleUs < 0) {
                prevIdleAt[i] = 0;
                continue;
            }
            any = true;
            long at = prevIdleAt[i];
            long before = prevIdleUs[i];
            prevIdleUs[i] = idleUs;
            prevIdleAt[i] = now;
            if (at <= 0 || now <= at) continue;
            double elapsedUs = (now - at) * 1000.0;
            double idle = idleUs - before;
            if (elapsedUs <= 0 || idle < 0) continue;
            sum += (float) Math.max(0.0, Math.min(100.0,
                    100.0 * (1.0 - idle / elapsedUs)));
            measured++;
        }
        if (!any) return -2f;
        if (measured == 0) return -1f;
        return sum / measured;
    }

    /** @return CPU usage percent over the last sample, or -1 if unavailable. */
    static float cpuPercent() {
        // The performance overlay already samples /proc/stat through the
        // persistent root shell; reuse that smoothed value instead of spawning
        // a second root script every two seconds.
        float shared = PerfOverlayService.latestCpuPercent();
        if (shared >= 0f) return shared;
        long[] cur = readCpu();
        if (cur != null) return statPercent(cur);
        cur = readCpuRoot();
        if (cur != null) return statPercent(cur);
        // Last resort only. Frozen cpuidle timers on powered-down clusters
        // would report idle cores as 100% busy, so never prefer this on
        // devices where PServer/root can read /proc/stat.
        if (cpuidleUsable()) {
            float v = idlePercent();
            if (v > -1.5f) return v; // -1 warms up, otherwise 0..100
            cpuidleUsable = false;
        }
        return -1;
    }

    /** @return bytes/sec since the last sample, or -1 if unavailable. */
    static long netBytesPerSec(long dtMillis) {
        long total;
        try {
            total = TrafficStats.getTotalRxBytes() + TrafficStats.getTotalTxBytes();
        } catch (Throwable t) {
            return -1;
        }
        long result = -1;
        if (lastBytes >= 0 && total >= lastBytes && dtMillis > 0) {
            result = (total - lastBytes) * 1000 / dtMillis;
        }
        lastBytes = total;
        return result;
    }

    static String fmtRate(long bps) {
        if (bps < 0) return "--";
        if (bps < 1024) return bps + " B/s";
        if (bps < 1024 * 1024) return String.format(Locale.US, "%.0f KB/s", bps / 1024f);
        return String.format(Locale.US, "%.1f MB/s", bps / (1024f * 1024f));
    }
}
