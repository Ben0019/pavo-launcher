package com.ben.pavo;

import android.content.ContentResolver;
import android.content.Context;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Root-backed CPU/GPU/fan control for the built-in performance tuner.
 * Only uses frequencies and governors the kernel already advertises.
 */
final class PerfTuner {

    static final int FAN_OFF = 0;
    static final int FAN_LOW = 1;
    static final int FAN_SMART = 4;
    static final int FAN_HIGH = 5;
    static final int FAN_MANUAL = 6;

    static final String[] FAN_MODE_LABELS = {"OFF", "LOW", "STOCK", "HIGH", "MANUAL"};
    static final int[] FAN_MODE_VALUES = {FAN_OFF, FAN_LOW, FAN_SMART, FAN_HIGH, FAN_MANUAL};

    static final class Cpu {
        int policy;
        String path;
        String label;
        int cores;
        int[] cpus = new int[0];
        int floorMin;
        int[] freqs = new int[0];
        String[] governors = new String[0];
        String governor;
        int min;
        int max;
        int cur;
    }

    static final class Gpu {
        int[] freqs = new int[0];
        String[] governors = new String[0];
        String governor;
        int min;
        int max;
        int cur;
    }

    static final class Fan {
        int mode = FAN_SMART;
        int speedPref = 25000;
        int state;
        int enable = -1;
        int duty;
        int period;
        int rpm;
    }

    static final class State {
        Cpu efficiency;
        Cpu performance;
        Gpu gpu;
        Fan fan;
        int performanceMode;
        float cpuTemp;
        float gpuTemp;
        boolean root;
    }

    private PerfTuner() {}

    /** Some Odin kernels expose PWM duty but report a zero tach value. */
    /** RPM ceiling reported by the fan node, or a conservative 10k fallback. */
    static int fanMaxRpm() {
        DeviceProfile p = profile();
        return p.fanMaxRpm > 0 ? p.fanMaxRpm : 10000;
    }

    /**
     * Estimates RPM from duty when the fan node has no tachometer reading.
     * The ceiling comes from the node when it exposes one, so a 5k or 15k
     * blower is scaled correctly instead of assuming one fixed multiplier.
     */
    static int estimatedRpm(int dutyPercent) {
        if (dutyPercent <= 0) return 0;
        int duty = Math.max(0, Math.min(100, dutyPercent));
        return Math.round(duty * fanMaxRpm() / 100f);
    }

    static State readState(Context context) {
        State s = new State();
        readCpus(s, true);
        s.gpu = readGpu(true);
        s.fan = readFan(context);
        s.performanceMode = settingInt(context, "performance_mode", 0);
        readTemps(s);
        s.root = Root.isReady();
        return s;
    }

    private static int settingInt(Context context, String key, int def) {
        if (context == null) return def;
        try {
            return Settings.System.getInt(context.getContentResolver(), key, def);
        } catch (Throwable ignored) {
            return def;
        }
    }

    /**
     * Reads the same visible state without ever waiting for su/PServer. Used to
     * bind the tuner controls on the first frame; the privileged refresh follows
     * on the worker thread.
     */
    static State readStateLocal(Context context) {
        State s = new State();
        readCpus(s, false);
        s.gpu = readGpu(false);
        s.fan = readFanLocal(context);
        s.performanceMode = settingInt(context, "performance_mode", 0);
        readTemps(s);
        s.root = Root.isReady();
        return s;
    }

    static final Object CLOCK_LOCK = new Object();

    /** Highest supported frequency at or below target (never exceeds a cap). */
    static int snapMax(int[] values, int target) {
        if (values == null || values.length == 0) return target;
        int best = -1;
        int lowest = Integer.MAX_VALUE;
        for (int v : values) {
            if (v <= 0) continue;
            if (v < lowest) lowest = v;
            if (v <= target && v > best) best = v;
        }
        if (best > 0) return best;
        return lowest == Integer.MAX_VALUE ? target : lowest;
    }

    /** Lowest supported frequency at or above target, clamped to the table. */
    static int snapMin(int[] values, int target) {
        if (values == null || values.length == 0) return target;
        int best = Integer.MAX_VALUE;
        int highest = 0;
        for (int v : values) {
            if (v <= 0) continue;
            if (v > highest) highest = v;
            if (v >= target && v < best) best = v;
        }
        if (best != Integer.MAX_VALUE) return best;
        return highest > 0 ? highest : target;
    }

    /** A governor the target cluster actually advertises. */
    static String resolveGovernor(Cpu c, String requested) {
        if (c == null) {
            return requested != null && requested.matches("[A-Za-z0-9_\\-]+")
                    ? requested : "";
        }
        String want = requested == null ? "" : requested.trim();
        if (c.governors == null || c.governors.length == 0) {
            if (!want.isEmpty() && want.matches("[A-Za-z0-9_\\-]+")) return want;
            String cur = c.governor == null ? "" : c.governor.trim();
            return cur.matches("[A-Za-z0-9_\\-]+") ? cur : "";
        }
        if (!want.isEmpty()) {
            for (String g : c.governors) if (want.equals(g)) return g;
        }
        for (String pref : new String[]{"walt", "schedutil", "interactive"}) {
            for (String g : c.governors) if (pref.equals(g)) return g;
        }
        String cur = c.governor == null ? "" : c.governor.trim();
        for (String g : c.governors) if (cur.equals(g)) return g;
        for (String g : c.governors) if (g != null && !g.isEmpty()) return g;
        return "";
    }

    /** Lightweight CPU/GPU temperature read for the fan curve worker. */
    static float[] readTemperatures() {
        State s = new State();
        readTemps(s);
        return new float[]{s.cpuTemp, s.gpuTemp};
    }

    /**
     * Same as {@link #readTemperatures()} but includes every CPU junction
     * sensor. The filtered sensor reads tens of degrees below the real die
     * under load on the Odin 3, which made the fan curve think a 100 °C chip
     * was idling at 35 °C.
     */
    static float[] readTemperaturesRaw() {
        return new float[]{ThermalSensors.cpuTempRaw(), ThermalSensors.gpuTemp()};
    }

    static State readStateForHold(Context context) {
        State s = new State();
        readCpus(s, true);
        s.gpu = readGpu(true);
        readTemps(s);
        s.root = Root.isReady();
        return s;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Object[]>
            STATIC_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private static int[] readIntsStatic(String path) {
        long now = android.os.SystemClock.uptimeMillis();
        Object[] c = STATIC_CACHE.get(path);
        if (c != null && now < (Long) c[1]) return (int[]) c[0];
        int[] v = readInts(path, true);
        if (v.length > 0) STATIC_CACHE.put(path, new Object[]{v, now + 30_000L});
        return v;
    }

    private static String[] readWordsStatic(String path) {
        long now = android.os.SystemClock.uptimeMillis();
        Object[] c = STATIC_CACHE.get(path);
        if (c != null && now < (Long) c[1]) return (String[]) c[0];
        String[] v = readWords(path, true);
        if (v.length > 0) STATIC_CACHE.put(path, new Object[]{v, now + 30_000L});
        return v;
    }

    /**
     * Clock-only state for the Auto controller. Static tables are cached and
     * any hidden live nodes are read in one batched root shell call instead of
     * one PServer script per node per tick.
     */
    static State readStateClocks() {
        State s = new State();
        DeviceProfile p = profile();
        s.efficiency = readCpuFast(p == null ? null : p.efficiency(), "EFFICIENCY");
        s.performance = readCpuFast(p == null ? null : p.performance(), "PERFORMANCE");
        s.gpu = readGpuFast(p);
        java.util.List<String> paths = new java.util.ArrayList<>();
        if (s.efficiency != null && s.efficiency.path != null) {
            String b = s.efficiency.path;
            paths.add(b + "/scaling_min_freq");
            paths.add(b + "/scaling_max_freq");
            paths.add(b + "/scaling_cur_freq");
        }
        if (s.performance != null && s.performance.path != null) {
            String b = s.performance.path;
            paths.add(b + "/scaling_min_freq");
            paths.add(b + "/scaling_max_freq");
            paths.add(b + "/scaling_cur_freq");
        }
        String base = p == null || p.gpuPath == null ? "" : p.gpuPath;
        if (s.gpu != null && !base.isEmpty()) {
            String dir = p.kgsl ? base + "/devfreq" : base;
            paths.add(dir + "/min_freq");
            paths.add(dir + "/max_freq");
            paths.add(dir + "/cur_freq");
        }
        java.util.Map<String, Integer> vals = readLiveBatch(paths);
        int pos = 0;
        if (s.efficiency != null && s.efficiency.path != null) {
            s.efficiency.min = vals.getOrDefault(paths.get(pos++), 0);
            s.efficiency.max = vals.getOrDefault(paths.get(pos++), 0);
            s.efficiency.cur = vals.getOrDefault(paths.get(pos++), 0);
        }
        if (s.performance != null && s.performance.path != null) {
            s.performance.min = vals.getOrDefault(paths.get(pos++), 0);
            s.performance.max = vals.getOrDefault(paths.get(pos++), 0);
            s.performance.cur = vals.getOrDefault(paths.get(pos++), 0);
        }
        if (s.gpu != null && !base.isEmpty()) {
            s.gpu.min = vals.getOrDefault(paths.get(pos++), 0);
            s.gpu.max = vals.getOrDefault(paths.get(pos++), 0);
            s.gpu.cur = vals.getOrDefault(paths.get(pos++), 0);
        }
        if (s.efficiency != null && s.efficiency.max <= 0 && s.efficiency.freqs.length > 0) {
            s.efficiency.max = s.efficiency.freqs[s.efficiency.freqs.length - 1];
        }
        if (s.performance != null && s.performance.max <= 0
                && s.performance.freqs.length > 0) {
            s.performance.max = s.performance.freqs[s.performance.freqs.length - 1];
        }
        if (s.gpu != null && s.gpu.max <= 0 && s.gpu.freqs.length > 0) {
            s.gpu.max = s.gpu.freqs[s.gpu.freqs.length - 1];
        }
        s.root = Root.isReady();
        return s;
    }

    private static java.util.Map<String, Integer> readLiveBatch(java.util.List<String> paths) {
        java.util.Map<String, Integer> out = new java.util.HashMap<>();
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (String path : paths) {
            int direct = readIntQuietOr(path, Integer.MIN_VALUE);
            if (direct != Integer.MIN_VALUE) out.put(path, direct);
            else missing.add(path);
        }
        if (missing.isEmpty() || !Root.ensure()) return out;
        StringBuilder cmd = new StringBuilder("for f in");
        for (String path : missing) cmd.append(" '").append(path).append("'");
        cmd.append("; do echo __P__; cat \"$f\" 2>/dev/null; done");
        String raw = Root.run(cmd.toString());
        if (raw == null || raw.isEmpty()) return out;
        int idx = -1;
        for (String line : raw.split("\n")) {
            if ("__P__".equals(line.trim())) {
                idx++;
            } else if (idx >= 0 && idx < missing.size()) {
                int v = parseInt(line);
                if (v > 0) out.put(missing.get(idx), v);
            }
        }
        return out;
    }

    private static Cpu readCpuFast(DeviceProfile.Cluster cluster, String fallbackLabel) {
        Cpu c = new Cpu();
        String base;
        if (cluster != null) {
            c.path = cluster.path;
            c.policy = -1;
            c.label = cluster.label == null || cluster.label.isEmpty()
                    ? fallbackLabel : cluster.label;
            c.cores = cluster.cores();
            c.cpus = cluster.cpus;
            c.floorMin = cluster.min > 0 ? cluster.min : 384000;
            base = cluster.path;
        } else {
            c.label = fallbackLabel;
            c.cores = 1;
            c.floorMin = 384000;
            base = "/sys/devices/system/cpu/cpufreq/policy0";
        }
        c.freqs = readIntsStatic(base + "/scaling_available_frequencies");
        if (c.freqs.length == 0) c.freqs = readIntsStatic(base + "/scaling_freq_table");
        if (c.freqs.length == 0) {
            int lo = readInt(base + "/cpuinfo_min_freq", true);
            int hi = readInt(base + "/cpuinfo_max_freq", true);
            if (lo > 0 && hi > lo) c.freqs = new int[]{lo, hi};
        }
        Arrays.sort(c.freqs);
        c.governors = readWordsStatic(base + "/scaling_available_governors");
        c.governor = readWordQuiet(base + "/scaling_governor");
        return c;
    }

    private static Gpu readGpuFast(DeviceProfile p) {
        Gpu g = new Gpu();
        String base = p == null || p.gpuPath == null ? "" : p.gpuPath;
        if (base.isEmpty()) return g;
        if (p.kgsl) {
            g.freqs = readIntsStatic(base + "/devfreq/available_frequencies");
            if (g.freqs.length == 0) {
                g.freqs = readIntsStatic(base + "/gpu_available_frequencies");
            }
            if (g.freqs.length == 0) {
                int[] mhz = readIntsStatic("/sys/kernel/gpu/gpu_freq_table");
                if (mhz.length > 0) {
                    g.freqs = new int[mhz.length];
                    for (int i = 0; i < mhz.length; i++) g.freqs[i] = mhz[i] * 1_000_000;
                }
            }
            Arrays.sort(g.freqs);
            g.governors = readWordsStatic(base + "/devfreq/available_governors");
            g.governor = readWordQuiet(base + "/devfreq/governor");
        } else {
            g.freqs = readIntsStatic(base + "/available_frequencies");
            Arrays.sort(g.freqs);
            g.governors = readWordsStatic(base + "/available_governors");
            g.governor = readWordQuiet(base + "/governor");
        }
        return g;
    }

    static float[] temperatures() {
        State s = new State();
        readTemps(s);
        return new float[]{s.cpuTemp, s.gpuTemp};
    }

    private static DeviceProfile profile() {
        return DeviceProfile.get(null);
    }

    private static void readCpus(State s, boolean allowRoot) {
        DeviceProfile p = profile();
        s.efficiency = readCpu(p == null ? null : p.efficiency(), "EFFICIENCY", allowRoot);
        s.performance = readCpu(p == null ? null : p.performance(), "PERFORMANCE", allowRoot);
    }

    private static Cpu readCpu(DeviceProfile.Cluster cluster, String fallbackLabel,
                               boolean allowRoot) {
        Cpu c = new Cpu();
        String base;
        if (cluster != null) {
            c.path = cluster.path;
            c.policy = -1;
            c.label = cluster.label == null || cluster.label.isEmpty()
                    ? fallbackLabel : cluster.label;
            c.cores = cluster.cores();
            c.cpus = cluster.cpus;
            c.floorMin = cluster.min > 0 ? cluster.min : 384000;
            base = cluster.path;
        } else {
            c.label = fallbackLabel;
            c.cores = 1;
            c.floorMin = 384000;
            base = "/sys/devices/system/cpu/cpufreq/policy0";
        }
        c.freqs = readInts(base + "/scaling_available_frequencies", allowRoot);
        if (c.freqs.length == 0) {
            c.freqs = readInts(base + "/scaling_freq_table", allowRoot);
        }
        if (c.freqs.length == 0) {
            int lo = readInt(base + "/cpuinfo_min_freq", allowRoot);
            int hi = readInt(base + "/cpuinfo_max_freq", allowRoot);
            if (lo > 0 && hi > lo) c.freqs = new int[]{lo, hi};
        }
        Arrays.sort(c.freqs);
        c.governors = readWords(base + "/scaling_available_governors", allowRoot);
        c.governor = readWord(base + "/scaling_governor", allowRoot);
        c.min = readInt(base + "/scaling_min_freq", allowRoot);
        c.max = readInt(base + "/scaling_max_freq", allowRoot);
        c.cur = readInt(base + "/scaling_cur_freq", allowRoot);
        if (c.max <= 0 && c.freqs.length > 0) c.max = c.freqs[c.freqs.length - 1];
        if (c.min <= 0) c.min = c.floorMin;
        return c;
    }

    private static Gpu readGpu(boolean allowRoot) {
        Gpu g = new Gpu();
        DeviceProfile p = profile();
        String base = p == null || p.gpuPath == null ? "" : p.gpuPath;
        if (base.isEmpty()) return g;
        if (p.kgsl) {
            g.freqs = readInts(base + "/devfreq/available_frequencies", allowRoot);
            if (g.freqs.length == 0) {
                g.freqs = readInts(base + "/gpu_available_frequencies", allowRoot);
            }
            if (g.freqs.length == 0) {
                // Vendor interface on some Odin kernels lists MHz, not Hz.
                int[] mhz = readInts("/sys/kernel/gpu/gpu_freq_table", allowRoot);
                if (mhz.length > 0) {
                    g.freqs = new int[mhz.length];
                    for (int i = 0; i < mhz.length; i++) g.freqs[i] = mhz[i] * 1_000_000;
                }
            }
            Arrays.sort(g.freqs);
            g.governors = readWords(base + "/devfreq/available_governors", allowRoot);
            g.governor = readWord(base + "/devfreq/governor", allowRoot);
            g.min = readInt(base + "/devfreq/min_freq", allowRoot);
            g.max = readInt(base + "/devfreq/max_freq", allowRoot);
            g.cur = readInt(base + "/devfreq/cur_freq", allowRoot);
        } else {
            g.freqs = readInts(base + "/available_frequencies", allowRoot);
            Arrays.sort(g.freqs);
            g.governors = readWords(base + "/available_governors", allowRoot);
            g.governor = readWord(base + "/governor", allowRoot);
            g.min = readInt(base + "/min_freq", allowRoot);
            g.max = readInt(base + "/max_freq", allowRoot);
            g.cur = readInt(base + "/cur_freq", allowRoot);
        }
        if (g.max <= 0 && g.freqs.length > 0) g.max = g.freqs[g.freqs.length - 1];
        return g;
    }

    private static String fanDir() {
        DeviceProfile p = profile();
        String d = p == null ? null : p.fanDir;
        return d == null ? "" : d;
    }

    /** Fan sysfs directory, for the root watchdog's direct-hwmon fallback. */
    static String fanDirPath() {
        return fanDir();
    }

    /**
     * True when the fan is exposed as a Linux hwmon pwm1 node instead of the
     * Odin gpio PWM duty/period pair. LineageOS uses the mainline pwm-fan
     * driver (0..255 + pwm1_enable) and has no vendor settings daemon.
     */
    static boolean fanIsHwmon() {
        String dir = fanDir();
        if (dir.isEmpty()) return false;
        return new File(dir, "pwm1").exists() && !new File(dir, "duty").exists();
    }

    private static Fan readFan(Context context) {
        Fan f = new Fan();
        f.mode = settingInt(context, "fan_mode", FAN_SMART);
        f.speedPref = settingInt(context, "fan_speed", 25000);
        readFanNodes(f, true);
        return f;
    }

    private static Fan readFanLocal(Context context) {
        Fan f = new Fan();
        f.mode = settingInt(context, "fan_mode", FAN_SMART);
        f.speedPref = settingInt(context, "fan_speed", 25000);
        readFanNodes(f, false);
        return f;
    }

    private static void readFanNodes(Fan f, boolean allowRoot) {
        String dir = fanDir();
        if (dir.isEmpty()) return;
        if (fanIsHwmon()) {
            int pwm = readFanNode(dir + "/pwm1", allowRoot);
            int enable = readFanNode(dir + "/pwm1_enable", allowRoot);
            f.period = 255;
            f.enable = enable;
            f.duty = Math.max(0, pwm);
            f.state = enable >= 0 ? (enable != 0 ? 1 : 0)
                    : (f.duty > 0 ? 1 : 0);
            f.rpm = Math.max(0, readFanNode(dir + "/fan1_input", allowRoot));
            return;
        }
        f.state = Math.max(0, readFanNode(dir + "/state", allowRoot));
        f.duty = Math.max(0, readFanNode(dir + "/duty", allowRoot));
        f.period = Math.max(0, readFanNode(dir + "/period", allowRoot));
        f.rpm = Math.max(0, readFanNode(dir + "/speed", allowRoot));
    }

    private static final java.util.Set<String> ROOT_READ_PATHS =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private static final java.util.concurrent.ConcurrentHashMap<String, Object[]>
            ROOT_READ_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private static int readFanNode(String path, boolean allowRoot) {
        if (!ROOT_READ_PATHS.contains(path)) {
            int direct = readIntQuietOr(path, Integer.MIN_VALUE);
            if (direct != Integer.MIN_VALUE) return direct;
            ROOT_READ_PATHS.add(path);
        }
        if (allowRoot && new File(path).exists() && Root.ensure()) {
            long now = android.os.SystemClock.uptimeMillis();
            Object[] cached = ROOT_READ_CACHE.get(path);
            if (cached != null && now - (Long) cached[1] < 400L) {
                return (Integer) cached[0];
            }
            int value = parseInt(Root.run("cat " + path));
            if (value != -1) ROOT_READ_CACHE.put(path, new Object[]{value, now});
            return value;
        }
        return -1;
    }

    private static int readIntQuietOr(String path, int def) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line = r.readLine();
            if (line == null) return def;
            return Integer.parseInt(line.trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static void readTemps(State s) {
        s.cpuTemp = ThermalSensors.cpuTemp();
        s.gpuTemp = ThermalSensors.gpuTemp();
    }

    static boolean prepare() {
        if (!Root.ensure()) return false;
        boolean cpu = Root.writeOk(chmodCpu());
        boolean gpu = Root.writeOk(chmodGpu());
        return cpu && gpu;
    }

    /** PServer-only command helper that respects the binder's 250-byte limit. */
    private static boolean runPrivileged(String command) {
        if (command == null || command.isEmpty() || !PServer.available()) return false;
        if (command.length() <= 250) return PServer.run(command);
        PServer.exec(command, 3000L);
        return !PServer.lastExecTimedOut() && !PServer.lastExecFailed();
    }

    private static String chmodCpu() {
        StringBuilder b = new StringBuilder();
        for (DeviceProfile.Cluster c : profile().clusters) {
            if (b.length() > 0) b.append("; ");
            b.append("chmod 644 ").append(c.path)
                    .append("/scaling_max_freq ").append(c.path)
                    .append("/scaling_min_freq ").append(c.path)
                    .append("/scaling_governor 2>/dev/null || true");
        }
        return b.toString();
    }

    private static String chmodGpu() {
        DeviceProfile p = profile();
        if (p.gpuPath == null || p.gpuPath.isEmpty()) return "true";
        if (p.kgsl) {
            return "chmod 644 " + p.gpuPath + "/max_gpuclk " + p.gpuPath
                    + "/devfreq/max_freq " + p.gpuPath + "/devfreq/min_freq "
                    + p.gpuPath + "/devfreq/governor 2>/dev/null || true"
                    + "; chmod 644 /sys/kernel/gpu/gpu_max_clock"
                    + " /sys/kernel/gpu/gpu_min_clock 2>/dev/null || true";
        }
        return "chmod 644 " + p.gpuPath + "/max_freq " + p.gpuPath
                + "/min_freq " + p.gpuPath + "/governor 2>/dev/null || true";
    }

    /**
     * PServer-only preparation for the benchmark. It deliberately never touches
     * su, so a missing PServer leaves the stress test read-only instead of
     * prompting for root.
     */
    static boolean preparePServer() {
        if (!PServer.available()) return false;
        boolean ok = true;
        for (DeviceProfile.Cluster c : profile().clusters) {
            ok &= runPrivileged("chmod 644 " + c.path + "/scaling_max_freq "
                    + c.path + "/scaling_min_freq " + c.path + "/scaling_governor"
                    + " 2>/dev/null || true");
            for (int cpu : c.cpus) {
                ok &= runPrivileged("chmod 644 /sys/devices/system/cpu/cpu" + cpu
                        + "/cpufreq/scaling_max_freq /sys/devices/system/cpu/cpu"
                        + cpu + "/cpufreq/scaling_min_freq 2>/dev/null || true");
            }
        }
        ok &= runPrivileged("(" + chmodGpu() + ") 2>/dev/null || true");
        return ok;
    }

    static boolean setCpuPServer(Cpu c, int max, int min, String governor) {
        if (c == null || c.freqs.length == 0 || !PServer.available() || max <= 0) return false;
        synchronized (CLOCK_LOCK) {
            int lowest = c.freqs[0];
            int floor = Math.max(c.floorMin, lowest);
            int wantMin = Math.max(floor, min);
            int wantMax = Math.max(wantMin, max);
            wantMax = snapMax(c.freqs, wantMax);
            wantMin = Math.min(wantMax, snapMin(c.freqs, wantMin));
            String d = cpuPath(c);
            String gov = resolveGovernor(c, governor);
            boolean ok = true;
            if (!gov.isEmpty()) {
                ok &= runPrivileged("echo " + gov + " > " + d + "/scaling_governor");
            }
            ok &= runPrivileged("echo " + lowest + " > " + d + "/scaling_min_freq");
            ok &= runPrivileged("echo " + wantMax + " > " + d + "/scaling_max_freq");
            ok &= runPrivileged("echo " + wantMin + " > " + d + "/scaling_min_freq");
            for (int cpu : c.cpus) {
                ok &= runPrivileged("echo " + lowest + " > /sys/devices/system/cpu/cpu"
                        + cpu + "/cpufreq/scaling_min_freq");
            }
            for (int cpu : c.cpus) {
                ok &= runPrivileged("echo " + wantMax + " > /sys/devices/system/cpu/cpu"
                        + cpu + "/cpufreq/scaling_max_freq");
            }
            for (int cpu : c.cpus) {
                ok &= runPrivileged("echo " + wantMin + " > /sys/devices/system/cpu/cpu"
                        + cpu + "/cpufreq/scaling_min_freq");
            }
            return ok;
        }
    }

    static boolean setGpuPServer(Gpu g, int max, int min) {
        if (g == null || g.freqs.length == 0 || !PServer.available() || max <= 0) return false;
        synchronized (CLOCK_LOCK) {
            int lowest = g.freqs[0];
            int wantMin = Math.max(lowest, min);
            int wantMax = Math.max(wantMin, max);
            wantMax = snapMax(g.freqs, wantMax);
            wantMin = Math.min(wantMax, snapMin(g.freqs, wantMin));
            DeviceProfile p = profile();
            String d = p.gpuPath;
            if (d == null || d.isEmpty()) return false;
            boolean ok = true;
            ok &= runPrivileged("echo " + wantMax + " > " + d
                    + (p.kgsl ? "/max_gpuclk" : "/max_freq"));
            ok &= runPrivileged("echo " + lowest + " > " + d + "/"
                    + (p.kgsl ? "devfreq/min_freq" : "min_freq"));
            ok &= runPrivileged("echo " + wantMax + " > " + d + "/"
                    + (p.kgsl ? "devfreq/max_freq" : "max_freq"));
            ok &= runPrivileged("echo " + wantMin + " > " + d + "/"
                    + (p.kgsl ? "devfreq/min_freq" : "min_freq"));
            if (p.kgsl && new java.io.File("/sys/kernel/gpu/gpu_max_clock").exists()) {
                ok &= runPrivileged("echo " + (wantMax / 1_000_000)
                        + " > /sys/kernel/gpu/gpu_max_clock");
            }
            return ok;
        }
    }

    static boolean setFanModePServer(int mode) {
        if (!PServer.available()) return false;
        int perf = currentMode(appContext());
        int safe = safeFanMode(mode, perf);
        boolean ok = runPrivileged("settings put system fan_mode " + safe
                + "; settings put global fan_mode " + safe);
        if (fanIsHwmon()) {
            if (safe == FAN_SMART) {
                String restore = hwmonRestore();
                if (restore.length() > 2) {
                    ok &= runPrivileged(restore.substring(2));
                }
            } else {
                int duty = safe == FAN_OFF ? 0
                        : safe == FAN_LOW ? 10
                        : safe == FAN_HIGH ? 100 : -1;
                if (duty >= 0) runHwmonSetPServer(duty);
            }
        } else if (safe == FAN_OFF) {
            ok &= runPrivileged(gpioDutyFragment(0).replaceFirst("^; ", ""));
        }
        return ok;
    }

    /** Bench mode fan: manual duty; maps to a legal settings mode outside High. */
    static boolean setFanManualPServer(int percent) {
        if (!PServer.available()) return false;
        int perf = currentMode(appContext());
        int safe = safeFanMode(FAN_MANUAL, perf);
        int value = fanValue(percent);
        boolean ok = runPrivileged("settings put system fan_mode " + safe
                + "; settings put global fan_mode " + safe
                + "; settings put system fan_speed " + value
                + "; settings put global fan_speed " + value);
        if (fanIsHwmon()) {
            String cmd = hwmonSet(percent);
            if (!cmd.isEmpty()) ok &= runPrivileged(cmd.startsWith("; ") ? cmd.substring(2) : cmd);
        } else {
            String gpio = gpioDutyFragment(percent);
            if (!gpio.isEmpty()) ok &= runPrivileged(gpio.substring(2));
        }
        return ok;
    }

    static boolean setFanSpeedPServer(int raw) {
        if (!PServer.available()) return false;
        boolean ok = runPrivileged("settings put system fan_speed " + raw
                + "; settings put global fan_speed " + raw);
        if (fanIsHwmon()) {
            int period = fanPeriodValue();
            int percent = period > 0
                    ? Math.round(raw * 100f / period) : 0;
            runHwmonSetPServer(percent);
        }
        return ok;
    }

    private static void runHwmonSetPServer(int percent) {
        String cmd = hwmonSet(percent);
        if (!cmd.isEmpty()) runPrivileged(cmd.startsWith("; ") ? cmd.substring(2) : cmd);
    }

    private static String gpioDutyFragment(int percent) {
        if (fanIsHwmon()) return "";
        String dir = fanDir();
        if (dir.isEmpty()) return "";
        int value = fanValue(percent);
        return "; echo " + value + " > " + dir + "/duty; echo 1 > " + dir + "/state";
    }

    static boolean setCpu(Cpu c, int max, int min, String governor) {
        if (c == null || c.freqs.length == 0 || max <= 0) return false;
        synchronized (CLOCK_LOCK) {
            int lowest = c.freqs[0];
            int floor = Math.max(c.floorMin, lowest);
            int wantMin = Math.max(floor, min);
            int wantMax = Math.max(wantMin, max);
            wantMax = snapMax(c.freqs, wantMax);
            wantMin = Math.min(wantMax, snapMin(c.freqs, wantMin));
            String d = cpuPath(c);
            String gov = resolveGovernor(c, governor);
            StringBuilder policy = new StringBuilder("d=").append(d).append("; ");
            if (!gov.isEmpty()) {
                policy.append("echo ").append(gov).append(" >$d/scaling_governor; ");
            }
            policy.append("echo ").append(lowest).append(" >$d/scaling_min_freq; ");
            policy.append("echo ").append(wantMax).append(" >$d/scaling_max_freq; ");
            policy.append("echo ").append(wantMin).append(" >$d/scaling_min_freq");
            boolean ok = Root.writeOk(policy.toString());
            StringBuilder cpus = new StringBuilder();
            for (int cpu : c.cpus) {
                if (cpus.length() > 0) cpus.append(' ');
                cpus.append(cpu);
            }
            String perCore = "for c in " + cpus + "; do f=/sys/devices/system/cpu/cpu$c/cpufreq; "
                    + "echo " + lowest + " >$f/scaling_min_freq; "
                    + "echo " + wantMax + " >$f/scaling_max_freq; "
                    + "echo " + wantMin + " >$f/scaling_min_freq; done";
            if (cpus.length() > 0) ok &= Root.writeOk(perCore);
            return ok;
        }
    }

    static boolean setGpu(Gpu g, int max, int min) {
        if (g == null || g.freqs.length == 0 || max <= 0) return false;
        synchronized (CLOCK_LOCK) {
            DeviceProfile p = profile();
            String d = p.gpuPath;
            if (d == null || d.isEmpty()) return false;
            int lowest = g.freqs[0];
            int wantMin = Math.max(lowest, min);
            int wantMax = Math.max(wantMin, max);
            wantMax = snapMax(g.freqs, wantMax);
            wantMin = Math.min(wantMax, snapMin(g.freqs, wantMin));
            if (p.kgsl) {
                String cmd = "d=" + d + "; echo " + wantMax + " >$d/max_gpuclk; "
                        + "echo " + lowest + " >$d/devfreq/min_freq; "
                        + "echo " + wantMax + " >$d/devfreq/max_freq; "
                        + "echo " + wantMin + " >$d/devfreq/min_freq";
                if (new java.io.File("/sys/kernel/gpu/gpu_max_clock").exists()) {
                    cmd += "; echo " + (wantMax / 1_000_000) + " > /sys/kernel/gpu/gpu_max_clock";
                }
                return Root.writeOk(cmd);
            }
            return Root.writeOk("d=" + d + "; echo " + wantMax + " >$d/max_freq; "
                    + "echo " + lowest + " >$d/min_freq; "
                    + "echo " + wantMax + " >$d/max_freq; "
                    + "echo " + wantMin + " >$d/min_freq");
        }
    }

    /**
     * Stock preset = hand CPU/GPU clocks and governors back to the system.
     * Restore the full CPU range and default governors, full GPU range with
     * the Odin 3 660 MHz floor, without touching thermal cooling state.
     * Returns false when another owner (Auto/Winplay/external) holds clocks.
     */
    static boolean releaseClocksToSystem(Context context) {
        if (context == null) return false;
        Context ctx = context.getApplicationContext();
        Prefs prefs = new Prefs(ctx);
        if (prefs.autoPerfEnabled() || ExternalTuner.ownsClocks(ctx)) return false;
        if (!Root.ensure()) return false;
        State s = readStateForHold(ctx);
        if (s == null) return false;
        boolean ok = true;
        synchronized (CLOCK_LOCK) {
            if (s.efficiency != null && s.efficiency.freqs.length > 0) {
                int[] f = s.efficiency.freqs;
                ok &= setCpu(s.efficiency, f[f.length - 1], f[0],
                        systemGovernor(s.efficiency));
            }
            if (s.performance != null && s.performance.freqs.length > 0) {
                int[] f = s.performance.freqs;
                ok &= setCpu(s.performance, f[f.length - 1], f[0],
                        systemGovernor(s.performance));
            }
            if (s.gpu != null && s.gpu.freqs.length > 0) {
                int[] f = s.gpu.freqs;
                int max = f[f.length - 1];
                int min = f[0];
                for (int freq : f) {
                    if (freq == 660000000) {
                        min = freq;
                        break;
                    }
                }
                ok &= setGpu(s.gpu, max, min);
                DeviceProfile p = profile();
                String dir = p == null ? null : p.gpuPath;
                if (p != null && p.kgsl && dir != null && !dir.isEmpty()) {
                    if (new java.io.File(dir + "/min_clock_mhz").exists()) {
                        ok &= Root.writeOk("echo " + (min / 1_000_000)
                                + " > " + dir + "/min_clock_mhz");
                    }
                    if (new java.io.File(dir + "/max_gpuclk").exists()) {
                        ok &= Root.writeOk("echo " + max + " > " + dir + "/max_gpuclk");
                    }
                }
            }
        }
        return ok;
    }

    private static String systemGovernor(Cpu c) {
        return resolveGovernor(c, "walt");
    }

    /**
     * WALT parks the big cluster for apps the vendor does not treat as games.
     * A short boost migrates runnable work onto cores 6-7 and it stays there
     * while the load lasts; the firmware keeps the parked state otherwise.
     */
    static boolean setSchedBoost(boolean on) {
        if (!Root.ensure()) return false;
        return Root.writeOk("echo " + (on ? "1" : "0")
                + " > /proc/sys/walt/sched_boost");
    }

    /** Direct sysfs string read used by Auto pacing snapshot/restore. */
    static String readSysText(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line = r.readLine();
            return line == null ? "" : line.trim();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Fan duty read from the hardware node, or -1 when unreadable. */
    static int fanNodePercent(android.content.Context context) {
        DeviceProfile p = profile();
        String dir = p == null || p.fanDir == null ? "" : p.fanDir;
        if (dir.isEmpty()) return -1;
        if (fanIsHwmon()) {
            int pwm = readFanNode(dir + "/pwm1", true);
            if (pwm < 0) return -1;
            return Math.max(0, Math.min(100, Math.round(pwm * 100f / 255f)));
        }
        int[] pair = readDutyAndPeriod(dir);
        int duty = pair[0];
        int nodePeriod = pair[1];
        if (nodePeriod <= 0) nodePeriod = p.fanPeriod;
        if (nodePeriod <= 0) nodePeriod = 50000;
        if (duty < 0) return -1;
        return Math.max(0, Math.min(100, Math.round(duty * 100f / nodePeriod)));
    }

    /** Current fan duty as a percentage, or -1 when it cannot be read. */
    static int fanPercent(android.content.Context context) {
        int node = fanNodePercent(context);
        if (node >= 0) return node;
        if (fanIsHwmon()) return -1;
        int raw = fanSpeed(context);
        if (raw >= 0) {
            int period = fanPeriodValue();
            return Math.max(0, Math.min(100,
                    Math.round(raw * 100f / (period > 0 ? period : 50000))));
        }
        return -1;
    }

    /** Read duty + period with one privileged call when direct sysfs is blocked. */
    private static int[] readDutyAndPeriod(String dir) {
        int duty = readIntQuietOr(dir + "/duty", Integer.MIN_VALUE);
        int period = readIntQuietOr(dir + "/period", Integer.MIN_VALUE);
        if (duty != Integer.MIN_VALUE && period != Integer.MIN_VALUE) {
            return new int[]{duty, period};
        }
        if (Root.ensure()) {
            long now = android.os.SystemClock.uptimeMillis();
            Object[] cached = ROOT_READ_CACHE.get("pair:" + dir);
            if (cached != null && now - (Long) cached[1] < 400L) {
                int[] v = (int[]) cached[0];
                return new int[]{v[0], v[1]};
            }
            String out = Root.run("cat " + dir + "/duty 2>/dev/null; echo ' '; cat "
                    + dir + "/period 2>/dev/null");
            String[] parts = out == null ? new String[0] : out.trim().split("\\s+");
            if (parts.length >= 2) {
                try {
                    int d = Integer.parseInt(parts[0]);
                    int p = Integer.parseInt(parts[1]);
                    ROOT_READ_CACHE.put("pair:" + dir, new Object[]{new int[]{d, p}, now});
                    return new int[]{d, p};
                } catch (Throwable ignored) {
                }
            }
        }
        return new int[]{
                duty == Integer.MIN_VALUE ? -1 : duty,
                period == Integer.MIN_VALUE ? -1 : period
        };
    }

    private static int fanPeriodValue() {
        if (fanIsHwmon()) return 255;
        int period = profile().fanPeriod;
        return period > 0 ? period : 50000;
    }

    /** Duty value for a percentage on this device's fan controller. */
    private static int fanValue(int percent) {
        int period = fanPeriodValue();
        return Math.max(0, Math.min(100, percent)) * period / 100;
    }

    private static int hwmonPwm(int percent) {
        int p = Math.max(0, Math.min(100, percent));
        if (p <= 0) return 0;
        return Math.max(1, Math.min(255, Math.round(p * 255f / 100f)));
    }

    private static Context appContext() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method current = thread.getMethod("currentApplication");
            return (Context) current.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Capture the hwmon enable/duty once so hand-back can restore auto mode. */
    private static void ensureHwmonOriginals() {
        if (!fanIsHwmon()) return;
        Context ctx = appContext();
        if (ctx == null) return;
        Prefs prefs = new Prefs(ctx);
        if (prefs.hasFanHwmonOriginal()) return;
        String dir = fanDir();
        int enable = readIntQuietOr(dir + "/pwm1_enable", -1);
        int pwm = readIntQuietOr(dir + "/pwm1", -1);
        if (enable < 0) enable = 2;
        prefs.setFanHwmonOriginal(enable, pwm);
    }

    private static String hwmonRestore() {
        if (!fanIsHwmon()) return "";
        String dir = fanDir();
        Context ctx = appContext();
        Prefs prefs = ctx == null ? null : new Prefs(ctx);
        int enable = prefs == null ? 2 : prefs.fanHwmonOrigEnable();
        int pwm = prefs == null ? -1 : prefs.fanHwmonOrigPwm();
        if (enable == 1 && pwm >= 0) {
            return "; echo 1 > " + dir + "/pwm1_enable; echo " + pwm
                    + " > " + dir + "/pwm1";
        }
        return "; echo " + enable + " > " + dir + "/pwm1_enable";
    }

    /** Shell fragment that drives a hwmon pwm1 fan; empty on stock gpio fans. */
    private static String hwmonSet(int percent) {
        if (!fanIsHwmon()) return "";
        ensureHwmonOriginals();
        String dir = fanDir();
        return "; echo 1 > " + dir + "/pwm1_enable; echo " + hwmonPwm(percent)
                + " > " + dir + "/pwm1";
    }

    private static int smartDuty() {
        float[] temps = readTemperaturesRaw();
        float temp = FanCurve.sourceTemp(temps[0], temps[1], 2);
        if (!(temp > 0f)) temp = FanTempGuard.FAILSAFE_C;
        return Math.max(10, Math.min(100, FanCurve.dutyAt(FanCurve.SMART, temp)));
    }

    static int currentMode(Context context) {
        if (context == null) return 0;
        try {
            return Settings.System.getInt(context.getContentResolver(), "performance_mode", 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Applies the clock preset that belongs to a firmware performance mode and
     * re-arms the hold for it, so a mode change is not immediately undone by the
     * caps Pavo was holding before.
     */
    static boolean applyModeClocks(Context context, int mode) {
        if (context == null) return false;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled() || ExternalTuner.ownsClocks(app)) return false;
        if (!prefs.tunerServicesEnabled() || !prefs.perfHoldEnabled()) return false;
        TuneStore store = new TuneStore(app);
        TuneConfig cfg;
        if (store.hasOverrides()) {
            TuneConfig fg = TuneControl.foregroundConfig(app);
            if (fg == null || !fg.isUsable()
                    || PerfProfiles.STOCK.equals(fg.profile)) return false;
            cfg = fg.copy();
        } else {
            cfg = new TuneConfig();
            int p0Max = prefs.tuneP0Max();
            int p0Min = prefs.tuneP0Min();
            int p6Max = prefs.tuneP6Max();
            int p6Min = prefs.tuneP6Min();
            int gpuMax = prefs.tuneGpuMax();
            int gpuMin = prefs.tuneGpuMin();
            String p0Gov = prefs.tuneP0Gov();
            String p6Gov = prefs.tuneP6Gov();
            if (p0Max <= 0 || p6Max <= 0 || gpuMax <= 0) {
                TuneConfig global = store.global();
                if (global == null || !global.isUsable()) return false;
                cfg = global.copy();
            } else {
                cfg.p0Max = p0Max;
                cfg.p0Min = p0Min;
                cfg.p0Gov = p0Gov;
                cfg.p6Max = p6Max;
                cfg.p6Min = p6Min;
                cfg.p6Gov = p6Gov;
                cfg.gpuMax = gpuMax;
                cfg.gpuMin = gpuMin;
                cfg.profile = PerfProfiles.CUSTOM;
            }
        }
        if (!Root.ensure()) return false;
        State s = readStateForHold(app);
        if (s == null) return false;
        if (!cfg.normalizeForState(s)) return false;
        boolean ok;
        synchronized (CLOCK_LOCK) {
            ok = cfg.apply(app, s);
        }
        if (ok) prefs.setHoldMode(mode);
        return ok;
    }

    /** Canonical firmware performance_mode write (system + global + property). */
    static boolean writePerformanceMode(Context context, int mode) {
        if (context == null) return false;
        int clamped = Math.max(0, Math.min(2, mode));
        return Root.writeOk("settings put system performance_mode " + clamped
                + "; settings put global performance_mode " + clamped
                + "; setprop persist.vendor.debug.mode " + clamped);
    }

    static void setPerformanceMode(int mode) {
        writePerformanceMode(appContext(), mode);
    }

    /**
     * The firmware's fan quick-settings tile builds its list from the current
     * performance mode: Quiet is only offered outside High performance and Custom
     * only inside it. Leaving the fan on Quiet while switching to High (or on
     * Custom while leaving High) makes that tile throw on its next refresh, which
     * kills SystemUI - a refresh the charger always triggers.
     */
    static boolean fanModeFitsPerformance(int fan, int performance) {
        if (fan != FAN_OFF && fan != FAN_LOW && fan != FAN_SMART
                && fan != FAN_HIGH && fan != FAN_MANUAL) return false;
        if (performance == 2) return fan != FAN_LOW;  // High: Quiet is replaced by Custom
        return fan != FAN_MANUAL;                     // otherwise Custom is not offered
    }

    static int safeFanMode(int fan, int performance) {
        return fanModeFitsPerformance(fan, performance) ? fan : FAN_SMART;
    }

    /** A legal mode to bounce through before writing SMART. */
    static int fanBounceMode(int performance) {
        return performance == 2 ? FAN_OFF : FAN_LOW;
    }

    /** Fix a fan/performance pairing the firmware tile cannot render. */
    static void repairFanMode(android.content.Context context) {
        if (context == null) return;
        if (ExternalTuner.ownsFan(context)) return;
        try {
            Context app = context.getApplicationContext();
            int performance = currentMode(app);
            int fan = settingInt(app, "fan_mode", FAN_SMART);
            if (fanModeFitsPerformance(fan, performance)) return;
            int safe = safeFanMode(fan, performance);
            Root.writeOk("settings put system fan_mode " + safe
                    + "; settings put global fan_mode " + safe);
        } catch (Throwable ignored) {
        }
    }

    /** Live Odin performance mode, or -1 when it cannot be read. */
    static int readPerformanceMode(Context context) {
        if (context == null) return -1;
        try {
            return Settings.System.getInt(context.getContentResolver(),
                    "performance_mode", -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    static boolean setFanMode(Context context, int mode) {
        Context app = context == null ? appContext() : context.getApplicationContext();
        if (mode == FAN_OFF) {
            setFanOff(context);
            return true;
        }
        int perf = currentMode(app);
        int safe = safeFanMode(mode, perf);
        if (safe == FAN_OFF) {
            setFanOff(context);
            return true;
        }
        StringBuilder cmd = new StringBuilder();
        cmd.append("settings put system fan_mode ").append(safe)
                .append("; settings put global fan_mode ").append(safe);
        if (fanIsHwmon()) {
            if (safe == FAN_SMART) {
                cmd.append(hwmonRestore());
            } else {
                int duty = safe == FAN_LOW ? 10
                        : safe == FAN_HIGH ? 100 : -1;
                if (duty >= 0) cmd.append(hwmonSet(duty));
            }
        } else if (safe == FAN_LOW && app != null) {
            // Settings-only 10% works for Quiet; the gpio duty is written too
            // so the provider's cancelled loop cannot ignore the request.
            String gpio = gpioDutyFragment(10);
            if (!gpio.isEmpty()) cmd.append(gpio);
        }
        return Root.writeOk(cmd.toString());
    }

    /**
     * Hands the blower back to the firmware's smart curve. A duty written through
     * the vendor provider cancels that curve, and writing fan_mode=4 while it is
     * already 4 changes nothing, so bounce through a legal mode for the current
     * performance_mode first. Returns true only when the release command ran.
     */
    static boolean releaseFanToFirmware(Context context) {
        Context app = context == null ? appContext() : context.getApplicationContext();
        int perf = currentMode(app);
        int bounce = fanBounceMode(perf);
        try {
            VendorFan.setEnabled(true);
        } catch (Throwable ignored) {
        }
        String cmd = "settings put system fan_mode " + bounce
                + "; settings put global fan_mode " + bounce
                + "; sleep 1"
                + "; settings put system fan_mode " + FAN_SMART
                + "; settings put global fan_mode " + FAN_SMART;
        if (fanIsHwmon()) cmd += hwmonRestore();
        return Root.writeOk(cmd);
    }

    /** Restore a previously captured fan snapshot (used by benchmark holds). */
    static boolean restoreFanSnapshot(Context context, Fan original) {
        if (original == null) return false;
        Context app = context == null ? appContext() : context.getApplicationContext();
        int perf = currentMode(app);
        int safe = safeFanMode(original.mode, perf);
        if (fanIsHwmon()) {
            String dir = fanDir();
            int enable = original.enable >= 0 ? original.enable
                    : (original.state != 0 ? 1 : 2);
            StringBuilder cmd = new StringBuilder();
            cmd.append("settings put system fan_mode ").append(safe)
                    .append("; settings put global fan_mode ").append(safe);
            if (safe != FAN_SMART) {
                cmd.append("; settings put system fan_speed ").append(original.speedPref)
                        .append("; settings put global fan_speed ").append(original.speedPref);
            }
            if (enable == 1) {
                cmd.append("; echo 1 > ").append(dir).append("/pwm1_enable")
                        .append("; echo ").append(Math.max(0, original.duty))
                        .append(" > ").append(dir).append("/pwm1");
            } else {
                cmd.append("; echo ").append(enable).append(" > ")
                        .append(dir).append("/pwm1_enable");
            }
            if (safe == FAN_SMART) cmd.append(hwmonRestore());
            return Root.writeOk(cmd.toString());
        }
        if (original.mode == FAN_SMART || safe == FAN_SMART) {
            boolean ok = (original.mode == FAN_SMART) ? releaseFanToFirmware(app) : true;
            if (safe == FAN_SMART && original.mode != FAN_SMART) {
                ok &= Root.writeOk("settings put system fan_mode " + FAN_SMART
                        + "; settings put global fan_mode " + FAN_SMART);
            }
            ok &= Root.writeOk("settings put system fan_speed " + original.speedPref
                    + "; settings put global fan_speed " + original.speedPref);
            return ok;
        }
        return Root.writeOk("settings put system fan_mode " + safe
                + "; settings put global fan_mode " + safe
                + "; settings put system fan_speed " + original.speedPref
                + "; settings put global fan_speed " + original.speedPref);
    }

    /**
     * Turns the blower off through the vendor provider when it is available,
     * then clears the settings and writes a real zero duty.  Writing only
     * fan_mode=0 left the fan running whenever the provider loop had already
     * been cancelled by one of our duty writes.
     */
    static boolean setFanOff(Context context) {
        VendorFan.setEnabled(false);
        StringBuilder cmd = new StringBuilder();
        cmd.append("settings put system fan_mode ").append(FAN_OFF)
                .append("; settings put global fan_mode ").append(FAN_OFF)
                .append("; settings put system fan_speed 0")
                .append("; settings put global fan_speed 0");
        if (fanIsHwmon()) {
            cmd.append(hwmonSet(0));
        } else {
            DeviceProfile p = profile();
            if (p != null && p.fanDir != null && !p.fanDir.isEmpty()) {
                cmd.append("; echo 0 > ").append(p.fanDir).append("/duty")
                        .append("; echo 0 > ").append(p.fanDir).append("/state");
            }
        }
        return Root.writeOk(cmd.toString());
    }

    static boolean setFanSpeed(int raw) {
        int safeRaw = Math.max(0, Math.min(50000, raw));
        StringBuilder cmd = new StringBuilder("settings put system fan_speed ")
                .append(safeRaw)
                .append("; settings put global fan_speed ").append(safeRaw);
        if (fanIsHwmon()) {
            int period = fanPeriodValue();
            int percent = period > 0 ? Math.round(safeRaw * 100f / period) : 0;
            cmd.append(hwmonSet(percent));
        }
        return Root.writeOk(cmd.toString());
    }

    /** Live fan mode from system settings, or -1 when it cannot be read. */
    static int fanMode(Context context) {
        if (context == null) return -1;
        try {
            return Settings.System.getInt(context.getContentResolver(), "fan_mode", -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Live fan duty setting (0-50000), or -1 when it cannot be read. */
    static int fanSpeed(Context context) {
        if (context == null) return -1;
        try {
            return Settings.System.getInt(context.getContentResolver(), "fan_speed", -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * True when another app, the game panel or a preset switch has taken the fan
     * away from the curve, so the controller has to write its duty again.
     */
    private static volatile long lastUnreadableReassert;

    static boolean fanManualDrifted(Context context, int dutyPercent) {
        if (dutyPercent < 0) return true;
        int node = fanNodePercent(context);
        String dir = fanDir();
        if (node >= 0) {
            if (Math.abs(node - dutyPercent) > 2) return true;
            if (!fanIsHwmon()) {
                if (fanMode(context) == FAN_MANUAL) {
                    int expected = Math.round(dutyPercent * fanPeriodValue() / 100f);
                    int speed = fanSpeed(context);
                    return speed >= 0 && speed != expected;
                }
            }
            return false;
        }
        if (!dir.isEmpty()) {
            // Hidden node: cannot verify the real duty. Re-assert periodically
            // instead of trusting stale settings.
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastUnreadableReassert >= 5000L) {
                lastUnreadableReassert = now;
                return true;
            }
            return false;
        }
        if (fanIsHwmon()) return true;
        int expected = Math.round(dutyPercent * fanPeriodValue() / 100f);
        if (fanMode(context) != FAN_MANUAL) return true;
        int speed = fanSpeed(context);
        return speed >= 0 && speed != expected;
    }

    static boolean setFanManual(int percent) {
        int value = fanValue(percent);
        int perf = currentMode(appContext());
        int safe = safeFanMode(FAN_MANUAL, perf);
        StringBuilder cmd = new StringBuilder("settings put system fan_mode ").append(safe)
                .append("; settings put global fan_mode ").append(safe)
                .append("; settings put system fan_speed ").append(value)
                .append("; settings put global fan_speed ").append(value);
        if (fanIsHwmon()) {
            cmd.append(hwmonSet(percent));
        } else {
            String gpio = gpioDutyFragment(percent);
            if (!gpio.isEmpty()) cmd.append(gpio);
        }
        return Root.writeOk(cmd.toString());
    }

    /** Duty only: leaves the fan mode alone, so the firmware's fan daemon and
     *  its quick-settings tile are not re-notified on every curve tick. */
    static boolean setFanDuty(int percent) {
        int value = fanValue(percent);
        StringBuilder cmd = new StringBuilder("settings put system fan_speed ").append(value)
                .append("; settings put global fan_speed ").append(value);
        if (fanIsHwmon()) cmd.append(hwmonSet(percent));
        else {
            String gpio = gpioDutyFragment(percent);
            if (!gpio.isEmpty()) cmd.append(gpio);
        }
        return Root.writeOk(cmd.toString());
    }

    static int snap(int[] values, int value) {
        return snapMax(values, value);
    }

    static int closestIndex(int[] values, int target) {
        if (values == null || values.length == 0) return 0;
        int best = 0;
        long distance = Long.MAX_VALUE;
        for (int i = 0; i < values.length; i++) {
            long d = Math.abs((long) values[i] - target);
            if (d < distance) {
                best = i;
                distance = d;
            }
        }
        return best;
    }

    private static String cpuPath(Cpu c) {
        if (c.path != null && !c.path.isEmpty()) return c.path;
        return "/sys/devices/system/cpu/cpufreq/policy" + c.policy;
    }

    /**
     * Reads a node without the privileged fallback. The hold loop calls this
     * every tick, so it must never spawn a PServer shell when a node is hidden.
     */
    private static int readIntQuiet(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            return parseInt(r.readLine());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String readWordQuiet(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String line = r.readLine();
            return line == null ? null : line.trim();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long msmFloorReadAt;
    private static int[] msmFloorCache;

    /**
     * Some stock kernels enforce a CPU minimum with msm_performance's freq QoS
     * request. Writing scaling_min_freq below that floor silently loses, so
     * treating the floor as drift made the hold loop rewrite every tick forever.
     */
    private static int msmMinFloor(int cpu) {
        long now = android.os.SystemClock.uptimeMillis();
        if (msmFloorCache == null || now - msmFloorReadAt >= 3000L) {
            msmFloorReadAt = now;
            int[] floors = new int[8];
            try (BufferedReader r = new BufferedReader(new FileReader(
                    "/sys/kernel/msm_performance/parameters/cpu_min_freq"))) {
                String line = r.readLine();
                if (line != null) {
                    for (String token : line.trim().split("\\s+")) {
                        int colon = token.indexOf(':');
                        if (colon <= 0) continue;
                        try {
                            int c = Integer.parseInt(token.substring(0, colon));
                            int v = Integer.parseInt(token.substring(colon + 1));
                            if (c >= 0 && c < floors.length && v > 0) floors[c] = v;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            msmFloorCache = floors;
        }
        return cpu >= 0 && cpu < msmFloorCache.length ? msmFloorCache[cpu] : 0;
    }

    /**
     * True when the vendor (or another writer) pushed a cap or a minimum back
     * up. A static preset only needs to rewrite the nodes while they differ,
     * which keeps the hold loop cheap while still undoing those lifts.
     */
    static boolean capsDrifted(Cpu c, int max, int min, String governor) {
        if (c == null || c.freqs.length == 0) return false;
        int lo = Math.max(c.floorMin, min);
        int wantMax = snapMax(c.freqs, Math.max(lo, max));
        int wantMin = Math.min(wantMax, snapMin(c.freqs, lo));
        int liveMax = readIntQuiet(cpuPath(c) + "/scaling_max_freq");
        // Undo a cap lift, but leave a lower cap alone: that is the firmware
        // thermal service throttling below the user's ceiling.
        if (liveMax > 0 && liveMax > wantMax) return true;
        if (governor != null && !governor.isEmpty()) {
            boolean supported = false;
            if (c.governors != null) {
                for (String g : c.governors) if (governor.equals(g)) { supported = true; break; }
            }
            if (supported) {
                String liveGov = readWordQuiet(cpuPath(c) + "/scaling_governor");
                if (liveGov != null && !governor.equals(liveGov)) return true;
            }
        }
        // The vendor also lifts per-core max nodes independently of the policy.
        for (int cpu : c.cpus) {
            int liveMaxCore = readIntQuiet("/sys/devices/system/cpu/cpu" + cpu
                    + "/cpufreq/scaling_max_freq");
            if (liveMaxCore > 0 && liveMaxCore > wantMax) return true;
        }
        for (int cpu : c.cpus) {
            int floor = msmMinFloor(cpu);
            int effectiveMin = Math.max(wantMin, floor);
            int liveMin = readIntQuiet("/sys/devices/system/cpu/cpu" + cpu
                    + "/cpufreq/scaling_min_freq");
            if (liveMin > effectiveMin) return true;
        }
        return false;
    }

    /**
     * GPU counterpart of {@link #capsDrifted}: true when the vendor lifted the
     * GPU max cap above the target, or raised its minimum above it. A cap that
     * is lower than the target is the firmware thermal service and is left alone.
     */
    static boolean gpuCapsDrifted(Gpu g, int max, int min) {
        if (g == null || g.freqs.length == 0) return false;
        DeviceProfile p = profile();
        String base = p.gpuPath == null ? "" : p.gpuPath;
        if (base.isEmpty()) return false;
        int lo = Math.max(g.freqs[0], min);
        int wantMax = snapMax(g.freqs, Math.max(lo, max));
        int wantMin = Math.min(wantMax, snapMin(g.freqs, lo));
        String dir = p.kgsl ? base + "/devfreq" : base;
        int liveMax = readIntQuiet(dir + "/max_freq");
        if (liveMax > 0 && liveMax > wantMax) return true;
        if (p.kgsl) {
            int maxGpuClk = readIntQuiet(base + "/max_gpuclk");
            if (maxGpuClk > 0 && maxGpuClk > wantMax) return true;
            if (new java.io.File("/sys/kernel/gpu/gpu_max_clock").exists()) {
                int vendorMax = readIntQuiet("/sys/kernel/gpu/gpu_max_clock");
                if (vendorMax > 0 && vendorMax * 1_000_000L > wantMax) return true;
            }
        }
        int liveMin = readIntQuiet(dir + "/min_freq");
        return liveMin > wantMin;
    }

    private static int[] readInts(String path, boolean allowRoot) {
        String text = readText(path, allowRoot);
        if (text == null) return new int[0];
        String[] parts = text.trim().split("\\s+");
        int count = 0;
        int[] tmp = new int[parts.length];
        for (String part : parts) {
            int v = parseInt(part);
            if (v > 0) tmp[count++] = v;
        }
        int[] out = Arrays.copyOf(tmp, count);
        Arrays.sort(out);
        return out;
    }

    private static String[] readWords(String path, boolean allowRoot) {
        String text = readText(path, allowRoot);
        if (text == null) return new String[0];
        String[] parts = text.trim().split("\\s+");
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) out.add(part);
        }
        return out.toArray(new String[0]);
    }

    private static String readWord(String path, boolean allowRoot) {
        String text = readText(path, allowRoot);
        return text == null ? null : text.trim();
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Object[]>
            READ_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Direct sysfs read first; optionally falls back to one cached privileged
     * read. Local callers (first frame, readStateLocal) never spawn su/PServer.
     */
    private static String readText(String path, boolean allowRoot) {
        if (!ROOT_READ_PATHS.contains(path)) {
            try (BufferedReader r = new BufferedReader(new FileReader(path))) {
                String line = r.readLine();
                return line == null ? "" : line;
            } catch (Throwable ignored) {
                // Remember SELinux-hidden nodes so polling does not keep
                // emitting denied sysfs opens; root still reads them below.
                ROOT_READ_PATHS.add(path);
            }
        }
        if (!allowRoot) return null;
        long now = android.os.SystemClock.uptimeMillis();
        Object[] cached = READ_CACHE.get(path);
        if (cached != null && now < (Long) cached[1]) {
            return (String) cached[0];
        }
        String out = null;
        if (Root.ensure()) {
            out = Root.run("cat " + path + " 2>/dev/null");
            if (out != null && !out.isEmpty()
                    && !out.startsWith("cat:") && !out.contains("Permission denied")) {
                out = out.trim();
            } else {
                out = null;
            }
        }
        long ttl = out == null ? 10_000L : 400L;
        READ_CACHE.put(path, new Object[]{out, now + ttl});
        return out;
    }

    private static int readInt(String path, boolean allowRoot) {
        return parseInt(readText(path, allowRoot));
    }

    private static int parseInt(String value) {
        if (value == null) return 0;
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Root shell used only for short write commands and one-shot reads. */
    static final class Root {
        private static Process process;
        private static BufferedWriter writer;
        private static volatile boolean ready;
        private static volatile boolean checked;
        private static volatile long checkedAt;
        private static volatile int mode; // 1 PServer, 2 root shell
        private static final Object LOCK = new Object();

        static boolean isReady() {
            return ready;
        }

        static boolean isPServer() {
            return mode == 1 && !PServer.isRootFallback();
        }

        static String executionName() {
            if (!ready) return null;
            if (PServer.isRootFallback()) return "ROOT";
            return mode == 1 ? "PSERVER" : "ROOT";
        }

        static void resetCheck() {
            checked = false;
            checkedAt = 0L;
            ready = false;
            mode = 0;
            ROOT_READ_CACHE.clear();
            READ_CACHE.clear();
            PServer.resetLookup();
        }

        /** PServer is preferred; PServer falls back to a verified root shell. */
        static boolean ensure() {
            synchronized (LOCK) {
                if (ready) return true;
                long now = android.os.SystemClock.uptimeMillis();
                // A transient failure at boot/process start must not disable
                // privileged setup for the rest of the process lifetime.
                if (checked && now - checkedAt < 5000L) return false;
                checked = true;
                checkedAt = now;
                ready = PServer.available();
                mode = ready ? 1 : 0;
                return ready;
            }
        }

        static String run(String command) {
            return PServer.exec(command);
        }

        static boolean write(String command) {
            ROOT_READ_CACHE.clear();
            READ_CACHE.clear();
            return writeOk(command);
        }

        static boolean writeOk(String command) {
            if (command == null || command.isEmpty()) return false;
            if (mode == 0 && PServer.available()) mode = 1;
            if (mode != 1 || !PServer.available()) return false;
            boolean ok;
            if (command.contains("sleep")) {
                // Release commands must finish before the caller applies the
                // next mode; run those through the waiting exec path.
                PServer.exec(command, 5000L);
                ok = !PServer.lastExecTimedOut() && !PServer.lastExecFailed();
            } else if (command.length() <= 250) {
                ok = PServer.run(command);
            } else {
                // Long shell expressions (loops, quoted strings) cannot be split
                // safely on semicolons; run them as a private script instead.
                PServer.exec(command, 3000L);
                ok = !PServer.lastExecTimedOut() && !PServer.lastExecFailed();
            }
            ROOT_READ_CACHE.clear();
            READ_CACHE.clear();
            return ok;
        }

        static void close() {
            // No persistent root shell is kept here; closing is intentionally
            // lock-free so a finishing activity never blocks fan/tuner writes.
        }
    }
}
