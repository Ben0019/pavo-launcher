package com.ben.pavo;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Device I/O for the global Auto performance controller.
 *
 * <p>Direct sysfs/procfs reads are used whenever SELinux allows; blocked nodes
 * are batched into a single PServer shell call per tick to avoid per-file IPC
 * overhead. Slow-changing signals (battery, foreground app category, display
 * refresh rate) are polled every 2.5 s.
 */
final class AutoPerfDevice {
    private static final long SLOW_POLL_MS = 2500L;
    private static final Set<String> ROOT_ONLY =
            Collections.synchronizedSet(new HashSet<String>());

    private static final String[] EMULATOR_HINTS = {
            "retroarch", "dolphin", "ppsspp", "duckstation", "aethersx2",
            "nethersx2", "armsx2", "yuzu", "suyu", "citron", "eden",
            "sudachi", "ryujinx", "cemu", "vita3k", "melonds", "drastic",
            "flycast", "redream", "mupen64", "scummvm",
            "mobox", "gamehub", "rpcsx", "azahar", "lime3ds",
            "citra", "skyline", "strato", "exagear", "fex",
            "3dmark", "antutu", "geekbench"
    };

    final AutoPerfTuner.Tables tables = new AutoPerfTuner.Tables();
    PerfTuner.State lastState;
    int[] effCpus = {0, 1, 2, 3, 4, 5};
    int[] perfCpus = {6, 7};

    int effLoad = -1, effMax = -1, perfLoad = -1, perfMax = -1;
    int gpuBusy = -1;
    int liveFps;
    int liveFpsDeci;
    int low1Fps;
    int displayRefreshHz = 60;
    boolean foregroundGame;
    String foregroundPkg = "";
    float guardedTemp = 40f;
    boolean tempFailsafe;
    boolean tempDegraded;
    float batteryTemp;
    boolean charging;
    boolean screenOn = true;
    int thermalStatus = -1;

    private final long[] prevTotal = new long[8];
    private final long[] prevIdle = new long[8];
    private final boolean[] havePrev = new boolean[8];
    private final FanTempGuard tempGuard = new FanTempGuard();
    private int consecutiveTempFailures;

    private final int[] fpsHistory = new int[20];
    private int fpsHistCount;
    private int fpsHistPos;

    private String fpsPath = "/sys/class/drm/card0-sde-crtc-0/measured_fps";
    private String gpuBusyPath = "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage";
    private long lastSlowPollMs;
    private final Map<String, Boolean> gameCache = new HashMap<>();

    boolean init() {
        PerfTuner.State s = PerfTuner.readStateClocks();
        if (s == null || s.efficiency == null || s.efficiency.freqs.length == 0) {
            return false;
        }
        lastState = s;
        tables.eff = new AutoPerfTuner.Cluster();
        tables.eff.path = s.efficiency.path == null ? "" : s.efficiency.path;
        tables.eff.freqs = s.efficiency.freqs;
        DeviceProfile profile = DeviceProfile.get(null);
        boolean split = profile != null && profile.clusters.size() > 1;
        if (split && s.performance != null && s.performance.freqs.length > 0) {
            tables.perf = new AutoPerfTuner.Cluster();
            tables.perf.path = s.performance.path == null ? "" : s.performance.path;
            tables.perf.freqs = s.performance.freqs;
            perfCpus = s.performance.cpus != null && s.performance.cpus.length > 0
                    ? s.performance.cpus : new int[]{6, 7};
        } else {
            tables.perf = tables.eff;
            perfCpus = new int[0];
        }
        tables.gpuFreqs = s.gpu != null && s.gpu.freqs != null
                ? s.gpu.freqs : new int[0];
        effCpus = s.efficiency.cpus != null && s.efficiency.cpus.length > 0
                ? s.efficiency.cpus : new int[]{0, 1, 2, 3, 4, 5};

        discoverPaths();
        tempGuard.reset();
        consecutiveTempFailures = 0;
        fpsHistCount = fpsHistPos = 0;
        lastSlowPollMs = 0L;

        Map<String, String> batch = readFastBatch();
        updateCpuLoads(batch.get("/proc/stat"));
        parseFps(batch.get(fpsPath));
        return true;
    }

    private void discoverPaths() {
        File drmDir = new File("/sys/class/drm");
        File[] entries = drmDir.listFiles();
        if (entries != null) {
            for (File f : entries) {
                File m = new File(f, "measured_fps");
                if (m.exists()) {
                    fpsPath = m.getAbsolutePath();
                    break;
                }
            }
        }
        if (!new File(gpuBusyPath).exists() && new File("/sys/kernel/gpu/gpu_busy").exists()) {
            gpuBusyPath = "/sys/kernel/gpu/gpu_busy";
        }
    }

    /** Refreshes temperatures, loads, GPU/FPS, foreground app and battery for one tick. */
    AutoPerfTuner.Sample sample(Context context) {
        PerfTuner.State s = PerfTuner.readStateClocks();
        if (s != null) lastState = s;
        AutoPerfTuner.Sample sample = new AutoPerfTuner.Sample();
        if (s != null) {
            if (s.efficiency != null) sample.effCur = s.efficiency.cur;
            if (s.performance != null) sample.perfCur = s.performance.cur;
            if (s.gpu != null) sample.gpuCur = s.gpu.cur;
        }

        float cpu = ThermalSensors.cpuTemp();
        float cpuPkg = ThermalSensors.cpuPkgTemp();
        float cpuRaw = ThermalSensors.cpuTempRaw();
        float gpu = ThermalSensors.gpuTemp();
        sample.cpuTemp = cpu;
        sample.cpuPkgTemp = cpuPkg > 0f ? cpuPkg : cpu;
        sample.cpuMaxTemp = cpuRaw > 0f ? cpuRaw : cpu;
        sample.gpuTemp = gpu;
        float hottest = Math.max(sample.cpuPkgTemp > 0f ? sample.cpuPkgTemp : cpuRaw, gpu);
        if (hottest > 0f) {
            consecutiveTempFailures = 0;
        } else {
            consecutiveTempFailures++;
        }
        guardedTemp = tempGuard.resolve(hottest);
        tempFailsafe = consecutiveTempFailures >= 6;
        tempDegraded = hottest <= 0f;

        Map<String, String> fast = readFastBatch();
        updateCpuLoads(fast.get("/proc/stat"));
        gpuBusy = parseGpuBusy(fast.get(gpuBusyPath));
        parseFps(fast.get(fpsPath));

        long now = SystemClock.uptimeMillis();
        if (lastSlowPollMs == 0L || now - lastSlowPollMs >= SLOW_POLL_MS) {
            lastSlowPollMs = now;
            readBattery();
            updateDisplayRefresh(context);
            updateForegroundGame(context);
        }

        int fanPct = PerfTuner.fanPercent(context);
        if (fanPct >= 0) {
            sample.fanDuty = fanPct;
            sample.fanPeriod = 100;
        }
        return sample;
    }

    /** Reads /proc/stat, gpu_busy, and measured_fps; batches any root-only reads into 1 shell call. */
    private Map<String, String> readFastBatch() {
        Map<String, String> out = new HashMap<>(4);
        String[] paths = {"/proc/stat", gpuBusyPath, fpsPath};
        StringBuilder rootCmd = null;
        int rootCount = 0;
        for (int i = 0; i < paths.length; i++) {
            String path = paths[i];
            String direct = readDirect(path, i == 0);
            if (direct != null) {
                out.put(path, direct);
            } else if (PServer.available()) {
                if (rootCmd == null) rootCmd = new StringBuilder();
                if (rootCount > 0) rootCmd.append("; ");
                rootCmd.append("echo __P").append(i).append("__; ");
                if (i == 0) {
                    rootCmd.append("head -n 9 ").append(path).append(" 2>/dev/null");
                } else {
                    rootCmd.append("cat ").append(path).append(" 2>/dev/null");
                }
                rootCount++;
            }
        }
        if (rootCmd != null && rootCount > 0) {
            String raw = PerfTuner.Root.run(rootCmd.toString());
            if (raw != null && !raw.isEmpty()) {
                int currentIdx = -1;
                StringBuilder buf = new StringBuilder();
                for (String line : raw.split("\n")) {
                    if (line.startsWith("__P") && line.endsWith("__") && line.length() == 6) {
                        if (currentIdx >= 0 && currentIdx < paths.length) {
                            out.put(paths[currentIdx], buf.toString().trim());
                        }
                        buf.setLength(0);
                        try {
                            currentIdx = Integer.parseInt(line.substring(3, 4));
                        } catch (NumberFormatException ignored) {
                            currentIdx = -1;
                        }
                    } else if (currentIdx >= 0) {
                        if (buf.length() > 0) buf.append('\n');
                        buf.append(line);
                    }
                }
                if (currentIdx >= 0 && currentIdx < paths.length) {
                    out.put(paths[currentIdx], buf.toString().trim());
                }
            }
        }
        return out;
    }

    private void updateDisplayRefresh(Context context) {
        if (context == null) return;
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (d != null) {
                int hz = Math.round(d.getRefreshRate());
                if (hz >= 30 && hz <= 240) displayRefreshHz = hz;
            }
        } catch (Throwable ignored) {
        }
    }

    private void updateForegroundGame(Context context) {
        if (context == null) return;
        ForegroundApp.request(context);
        String pkg = ForegroundApp.read(context);
        if (pkg == null || pkg.isEmpty()) {
            foregroundPkg = "";
            foregroundGame = false;
            return;
        }
        if (pkg.equals(foregroundPkg)) return;
        foregroundPkg = pkg;
        Boolean cached = gameCache.get(pkg);
        if (cached != null) {
            foregroundGame = cached;
            return;
        }
        boolean isGame = detectGamePackage(context, pkg);
        gameCache.put(pkg, isGame);
        foregroundGame = isGame;
    }

    private static boolean detectGamePackage(Context context, String pkg) {
        if (pkg.equals(context.getPackageName())
                || pkg.equals("com.android.systemui")
                || pkg.equals("android")
                || pkg.equals("com.ludashi.benchmark")) {
            return false;
        }
        String lower = pkg.toLowerCase(Locale.US);
        for (String hint : EMULATOR_HINTS) {
            if (lower.contains(hint)) return true;
        }
        try {
            ApplicationInfo ai = context.getPackageManager().getApplicationInfo(pkg, 0);
            if (Build.VERSION.SDK_INT >= 26 && ai.category == ApplicationInfo.CATEGORY_GAME) {
                return true;
            }
            if ((ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void updateCpuLoads(String text) {
        if (text == null || text.isEmpty()) {
            effLoad = effMax = perfLoad = perfMax = -1;
            return;
        }
        long[] total = new long[8];
        long[] idle = new long[8];
        boolean[] seen = new boolean[8];
        for (String line : text.split("\n")) {
            if (!line.startsWith("cpu") || line.startsWith("cpu ")) continue;
            String[] p = line.trim().split("\\s+");
            if (p.length < 5) continue;
            int cpu;
            try {
                cpu = Integer.parseInt(p[0].substring(3));
            } catch (Throwable ignored) {
                continue;
            }
            if (cpu < 0 || cpu >= 8) continue;
            long sum = 0;
            int fields = Math.min(8, p.length - 1);
            for (int i = 1; i <= fields; i++) {
                sum += parseLong(p[i]);
            }
            long id = parseLong(p[4]) + (p.length > 5 ? parseLong(p[5]) : 0L);
            total[cpu] = sum;
            idle[cpu] = id;
            seen[cpu] = true;
        }
        double effSum = 0, perfSum = 0;
        int effN = 0, perfN = 0;
        int eMax = -1, pMax = -1;
        for (int cpu = 0; cpu < 8; cpu++) {
            if (!seen[cpu]) continue;
            if (havePrev[cpu]) {
                long dt = total[cpu] - prevTotal[cpu];
                long di = idle[cpu] - prevIdle[cpu];
                if (dt > 0) {
                    if (di < 0) di = 0;
                    if (di > dt) di = dt;
                    int pct = (int) Math.round(100.0 * (dt - di) / dt);
                    if (contains(effCpus, cpu)) {
                        effSum += pct;
                        effN++;
                        if (pct > eMax) eMax = pct;
                    } else if (contains(perfCpus, cpu)) {
                        perfSum += pct;
                        perfN++;
                        if (pct > pMax) pMax = pct;
                    }
                }
            }
            prevTotal[cpu] = total[cpu];
            prevIdle[cpu] = idle[cpu];
            havePrev[cpu] = true;
        }
        effLoad = effN > 0 ? (int) Math.round(effSum / effN) : -1;
        effMax = eMax;
        perfLoad = perfN > 0 ? (int) Math.round(perfSum / perfN) : -1;
        perfMax = pMax;
    }

    private static int parseGpuBusy(String v) {
        if (v == null || v.isEmpty()) return -1;
        v = v.replace("%", "").trim();
        int sp = v.indexOf(' ');
        if (sp > 0) v = v.substring(0, sp);
        try {
            return Math.max(0, Math.min(100, Integer.parseInt(v.trim())));
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void parseFps(String v) {
        if (v == null || v.isEmpty()) {
            liveFps = 0;
            liveFpsDeci = 0;
            low1Fps = 0;
            return;
        }
        int at = v.indexOf("fps:");
        if (at < 0) {
            liveFps = 0;
            liveFpsDeci = 0;
            low1Fps = 0;
            return;
        }
        String tail = v.substring(at + 4).trim();
        int sp = tail.indexOf(' ');
        if (sp > 0) tail = tail.substring(0, sp);
        try {
            float parsed = Float.parseFloat(tail);
            if (parsed < 0f || Float.isNaN(parsed) || Float.isInfinite(parsed)) parsed = 0f;
            liveFpsDeci = Math.round(parsed * 10f);
            liveFps = Math.round(parsed);
            if (liveFps >= 10) {
                fpsHistory[fpsHistPos] = liveFps;
                fpsHistPos = (fpsHistPos + 1) % fpsHistory.length;
                if (fpsHistCount < fpsHistory.length) fpsHistCount++;
                int[] sorted = Arrays.copyOf(fpsHistory, fpsHistCount);
                Arrays.sort(sorted);
                low1Fps = sorted[0];
            } else {
                fpsHistCount = fpsHistPos = 0;
                low1Fps = liveFps;
            }
        } catch (Throwable ignored) {
            liveFps = 0;
            liveFpsDeci = 0;
            low1Fps = 0;
        }
    }

    private void readBattery() {
        String t = null;
        String[] tempPaths = {
                "/sys/class/power_supply/battery/temp",
                "/sys/class/qcom-battery/temp"
        };
        for (String path : tempPaths) {
            if (!new File(path).exists()) continue;
            t = readLine(path);
            if (t != null) break;
        }
        // Missing battery temperature must not look like 0 C (which disables
        // the battery thermal emergency); use a mild ambient fail-safe.
        batteryTemp = 30f;
        if (t != null) {
            try {
                int raw = Integer.parseInt(t.trim());
                if (raw > 0) batteryTemp = raw / 10f;
            } catch (Throwable ignored) {
            }
        }
        String st = readLine("/sys/class/power_supply/battery/status");
        charging = st != null && st.contains("Charging");
    }

    private static boolean contains(int[] values, int want) {
        if (values == null) return false;
        for (int v : values) if (v == want) return true;
        return false;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String readDirect(String path, boolean multiLine) {
        if (ROOT_ONLY.contains(path)) return null;
        if (multiLine) {
            try (FileInputStream in = new FileInputStream(path)) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] data = new byte[4096];
                int n;
                while ((n = in.read(data)) > 0 && buf.size() < 16384) {
                    buf.write(data, 0, n);
                }
                if (buf.size() > 0) return new String(buf.toByteArray(), "UTF-8");
            } catch (Throwable ignored) {
                ROOT_ONLY.add(path);
            }
            return null;
        }
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line = r.readLine();
            if (line != null) return line.trim();
        } catch (Throwable ignored) {
            ROOT_ONLY.add(path);
        }
        return null;
    }

    private static String readLine(String path) {
        String direct = readDirect(path, false);
        if (direct != null) return direct;
        if (!PServer.available()) return null;
        String out = PerfTuner.Root.run("cat " + path + " 2>/dev/null");
        return out == null || out.isEmpty() || out.startsWith("cat:") ? null : out.trim();
    }
}
