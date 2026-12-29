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
        readCpus(s);
        s.gpu = readGpu();
        s.fan = readFan(context);
        s.performanceMode = Settings.System.getInt(context.getContentResolver(),
                "performance_mode", 0);
        readTemps(s);
        s.root = Root.isReady();
        return s;
    }

    /**
     * Reads the same visible state without ever waiting for su/PServer. Used to
     * bind the tuner controls on the first frame; the privileged refresh follows
     * on the worker thread.
     */
    static State readStateLocal(Context context) {
        State s = new State();
        readCpus(s);
        s.gpu = readGpu();
        s.fan = readFanLocal(context);
        s.performanceMode = Settings.System.getInt(context.getContentResolver(),
                "performance_mode", 0);
        readTemps(s);
        s.root = Root.isReady();
        return s;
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
        readCpus(s);
        s.gpu = readGpu();
        readTemps(s);
        s.root = Root.isReady();
        return s;
    }

    /** Clock-only state for the Auto controller (temperatures are read separately). */
    static State readStateClocks() {
        State s = new State();
        readCpus(s);
        s.gpu = readGpu();
        s.root = Root.isReady();
        return s;
    }

    static float[] temperatures() {
        State s = new State();
        readTemps(s);
        return new float[]{s.cpuTemp, s.gpuTemp};
    }

    private static DeviceProfile profile() {
        return DeviceProfile.get(null);
    }

    private static void readCpus(State s) {
        DeviceProfile p = profile();
        s.efficiency = readCpu(p.efficiency(), "EFFICIENCY");
        s.performance = readCpu(p.performance(), "PERFORMANCE");
    }

    private static Cpu readCpu(DeviceProfile.Cluster cluster, String fallbackLabel) {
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
        c.freqs = readInts(base + "/scaling_available_frequencies");
        if (c.freqs.length == 0) {
            c.freqs = readInts(base + "/scaling_freq_table");
        }
        if (c.freqs.length == 0) {
            int lo = readInt(base + "/cpuinfo_min_freq");
            int hi = readInt(base + "/cpuinfo_max_freq");
            if (lo > 0 && hi > lo) c.freqs = new int[]{lo, hi};
        }
        c.governors = readWords(base + "/scaling_available_governors");
        c.governor = readWord(base + "/scaling_governor");
        c.min = readInt(base + "/scaling_min_freq");
        c.max = readInt(base + "/scaling_max_freq");
        c.cur = readInt(base + "/scaling_cur_freq");
        if (c.max <= 0 && c.freqs.length > 0) c.max = c.freqs[c.freqs.length - 1];
        if (c.min <= 0) c.min = c.floorMin;
        return c;
    }

    private static Gpu readGpu() {
        Gpu g = new Gpu();
        DeviceProfile p = profile();
        String base = p.gpuPath == null ? "" : p.gpuPath;
        if (base.isEmpty()) return g;
        if (p.kgsl) {
            g.freqs = readInts(base + "/devfreq/available_frequencies");
            if (g.freqs.length == 0) g.freqs = readInts(base + "/gpu_available_frequencies");
            if (g.freqs.length == 0) {
                // Vendor interface on some Odin kernels lists MHz, not Hz.
                int[] mhz = readInts("/sys/kernel/gpu/gpu_freq_table");
                if (mhz.length > 0) {
                    g.freqs = new int[mhz.length];
                    for (int i = 0; i < mhz.length; i++) g.freqs[i] = mhz[i] * 1_000_000;
                }
            }
            Arrays.sort(g.freqs);
            g.governors = readWords(base + "/devfreq/available_governors");
            g.governor = readWord(base + "/devfreq/governor");
            g.min = readInt(base + "/devfreq/min_freq");
            g.max = readInt(base + "/devfreq/max_freq");
            g.cur = readInt(base + "/devfreq/cur_freq");
        } else {
            g.freqs = readInts(base + "/available_frequencies");
            Arrays.sort(g.freqs);
            g.governors = readWords(base + "/available_governors");
            g.governor = readWord(base + "/governor");
            g.min = readInt(base + "/min_freq");
            g.max = readInt(base + "/max_freq");
            g.cur = readInt(base + "/cur_freq");
        }
        if (g.max <= 0 && g.freqs.length > 0) g.max = g.freqs[g.freqs.length - 1];
        return g;
    }

    private static String fanDir() {
        String d = profile().fanDir;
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
        ContentResolver cr = context.getContentResolver();
        f.mode = Settings.System.getInt(cr, "fan_mode", FAN_SMART);
        f.speedPref = Settings.System.getInt(cr, "fan_speed", 25000);
        readFanNodes(f, true);
        return f;
    }

    private static Fan readFanLocal(Context context) {
        Fan f = new Fan();
        ContentResolver cr = context.getContentResolver();
        f.mode = Settings.System.getInt(cr, "fan_mode", FAN_SMART);
        f.speedPref = Settings.System.getInt(cr, "fan_speed", 25000);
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

    private static int readFanNode(String path, boolean allowRoot) {
        if (!ROOT_READ_PATHS.contains(path)) {
            int direct = readIntQuietOr(path, Integer.MIN_VALUE);
            if (direct != Integer.MIN_VALUE) return direct;
            ROOT_READ_PATHS.add(path);
        }
        if (allowRoot && new File(path).exists() && Root.ensure()) {
            return parseInt(Root.run("cat " + path));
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
        boolean ok = Root.ensure();
        if (!ok) return false;
        Root.write(chmodCpu());
        Root.write(chmodGpu());
        return true;
    }

    private static String chmodCpu() {
        StringBuilder b = new StringBuilder();
        for (DeviceProfile.Cluster c : profile().clusters) {
            if (b.length() > 0) b.append("; ");
            b.append("chmod 644 ").append(c.path)
                    .append("/scaling_max_freq ").append(c.path)
                    .append("/scaling_min_freq ").append(c.path)
                    .append("/scaling_governor");
        }
        return b.toString();
    }

    private static String chmodGpu() {
        DeviceProfile p = profile();
        if (p.gpuPath == null || p.gpuPath.isEmpty()) return "true";
        if (p.kgsl) {
            return "chmod 644 " + p.gpuPath + "/max_gpuclk " + p.gpuPath
                    + "/devfreq/max_freq " + p.gpuPath + "/devfreq/min_freq "
                    + p.gpuPath + "/devfreq/governor"
                    + "; chmod 644 /sys/kernel/gpu/gpu_max_clock"
                    + " /sys/kernel/gpu/gpu_min_clock 2>/dev/null";
        }
        return "chmod 644 " + p.gpuPath + "/max_freq " + p.gpuPath
                + "/min_freq " + p.gpuPath + "/governor";
    }

    /**
     * PServer-only preparation for the benchmark. It deliberately never touches
     * su, so a missing PServer leaves the stress test read-only instead of
     * prompting for root.
     */
    static boolean preparePServer() {
        if (!PServer.available()) return false;
        for (DeviceProfile.Cluster c : profile().clusters) {
            PServer.run("chmod 644 " + c.path + "/scaling_max_freq "
                    + c.path + "/scaling_min_freq " + c.path + "/scaling_governor");
            for (int cpu : c.cpus) {
                PServer.run("chmod 644 /sys/devices/system/cpu/cpu" + cpu
                        + "/cpufreq/scaling_max_freq /sys/devices/system/cpu/cpu"
                        + cpu + "/cpufreq/scaling_min_freq 2>/dev/null");
            }
        }
        PServer.run(chmodGpu());
        return true;
    }

    static void setCpuPServer(Cpu c, int max, int min, String governor) {
        if (c == null || c.freqs.length == 0 || !PServer.available()) return;
        int lowest = c.freqs[0];
        max = Math.max(min, max);
        min = Math.max(c.floorMin, min);
        max = Math.max(min, max);
        max = snap(c.freqs, max);
        min = snap(c.freqs, min);
        if (min > max) min = max;
        String d = cpuPath(c);
        if (governor != null && governor.matches("[A-Za-z0-9_\\-]+")) {
            PServer.run("echo " + governor + " > " + d + "/scaling_governor");
        }
        PServer.run("echo " + lowest + " > " + d + "/scaling_min_freq");
        PServer.run("echo " + max + " > " + d + "/scaling_max_freq");
        PServer.run("echo " + min + " > " + d + "/scaling_min_freq");
        for (int cpu : c.cpus) {
            PServer.run("echo " + lowest + " > /sys/devices/system/cpu/cpu"
                    + cpu + "/cpufreq/scaling_min_freq");
        }
        for (int cpu : c.cpus) {
            PServer.run("echo " + max + " > /sys/devices/system/cpu/cpu"
                    + cpu + "/cpufreq/scaling_max_freq");
        }
        for (int cpu : c.cpus) {
            PServer.run("echo " + min + " > /sys/devices/system/cpu/cpu"
                    + cpu + "/cpufreq/scaling_min_freq");
        }
    }

    static void setGpuPServer(Gpu g, int max, int min) {
        if (g == null || g.freqs.length == 0 || !PServer.available()) return;
        int lowest = g.freqs[0];
        min = Math.max(lowest, min);
        max = Math.max(min, max);
        DeviceProfile p = profile();
        String d = p.gpuPath;
        if (d == null || d.isEmpty()) return;
        PServer.run("echo " + max + " > " + d
                + (p.kgsl ? "/max_gpuclk" : "/max_freq"));
        PServer.run("echo " + lowest + " > " + d + "/"
                + (p.kgsl ? "devfreq/min_freq" : "min_freq"));
        PServer.run("echo " + max + " > " + d + "/"
                + (p.kgsl ? "devfreq/max_freq" : "max_freq"));
        PServer.run("echo " + min + " > " + d + "/"
                + (p.kgsl ? "devfreq/min_freq" : "min_freq"));
        if (p.kgsl && new java.io.File("/sys/kernel/gpu/gpu_max_clock").exists()) {
            PServer.run("echo " + (max / 1_000_000) + " > /sys/kernel/gpu/gpu_max_clock");
        }
    }

    static void setFanModePServer(int mode) {
        if (!PServer.available()) return;
        PServer.run("settings put system fan_mode " + mode
                + "; settings put global fan_mode " + mode);
        if (fanIsHwmon()) {
            // STOCK (FAN_SMART) hands the blower to the system; only explicit
            // Pavo-controlled modes write a duty here.
            int duty = mode == FAN_OFF ? 0
                    : mode == FAN_LOW ? 10
                    : mode == FAN_HIGH ? 100 : -1;
            if (duty >= 0) runHwmonSetPServer(duty);
        }
    }

    /** Bench mode fan: manual 100% so the blower ramps immediately. */
    static void setFanManualPServer(int percent) {
        if (!PServer.available()) return;
        int value = fanValue(percent);
        PServer.run("settings put system fan_mode " + FAN_MANUAL
                + "; settings put global fan_mode " + FAN_MANUAL
                + "; settings put system fan_speed " + value
                + "; settings put global fan_speed " + value);
        if (fanIsHwmon()) runHwmonSetPServer(percent);
    }

    static void setFanSpeedPServer(int raw) {
        if (!PServer.available()) return;
        PServer.run("settings put system fan_speed " + raw
                + "; settings put global fan_speed " + raw);
        if (fanIsHwmon()) {
            int period = fanPeriodValue();
            int percent = period > 0
                    ? Math.round(raw * 100f / period) : 0;
            runHwmonSetPServer(percent);
        }
    }

    private static void runHwmonSetPServer(int percent) {
        String cmd = hwmonSet(percent);
        if (!cmd.isEmpty()) PServer.run(cmd.startsWith("; ") ? cmd.substring(2) : cmd);
    }

    static void setCpu(Cpu c, int max, int min, String governor) {
        if (c == null || c.freqs.length == 0) return;
        int lowest = c.freqs[0];
        max = Math.max(min, max);
        min = Math.max(c.floorMin, min);
        max = Math.max(min, max);
        // Snap to this device's table: a preset stored on another device (or a
        // restored config) must never write a frequency the kernel cannot take.
        max = snap(c.freqs, max);
        min = snap(c.freqs, min);
        if (min > max) min = max;
        String d = cpuPath(c);
        StringBuilder policy = new StringBuilder("d=").append(d).append("; ");
        if (governor != null && governor.matches("[A-Za-z0-9_\\-]+")) {
            policy.append("echo ").append(governor).append(" >$d/scaling_governor; ");
        }
        policy.append("echo ").append(lowest).append(" >$d/scaling_min_freq; ");
        policy.append("echo ").append(max).append(" >$d/scaling_max_freq; ");
        policy.append("echo ").append(min).append(" >$d/scaling_min_freq");
        Root.write(policy.toString());
        // The vendor writes per-core max and min nodes independently of the
        // policy cap. Lower every core's minimum before the max (a max below an
        // old per-core minimum would clamp that minimum up), then write the max
        // and restore the target minimum. This keeps the governor free to drop
        // below the preset cap instead of pinning at it. One shell loop per
        // cluster: a write per node meant dozens of pservice transactions on
        // every hold tick, which kept the CPUs busy and defeated idle.
        StringBuilder cpus = new StringBuilder();
        for (int cpu : c.cpus) {
            if (cpus.length() > 0) cpus.append(' ');
            cpus.append(cpu);
        }
        String perCore = "for c in " + cpus + "; do f=/sys/devices/system/cpu/cpu$c/cpufreq; "
                + "echo " + lowest + " >$f/scaling_min_freq; "
                + "echo " + max + " >$f/scaling_max_freq; "
                + "echo " + min + " >$f/scaling_min_freq; done";
        if (perCore.length() <= 250 || PServer.isRootFallback()) {
            PServer.run(perCore);
        } else {
            // Too long for one PServer transaction: run it as a single script
            // so the shell loop is never split on its internal semicolons.
            PServer.exec(perCore);
        }
    }

    static void setGpu(Gpu g, int max, int min) {
        if (g == null || g.freqs.length == 0) return;
        DeviceProfile p = profile();
        String d = p.gpuPath;
        if (d == null || d.isEmpty()) return;
        int lowest = g.freqs[0];
        min = Math.max(lowest, min);
        max = Math.max(min, max);
        max = snap(g.freqs, max);
        min = snap(g.freqs, min);
        if (min > max) min = max;
        if (p.kgsl) {
            String cmd = "d=" + d + "; echo " + max + " >$d/max_gpuclk; "
                    + "echo " + lowest + " >$d/devfreq/min_freq; "
                    + "echo " + max + " >$d/devfreq/max_freq; "
                    + "echo " + min + " >$d/devfreq/min_freq";
            // Some Odin kernels route the GPU cap through the vendor interface
            // instead of kgsl's devfreq nodes.
            if (new java.io.File("/sys/kernel/gpu/gpu_max_clock").exists()) {
                cmd += "; echo " + (max / 1_000_000) + " > /sys/kernel/gpu/gpu_max_clock";
            }
            Root.write(cmd);
        } else {
            Root.write("d=" + d + "; echo " + max + " >$d/max_freq; "
                    + "echo " + lowest + " >$d/min_freq; "
                    + "echo " + max + " >$d/max_freq; "
                    + "echo " + min + " >$d/min_freq");
        }
    }

    /**
     * Stock preset = hand CPU/GPU clocks and governors back to the system.
     * Restore the device's full CPU range (lowest available minimum, top
     * maximum, WALT when available), the 1.1 GHz GPU ceiling, the Odin 3
     * 660 MHz GPU floor, and release a latched kgsl cooling cap when cool.
     */
    static void releaseClocksToSystem(Context context) {
        if (!Root.ensure()) return;
        State s = readStateForHold(context);
        if (s == null) return;
        if (s.efficiency != null && s.efficiency.freqs.length > 0) {
            int[] f = s.efficiency.freqs;
            setCpu(s.efficiency, f[f.length - 1], f[0], systemGovernor(s.efficiency));
        }
        if (s.performance != null && s.performance.freqs.length > 0) {
            int[] f = s.performance.freqs;
            setCpu(s.performance, f[f.length - 1], f[0], systemGovernor(s.performance));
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
            setGpu(s.gpu, max, min);
            DeviceProfile p = profile();
            String dir = p.gpuPath;
            if (p.kgsl && dir != null && !dir.isEmpty()) {
                if (new java.io.File(dir + "/min_clock_mhz").exists()) {
                    Root.write("echo " + (min / 1_000_000) + " > " + dir + "/min_clock_mhz");
                }
                if (new java.io.File(dir + "/max_gpuclk").exists()) {
                    Root.write("echo " + max + " > " + dir + "/max_gpuclk");
                }
                if (s.gpuTemp > 0f && s.gpuTemp < 85f) {
                    java.io.File thermal = new java.io.File("/sys/class/thermal");
                    java.io.File[] devs = thermal.listFiles();
                    if (devs != null) {
                        for (java.io.File cd : devs) {
                            if (!cd.getName().startsWith("cooling_device")) continue;
                            String type = readText(cd.getAbsolutePath() + "/type");
                            if (type != null && "kgsl".equals(type.trim())) {
                                Root.write("echo 0 > " + cd.getAbsolutePath() + "/cur_state");
                            }
                        }
                    }
                }
            }
        }
    }

    private static String systemGovernor(Cpu c) {
        if (c == null || c.governors == null) return null;
        for (String g : c.governors) if ("walt".equals(g)) return g;
        return null;
    }

    /**
     * WALT parks the big cluster for apps the vendor does not treat as games.
     * A short boost migrates runnable work onto cores 6-7 and it stays there
     * while the load lasts; the firmware keeps the parked state otherwise.
     */
    static void setSchedBoost(boolean on) {
        if (!Root.ensure()) return;
        Root.write("echo " + (on ? "1" : "0") + " > /proc/sys/walt/sched_boost");
    }

    /** Current fan duty as a percentage, or -1 when it cannot be read. */
    static int fanPercent(android.content.Context context) {
        DeviceProfile p = profile();
        String dir = p.fanDir == null ? "" : p.fanDir;
        int period = fanPeriodValue();
        // The duty node is the real blower drive. The fan_speed setting is only
        // the last value written through the settings path and goes stale while
        // the vendor provider drives the fan directly, which made the curve
        // seed from a stale 100% and the live graph disagree with the fan.
        if (!dir.isEmpty()) {
            if (fanIsHwmon()) {
                int pwm = readFanNode(dir + "/pwm1", true);
                if (pwm >= 0) {
                    return Math.max(0, Math.min(100,
                            Math.round(pwm * 100f / 255f)));
                }
            } else {
                int duty = readFanNode(dir + "/duty", true);
                int nodePeriod = readFanNode(dir + "/period", true);
                if (nodePeriod <= 0) nodePeriod = p.fanPeriod;
                if (nodePeriod <= 0) nodePeriod = 50000;
                if (duty >= 0 && nodePeriod > 0) {
                    return Math.max(0, Math.min(100,
                            Math.round(duty * 100f / nodePeriod)));
                }
            }
        }
        int raw = fanSpeed(context);
        if (raw >= 0) {
            return Math.max(0, Math.min(100, Math.round(raw * 100f / period)));
        }
        return -1;
    }

    private static int fanPeriodValue() {
        if (fanIsHwmon()) return 255;
        int period = profile().fanPeriod;
        return period > 0 ? period : 50000;
    }

    /** Duty value for a percentage on this device's fan controller. */
    private static int fanValue(int percent) {
        int period = fanPeriodValue();
        return Math.max(1, Math.min(100, percent)) * period / 100;
    }

    private static int hwmonPwm(int percent) {
        int p = Math.max(0, Math.min(100, percent));
        if (p <= 0) return 0;
        return Math.max(1, Math.min(255, Math.round(p * 255f / 100f)));
    }

    /** Shell fragment that drives a hwmon pwm1 fan; empty on stock gpio fans. */
    private static String hwmonSet(int percent) {
        if (!fanIsHwmon()) return "";
        String dir = fanDir();
        return "; echo 1 > " + dir + "/pwm1_enable; echo " + hwmonPwm(percent)
                + " > " + dir + "/pwm1";
    }

    private static int smartDuty() {
        float[] temps = readTemperaturesRaw();
        float temp = Math.max(temps[0], temps[1]);
        if (temp <= 0f) temp = 40f;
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
        // Presets are underclocks that belong to the user, not to the firmware
        // mode. Re-assert the targets currently held (per-app targets win over
        // the global config) so a mode switch neither undoes the cap nor
        // replaces an active per-app profile with the global one.
        int p0Max = prefs.tuneP0Max();
        int p0Min = prefs.tuneP0Min();
        int p6Max = prefs.tuneP6Max();
        int p6Min = prefs.tuneP6Min();
        int gpuMax = prefs.tuneGpuMax();
        int gpuMin = prefs.tuneGpuMin();
        String p0Gov = prefs.tuneP0Gov();
        String p6Gov = prefs.tuneP6Gov();
        if (p0Max <= 0 || p6Max <= 0 || gpuMax <= 0) {
            TuneConfig cfg = new TuneStore(app).global();
            if (cfg == null || cfg.p0Max <= 0 || cfg.p6Max <= 0 || cfg.gpuMax <= 0) {
                return false;
            }
            p0Max = cfg.p0Max;
            p0Min = cfg.p0Min;
            p6Max = cfg.p6Max;
            p6Min = cfg.p6Min;
            gpuMax = cfg.gpuMax;
            gpuMin = cfg.gpuMin;
            p0Gov = cfg.p0Gov;
            p6Gov = cfg.p6Gov;
            prefs.setTuneTargets(p0Max, p0Min, p0Gov, p6Max, p6Min, p6Gov, gpuMax, gpuMin);
        }
        State s = readStateForHold(app);
        if (s == null || s.efficiency == null || s.performance == null) return false;
        setCpu(s.efficiency, p0Max, p0Min, p0Gov);
        setCpu(s.performance, p6Max, p6Min, p6Gov);
        if (s.gpu != null) setGpu(s.gpu, gpuMax, gpuMin);
        prefs.setHoldMode(mode);
        return true;
    }

    static void setPerformanceMode(int mode) {
        Root.write("settings put system performance_mode " + mode
                + "; settings put global performance_mode " + mode);
    }

    /**
     * The firmware's fan quick-settings tile builds its list from the current
     * performance mode: Quiet is only offered outside High performance and Custom
     * only inside it. Leaving the fan on Quiet while switching to High (or on
     * Custom while leaving High) makes that tile throw on its next refresh, which
     * kills SystemUI - a refresh the charger always triggers.
     */
    static boolean fanModeFitsPerformance(int fan, int performance) {
        if (fan == 2) return false;             // legacy BALANCE: never in the list
        if (performance == 2) return fan != 1;  // High: Quiet is replaced by Custom
        return fan != 6;                        // otherwise Custom is not offered
    }

    static int safeFanMode(int fan, int performance) {
        return fanModeFitsPerformance(fan, performance) ? fan : FAN_SMART;
    }

    /** Fix a fan/performance pairing the firmware tile cannot render. */
    static void repairFanMode(android.content.Context context) {
        if (context == null) return;
        if (new Prefs(context).autoPerfEnabled()) return;
        // Never rewrite the mode of a fan loop Pavo is actively driving. In
        // particular the MANUAL fallback (fan_mode=6) is valid while the loop
        // runs and rewriting it to SMART restarts the vendor curve underneath.
        if (new Prefs(context).fanControlEnabled()
                && (FanEngine.isRunning() || FanCurveService.isActive()
                        || PerAppFanService.isRunning())) {
            return;
        }
        try {
            android.content.ContentResolver cr = context.getContentResolver();
            int performance = android.provider.Settings.System.getInt(
                    cr, "performance_mode", 0);
            int fan = android.provider.Settings.System.getInt(
                    cr, "fan_mode", FAN_SMART);
            if (fanModeFitsPerformance(fan, performance)) return;
            Root.write("settings put system fan_mode " + FAN_SMART
                    + "; settings put global fan_mode " + FAN_SMART);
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

    static void setFanMode(Context context, int mode) {
        if (mode == FAN_OFF) {
            setFanOff(context);
            return;
        }
        StringBuilder cmd = new StringBuilder();
        cmd.append("settings put system fan_mode ").append(mode)
                .append("; settings put global fan_mode ").append(mode);
        if (fanIsHwmon()) {
            int duty = mode == FAN_LOW ? 10
                    : mode == FAN_HIGH ? 100 : -1;
            if (duty >= 0) cmd.append(hwmonSet(duty));
        }
        Root.write(cmd.toString());
    }

    /**
     * Hands the blower back to the firmware's smart curve. A duty written through
     * the vendor provider cancels that curve, and writing fan_mode=4 while it is
     * already 4 changes nothing, so the fan would stay at the last duty. Bounce
     * through mode 1 first so the firmware picks the curve up again. Call from a
     * worker thread.
     */
    static void releaseFanToFirmware(Context context) {
        String cmd = "settings put system fan_mode " + FAN_LOW
                + "; settings put global fan_mode " + FAN_LOW
                + "; sleep 1"
                + "; settings put system fan_mode " + FAN_SMART
                + "; settings put global fan_mode " + FAN_SMART;
        // LineageOS has no vendor smart-curve daemon; stop the duty Pavo wrote
        // and let the system/odin3 fan daemon take over (0 is safe if no daemon).
        if (fanIsHwmon()) cmd += hwmonSet(0);
        Root.write(cmd);
    }

    /**
     * Turns the blower off through the vendor provider when it is available,
     * then clears the settings and writes a real zero duty.  Writing only
     * fan_mode=0 left the fan running whenever the provider loop had already
     * been cancelled by one of our duty writes.
     */
    static void setFanOff(Context context) {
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
            if (p.fanDir != null && !p.fanDir.isEmpty()) {
                cmd.append("; echo 0 > ").append(p.fanDir).append("/duty")
                        .append("; echo 0 > ").append(p.fanDir).append("/state");
            }
        }
        Root.write(cmd.toString());
    }

    static void setFanSpeed(int raw) {
        StringBuilder cmd = new StringBuilder("settings put system fan_speed ")
                .append(raw);
        if (fanIsHwmon()) {
            int period = fanPeriodValue();
            int percent = period > 0 ? Math.round(raw * 100f / period) : 0;
            cmd.append(hwmonSet(percent));
        }
        Root.write(cmd.toString());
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
    static boolean fanManualDrifted(Context context, int dutyPercent) {
        if (dutyPercent < 0) return true;
        if (fanIsHwmon()) {
            int live = fanPercent(context);
            return live < 0 || Math.abs(live - dutyPercent) > 2;
        }
        // The vendor provider writes the duty node directly and leaves
        // fan_mode=4 (SMART), so a settings-mode check returned true on every
        // steady tick and rewrote the duty every 500 ms. Compare the real duty
        // node first; fall back to the settings pair only when it is unreadable.
        int live = fanPercent(context);
        if (live >= 0) {
            if (Math.abs(live - dutyPercent) > 2) return true;
            if (fanMode(context) == FAN_MANUAL) {
                int speed = fanSpeed(context);
                return speed >= 0 && speed != dutyPercent * 500;
            }
            return false;
        }
        if (fanMode(context) != FAN_MANUAL) return true;
        int speed = fanSpeed(context);
        return speed >= 0 && speed != dutyPercent * 500;
    }

    static void setFanManual(int percent) {
        int value = fanValue(percent);
        Root.write("settings put system fan_mode " + FAN_MANUAL
                + "; settings put global fan_mode " + FAN_MANUAL
                + "; settings put system fan_speed " + value
                + "; settings put global fan_speed " + value
                + hwmonSet(percent));
    }

    /** Duty only: leaves the fan mode alone, so the firmware's fan daemon and
     *  its quick-settings tile are not re-notified on every curve tick. */
    static void setFanDuty(int percent) {
        int value = fanValue(percent);
        Root.write("settings put system fan_speed " + value
                + "; settings put global fan_speed " + value
                + hwmonSet(percent));
    }

    static int snap(int[] values, int value) {
        if (values == null || values.length == 0) return value;
        return values[closestIndex(values, value)];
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
        int wantMax = snap(c.freqs, Math.max(lo, max));
        int wantMin = snap(c.freqs, lo);
        int liveMax = readIntQuiet(cpuPath(c) + "/scaling_max_freq");
        // Undo a cap lift, but leave a lower cap alone: that is the firmware
        // thermal service throttling below the user's ceiling.
        if (liveMax > 0 && liveMax > wantMax) return true;
        if (governor != null && !governor.isEmpty()) {
            String liveGov = readWordQuiet(cpuPath(c) + "/scaling_governor");
            if (liveGov != null && !governor.equals(liveGov)) return true;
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
        int wantMax = snap(g.freqs, Math.max(lo, max));
        int wantMin = snap(g.freqs, lo);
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

    private static int[] readInts(String path) {
        String text = readText(path);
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

    private static String[] readWords(String path) {
        String text = readText(path);
        if (text == null) return new String[0];
        String[] parts = text.trim().split("\\s+");
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) out.add(part);
        }
        return out.toArray(new String[0]);
    }

    private static String readWord(String path) {
        String text = readText(path);
        return text == null ? null : text.trim();
    }

    private static String readText(String path) {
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
        // Locked-down firmwares hide cpufreq/kgsl nodes from apps but let the
        // privileged channel read them; without this the tuner sees empty
        // clock tables and its sliders go dead.
        String out = Root.run("cat " + path);
        return out == null || out.isEmpty() ? null : out.trim();
    }

    private static int readInt(String path) {
        return parseInt(readText(path));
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
            synchronized (LOCK) {
                checked = false;
                checkedAt = 0L;
                ready = false;
                mode = 0;
                PServer.reset();
            }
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

        static void write(String command) {
            writeOk(command);
        }

        static boolean writeOk(String command) {
            if (command == null || command.isEmpty()) return false;
            synchronized (LOCK) {
                if (mode == 0 && PServer.available()) mode = 1;
                if (mode != 1) return false;
                if (command.length() <= 250 || PServer.isRootFallback()) {
                    return PServer.run(command);
                }
                // Long shell expressions (loops, quoted strings) cannot be split
                // safely on semicolons; run them as a private script instead.
                PServer.exec(command, 900L);
                return PServer.available();
            }
        }

        static void close() {
            synchronized (LOCK) {
                try {
                    if (writer != null) writer.close();
                } catch (Throwable ignored) {
                }
                try {
                    if (process != null) process.destroy();
                } catch (Throwable ignored) {
                }
                writer = null;
                process = null;
            }
        }
    }
}
