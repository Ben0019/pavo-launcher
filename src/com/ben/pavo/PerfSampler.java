package com.ben.pavo;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Reads the device's performance counters directly from sysfs/procfs, and asks the
 * PServer daemon to dump the foreground layer's SurfaceFlinger frame timestamps for
 * the FPS meter. No root shell is needed on AYN/Retroid firmware.
 */
final class PerfSampler {
    private static final long FPS_WINDOW_NS = 600_000_000L;
    /** Frames older than this mean the resolved surface is no longer drawing. */
    private static final long FPS_STALE_NS = 3_500_000_000L;
    private static final long PSERVER_OFF_NS = 30_000_000_000L;
    /**
     * Runs on the device's PServer daemon (the same service ClusterTune and
     * PULSE use), so the FPS meter works on AYN/Retroid handhelds without a
     * user-granted root shell. The daemon is fire-and-forget, so the script
     * writes its output to a file in our cache dir and we poll for it.
     */
    private static final String PSERVER_SCRIPT =
            "out=\"$1\"; tok=\"$2\"\n"
            + "tmp=\"$out.$tok.tmp\"\n"
            + "top=$(dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity)\n"
            + "comp=$(printf '%s\\n' \"$top\" | grep -oE '[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+' | head -n1)\n"
            + "pkg=${comp%%/*}; cls=${comp#*/}\n"
            + "case \"$cls\" in .*) cls=\"$pkg$cls\";; esac\n"
            + "case \"$comp\" in */*/*) pkg=; cls=;; esac\n"
            + "case \"$pkg\" in *.*) ;; *) pkg=; cls=;; esac\n"
            + "case \"$cls\" in *.*) ;; *) pkg=; cls=;; esac\n"
            + "case \"$pkg\" in ''|*[!A-Za-z0-9_.]*) pkg=; cls=;; esac\n"
            + "case \"$cls\" in ''|*[!A-Za-z0-9_.$]*) pkg=; cls=;; esac\n"
            + "if [ -z \"$comp\" ] || [ -z \"$pkg\" ] || [ -z \"$cls\" ] || [ \"$pkg\" = \"$comp\" ]; then pkg=; cls=; fi\n"
            + "full=\"$pkg/$cls\"\n"
            + "game=\n"
            + "gcache=\"${out%/*}/aurora-fps.game\"\n"
            + "now=$(date +%s)\n"
            + "case \"$pkg\" in\n"
            + "  com.ludashi.benchmark|com.winplay.amphora|*winlator*|*winplay*|*ludashi*)\n"
            + "    case \"$cls\" in\n"
            + "      *XServerDisplayActivity*)\n"
            + "        gcached=0\n"
            + "        if [ -f \"$gcache\" ]; then\n"
            + "          IFS='|' read -r cfull ctime cgame < \"$gcache\"\n"
            + "          if [ \"$cfull\" = \"$full\" ] && [ -n \"$ctime\" ] && [ $((now - ctime)) -le 5 ]; then\n"
            + "            gcached=1\n"
            + "            [ \"$cgame\" != '-' ] && game=\"$cgame\"\n"
            + "          fi\n"
            + "        fi\n"
            + "        if [ \"$gcached\" = 0 ]; then\n"
            + "          for root in /storage/emulated/0/Winlator/WinplayLogs /storage/emulated/0/winlator/WinplayLogs /sdcard/Winlator/WinplayLogs; do\n"
            + "            [ -d \"$root\" ] || continue\n"
            + "            latest=$(find \"$root\" -type f -name '*_session_*.txt' -exec stat -c '%Y|%n' {} \\; 2>/dev/null | sort -nr | head -n1 | cut -d'|' -f2-)\n"
            + "            [ -n \"$latest\" ] || continue\n"
            + "            mt=$(stat -c %Y \"$latest\" 2>/dev/null)\n"
            + "            if [ -n \"$mt\" ] && [ $((now - mt)) -le 86400 ]; then\n"
            + "              game=$(grep -m1 '^game=' \"$latest\" 2>/dev/null | cut -d= -f2-)\n"
            + "              [ -z \"$game\" ] && game=$(basename \"$(dirname \"$latest\")\")\n"
            + "              [ -n \"$game\" ] && break\n"
            + "            fi\n"
            + "          done\n"
            + "          game=$(printf '%s' \"$game\" | tr -d '\\r\\n\\t|' | cut -c1-80)\n"
            + "          tmpg=\"$gcache.$tok\"\n"
            + "          printf '%s|%s|%s\\n' \"$full\" \"$now\" \"${game:--}\" > \"$tmpg\" 2>/dev/null && mv \"$tmpg\" \"$gcache\" 2>/dev/null\n"
            + "        fi\n"
            + "        ;;\n"
            + "    esac\n"
            + "    ;;\n"
            + "esac\n"
            + "{\n"
            + "game=$(printf '%s' \"$game\" | tr -d '\\r\\n\\t|' | cut -c1-80)\n"
            + "echo \"TOKEN:$tok\"\n"
            + "echo \"APP:$full\"\n"
            + "[ -n \"$game\" ] && echo \"GAME:$game\"\n"
            + "pid=$(pidof \"$pkg\" 2>/dev/null | awk '{print $1}')\n"
            + "if [ -n \"$pid\" ]; then\n"
            + "  if [ -n \"$game\" ]; then\n"
            + "    uid=$(stat -c %u /proc/$pid 2>/dev/null)\n"
            + "    rss=0\n"
            + "    if [ -n \"$uid\" ]; then\n"
            + "      for p in $(ps -A -o PID,UID 2>/dev/null | awk -v u=\"$uid\" '$2==u{print $1}'); do\n"
            + "        r=$(awk '/^VmRSS:/{print $2; exit}' /proc/$p/status 2>/dev/null)\n"
            + "        [ -n \"$r\" ] && rss=$((rss+r))\n"
            + "      done\n"
            + "    fi\n"
            + "    [ \"$rss\" -gt 0 ] && echo \"RSS:$rss\"\n"
            + "  else\n"
            + "    rss=$(grep VmRSS /proc/$pid/status 2>/dev/null | awk '{print $2}')\n"
            + "    [ -n \"$rss\" ] && echo \"RSS:$rss\"\n"
            + "  fi\n"
            + "fi\n"
            + "cands=\n"
            + "if [ -n \"$pkg\" ] && [ -n \"$cls\" ]; then cands=$(dumpsys SurfaceFlinger --list 2>/dev/null | grep -F \"$full\" "
            + "| grep -vE 'ActivityRecordInputSink|ActivityRecord|Splash Screen|Background for|animation-leash|Bounds for|Pavo performance overlay|ClusterTune|Cluster Tune' "
            + "| sed -E 's/^RequestedLayerState\\{([0-9a-f]+ )?//; s/ parentId=.*$//' | head -n 8); fi\n"
            + "cached=$(cat \"${out%/*}/aurora-fps.layer\" 2>/dev/null)\n"
            + "svs=$(printf '%s\\n' \"$cands\" | grep -F 'SurfaceView[')\n"
            + "svbest=; svframe=\n"
            + "if [ -n \"$svs\" ]; then\n"
            + "  sfdump=$(dumpsys SurfaceFlinger 2>/dev/null)\n"
            + "  while IFS= read -r cand; do\n"
            + "    [ -z \"$cand\" ] && continue\n"
            + "    f=$(printf '%s\\n' \"$sfdump\" | awk -v pat=\"$cand\" '/^  Layer \\[/{f=(index($0,pat)>0); next} f&&/frame=/{match($0,/frame=[0-9]+/); if(RSTART>0){print substr($0,RSTART+6,RLENGTH-6); exit}}')\n"
            + "    [ -n \"$f\" ] && { svbest=\"$cand\"; svframe=\"$f\"; break; }\n"
            + "  done <<EOF\n$svs\nEOF\n"
            + "fi\n"
            + "if [ -z \"$svbest\" ] && [ -n \"$cached\" ] && printf '%s\\n' \"$cands\" | grep -Fxq \"$cached\"; then svbest=\"$cached\"; fi\n"
            + "if [ -n \"$svbest\" ]; then\n"
            + "  o=$(dumpsys SurfaceFlinger --latency \"$svbest\" 2>/dev/null)\n"
            + "  n=$(printf '%s\\n' \"$o\" | awk 'NR>1 && $2+0>0 {c++} END {print c+0}')\n"
            + "  if [ \"$n\" -gt 0 ]; then echo \"LAYER:$svbest\"; printf '%s\\n' \"$o\";\n"
            + "  else echo \"LAYER:$svbest\"; echo \"FRAME:$svframe\"; fi\n"
            + "else\n"
            + "  best=; bestn=-1; bestout=; bestnewest=0\n"
            + "  while IFS= read -r cand; do\n"
            + "    [ -z \"$cand\" ] && continue\n"
            + "    o=$(dumpsys SurfaceFlinger --latency \"$cand\" 2>/dev/null)\n"
            + "    n=$(printf '%s\\n' \"$o\" | awk 'NR>1 && $2+0>0 {c++} END {print c+0}')\n"
            + "    nw=$(printf '%s\\n' \"$o\" | awk 'NR>1 && $2+0>0 {if ($2+0>m) m=$2+0} END {printf \"%.0f\\n\", m}')\n"
            + "    if [ \"$n\" -gt \"$bestn\" ] || { [ \"$n\" -eq \"$bestn\" ] && awk -v a=\"${nw:-0}\" -v b=\"$bestnewest\" 'BEGIN{exit !(a>b)}'; }; then\n"
            + "      best=\"$cand\"; bestn=\"$n\"; bestout=\"$o\"; bestnewest=\"${nw:-0}\"\n"
            + "    fi\n"
            + "  done <<EOF\n$cands\nEOF\n"
            + "  if [ -n \"$best\" ] && [ \"$bestn\" -gt 0 ]; then echo \"LAYER:$best\"; printf '%s\\n' \"$bestout\";\n"
            + "  else\n"
            + "    sfdump=$(dumpsys SurfaceFlinger 2>/dev/null)\n"
            + "    fb=; fn=\n"
            + "    while IFS= read -r cand; do\n"
            + "      [ -z \"$cand\" ] && continue\n"
            + "      f=$(printf '%s\\n' \"$sfdump\" | awk -v pat=\"$cand\" '/^  Layer \\[/{f=(index($0,pat)>0); next} f&&/frame=/{match($0,/frame=[0-9]+/); if(RSTART>0){print substr($0,RSTART+6,RLENGTH-6); exit}}')\n"
            + "      [ -n \"$f\" ] && { fb=\"$cand\"; fn=\"$f\"; break; }\n"
            + "    done <<EOF\n$cands\nEOF\n"
            + "    if [ -n \"$fb\" ]; then echo \"LAYER:$fb\"; echo \"FRAME:$fn\"; else echo \"LAYER:\"; fi\n"
            + "  fi\n"
            + "fi\n"
            + "} > \"$tmp\" 2>/dev/null\n"
            + "chmod 644 \"$tmp\"\n"
            + "mv \"$tmp\" \"$out\"\n";

    /** Privileged snapshot used when SELinux hides the counters from apps. */
    private static final String PROC_SCRIPT =
            "out=\"$1\"; tok=\"$2\"; tmp=\"$out.tmp\"\n"
            + "{\n"
            + "  echo \"TOKEN:$tok\"\n"
            + "  echo '##STAT'\n"
            + "  cat /proc/stat 2>/dev/null\n"
            + "  echo '##GPUCLK'\n"
            + "  cat /sys/class/kgsl/kgsl-3d0/devfreq/cur_freq 2>/dev/null"
            + " || cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null\n"
            + "  echo '##GPUMAX'\n"
            + "  cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null\n"
            + "  echo '##GPUCAP'\n"
            + "  cat /sys/class/kgsl/kgsl-3d0/devfreq/max_freq 2>/dev/null\n"
            + "  echo '##GPUAVAIL'\n"
            + "  cat /sys/class/kgsl/kgsl-3d0/gpu_available_frequencies 2>/dev/null\n"
            + "  echo '##GPUPCT'\n"
            + "  cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null\n"
            + "  echo '##GPUBUSY'\n"
            + "  cat /sys/class/kgsl/kgsl-3d0/gpubusy 2>/dev/null\n"
            + "  echo '##END'\n"
            + "} > \"$tmp\" 2>/dev/null\n"
            + "chmod 644 \"$tmp\" 2>/dev/null\n"
            + "mv \"$tmp\" \"$out\" 2>/dev/null\n";

    private static final long PROC_TIMEOUT_NS = 3_000_000_000L;
    private static final long SNAPSHOT_HOLD_NS = 3_500_000_000L;
    private static final long[] PROC_BACKOFF_NS = {
            0L, 2_000_000_000L, 5_000_000_000L, 15_000_000_000L, 60_000_000_000L
    };
    private File procScript;
    private File procOut;
    private String procToken;
    private long procStartedNs;
    private long procNextKickNs;
    private int procFailures;
    private long procSeq;
    private String rootText;

    /**
     * Continuous privileged snapshot pipeline. The script writes a tokenised
     * file; as soon as one result is consumed the next run is started so the
     * following sample has fresh GPU counters instead of showing — every other
     * tick. A slow/failed run only backs off; it never permanently disables
     * metrics for the process.
     */
    private String rootSnapshot(Context context, long now) {
        if (context == null) return null;
        File cache = context.getCacheDir();
        if (cache == null) return null;
        String text = null;
        try {
            if (procToken != null && procOut != null) {
                String outText = procOut.isFile() ? readAllText(procOut) : null;
                if (outText != null) {
                    try { procOut.delete(); } catch (Throwable ignored) {}
                    if (outText.contains("TOKEN:" + procToken)) {
                        text = outText;
                        procToken = null;
                        procOut = null;
                        procFailures = 0;
                        procNextKickNs = 0L;
                    } else {
                        procToken = null;
                        procOut = null;
                        procFailures++;
                        procNextKickNs = now + PROC_BACKOFF_NS[
                                Math.min(procFailures, PROC_BACKOFF_NS.length - 1)];
                    }
                } else if (now - procStartedNs > PROC_TIMEOUT_NS) {
                    try { procOut.delete(); } catch (Throwable ignored) {}
                    procToken = null;
                    procOut = null;
                    procFailures++;
                    procNextKickNs = now + PROC_BACKOFF_NS[
                            Math.min(procFailures, PROC_BACKOFF_NS.length - 1)];
                }
            }
            if (procToken == null && now >= procNextKickNs && PServer.available()) {
                if (procScript == null || !procScript.isFile()) {
                    procScript = freshScript(cache, "aurora-proc-", PROC_SCRIPT);
                }
                if (procScript != null && procScript.isFile()) {
                    String token = Long.toString(now) + "-" + Long.toString(++procSeq);
                    File out = new File(cache, "aurora-proc-" + token + ".txt");
                    if (PServer.run("sh " + procScript.getAbsolutePath() + " "
                            + out.getAbsolutePath() + " " + token)) {
                        procToken = token;
                        procOut = out;
                        procStartedNs = now;
                    } else {
                        procFailures++;
                        procNextKickNs = now + PROC_BACKOFF_NS[
                                Math.min(procFailures, PROC_BACKOFF_NS.length - 1)];
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return text;
    }

    /** Drop stale sampler scripts/outputs left by earlier service runs. */
    static void cleanupCache(Context context) {
        if (context == null) return;
        File cache = context.getCacheDir();
        if (cache == null) return;
        File[] files = cache.listFiles();
        if (files == null) return;
        long old = System.currentTimeMillis() - 60L * 60L * 1000L;
        for (File f : files) {
            if (f == null) continue;
            String n = f.getName();
            if (n.startsWith("aurora-proc-") || n.startsWith("aurora-proc.")
                    || n.startsWith("aurora-fps-") || n.startsWith("aurora-fps.")) {
                try { f.delete(); } catch (Throwable ignored) {}
            } else if (n.startsWith("pavo-root-") && f.lastModified() < old) {
                try { f.delete(); } catch (Throwable ignored) {}
            } else if (n.startsWith("pavo-top-") && n.endsWith(".sh") && f.lastModified() < old) {
                try { f.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    private static File freshScript(File cache, String prefix, String body) {
        try {
            File script = File.createTempFile(prefix, ".sh", cache);
            writeScript(script, body);
            return script;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean writeScript(File script, String body) {
        if (script == null) return false;
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(script, false);
            try {
                fos.write(body.getBytes("UTF-8"));
            } finally {
                fos.close();
            }
            script.setReadable(false, false);
            script.setWritable(false, false);
            script.setReadable(true, true);
            script.setWritable(true, true);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String section(String text, String name) {
        if (text == null) return null;
        String start = "##" + name + "\n";
        int a = text.indexOf(start);
        if (a < 0) return null;
        a += start.length();
        int b = text.indexOf("\n##", a);
        return b < 0 ? text.substring(a) : text.substring(a, b);
    }

    private File pserverScript;
    private long pserverOffUntil;
    private String pserverToken;
    private File pserverOut;
    private long pserverStartedNs;
    private long pserverSeq;

    private final int coreCount;
    private final long[] prevTotal = new long[PerfStats.MAX_CORES];
    private final long[] prevIdle = new long[PerfStats.MAX_CORES];
    private final long[] prevIdleUs = new long[PerfStats.MAX_CORES];
    private final long[] prevIdleAt = new long[PerfStats.MAX_CORES];
    private long prevCpuTotal;
    private long prevCpuIdle;
    private long prevGpuBusy;
    private long prevGpuTotal;
    private String cachedLayer;
    private long noLayerUntil;
    private final long[] fpsRecent = new long[3];
    private int fpsRecentCount;
    private int fpsRecentIndex;
    private String fpsRecentLayer;
    private String fpsFrameLayer;
    private long fpsFrameLast = -1;
    private long fpsFrameAtNs;
    private int lastFps;
    private boolean lastFpsValid;
    private long lastFpsAtNs;
    private String lastFpsPkg;
    private int fpsMisses;
    /** Keep the last reading across a missed sample rather than blanking it. */
    private static final long FPS_HOLD_NS = 3_000_000_000L;
    private long prevNetRx = -1;
    private long prevNetTx = -1;
    private long prevNetAt;
    private String cachedTargetPkg;
    private String cachedTargetCls;
    private String cachedGameLabel;
    private long cachedAppRamKb;
    private String writtenLayerHint;

    private final long[] cachedCoreCapHz = new long[PerfStats.MAX_CORES];
    private final long[] lastCoreCurHz = new long[PerfStats.MAX_CORES];
    private final long[] lastCoreCurAtNs = new long[PerfStats.MAX_CORES];
    private final boolean[] coreOnlineSeen = new boolean[PerfStats.MAX_CORES];
    private final float[] smoothedCore = new float[PerfStats.MAX_CORES];
    private final boolean[] coreSmoothed = new boolean[PerfStats.MAX_CORES];
    private boolean haveSmoothedCpu;
    private float smoothedCpu;
    private int shownCpu;
    private long lastCpuSmoothNs;
    private long lastCpuShownAtNs;
    private boolean cpuShownValid;
    private final float[] cpuRawWindow = new float[5];
    private int cpuRawCount;
    private int cpuRawIndex;
    private final float[] gpuRawWindow = new float[5];
    private int gpuRawCount;
    private int gpuRawIndex;
    private boolean haveSmoothedGpu;
    private float smoothedGpu;
    private int shownGpu;
    private long lastGpuSmoothNs;
    private long lastGpuShownAtNs;
    private boolean gpuShownValid;
    private long heldCpuHz, heldCpuMaxHz, heldClockAtNs;
    private long heldGpuHz, heldGpuMaxHz, heldGpuCapHz, heldGpuHwMax, heldGpuClockAtNs;
    private float heldCpuTempC, heldGpuTempC;
    private long heldCpuTempAtNs, heldGpuTempAtNs;
    private File[][] idleTimeFiles;
    private boolean idleFilesScanned;

    PerfSampler() {
        int count = 0;
        while (count < PerfStats.MAX_CORES
                && new File("/sys/devices/system/cpu/cpu" + count).exists()) {
            count++;
        }
        coreCount = Math.max(1, count);
    }

    PerfStats sample(Context context, boolean wantFps) {
        PerfStats s = new PerfStats();
        s.coreCount = coreCount;
        readCpu(s, context);
        readGpu(s, context);
        readMemory(s);
        readBattery(context, s);
        readNetwork(s);
        readMetadata(context, s);
        if (wantFps) readFps(s, context);
        s.thermalHot = s.cpuTempC >= 75f || s.gpuTempC >= 75f;
        if (s.thermalHot) s.throttle = "THERMAL";
        else if (s.cpuCapped) s.throttle = "CPU CAP";
        else if (s.gpuCapped) s.throttle = "GPU CAP";
        else s.throttle = "NONE";
        return s;
    }

    /**
     * RPM paired with each sampled {@link PerfStats}. PerfStats is shared with
     * other surfaces, so the sampler keeps the extra reading keyed by sample
     * and releases it once the sample is no longer referenced.
     */
    private static final Map<PerfStats, int[]> FAN_RPM =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Tachometer RPM for a sample, or -1 when unknown. */
    static int fanRpm(PerfStats s) {
        if (s == null) return -1;
        int[] v = FAN_RPM.get(s);
        return v == null ? -1 : v[0];
    }

    /** True when the RPM was estimated from duty because no tachometer exists. */
    static boolean fanRpmEstimated(PerfStats s) {
        if (s == null) return false;
        int[] v = FAN_RPM.get(s);
        return v != null && v[1] != 0;
    }

    private static void recordFanRpm(PerfStats s, int rpm, boolean estimated) {
        FAN_RPM.put(s, new int[]{rpm, estimated ? 1 : 0});
    }

    /** Fan duty, fan mode label, RPM and active preset, read off the main thread. */
    private void readMetadata(Context context, PerfStats s) {
        if (context == null) return;
        try {
            Prefs p = new Prefs(context);
            boolean auto = p.autoPerfEnabled();
            if (auto) {
                s.presetLabel = "AUTO";
                String bias = AutoPerfMode.fanBiasLabel(context, p.autoPerfFanBias());
                s.fanModeLabel = bias == null || bias.isEmpty()
                        ? Loc.s(context, "AUTO") : bias;
            } else {
                TuneConfig cfg = new TuneStore(context).global();
                String name = cfg == null || cfg.profile == null || cfg.profile.isEmpty()
                        ? PerfProfiles.MEDIUM : cfg.profile;
                s.presetLabel = name.toUpperCase(Locale.US);
                String mode = FanProfile.activeLabel(context);
                s.fanModeLabel = mode == null || mode.trim().isEmpty()
                        ? Loc.s(context, "STOCK") : mode;
            }
        } catch (Throwable ignored) {
        }
        int duty = -1;
        try {
            duty = PerfTuner.fanPercent(context);
        } catch (Throwable ignored) {
        }
        s.fanPercent = duty;
        int rpm = -1;
        boolean estimated = false;
        try {
            String dir = PerfTuner.fanDirPath();
            if (dir != null && !dir.isEmpty()) {
                File fanDir = new File(dir);
                if (PerfTuner.fanIsHwmon()) {
                    rpm = Math.max(0, readInt(new File(fanDir, "fan1_input"), 0));
                } else {
                    rpm = Math.max(0, readInt(new File(fanDir, "speed"), 0));
                }
            }
        } catch (Throwable ignored) {
            rpm = 0;
        }
        if (rpm <= 0) {
            if (duty > 0) {
                rpm = PerfTuner.estimatedRpm(duty);
                estimated = true;
            } else if (duty == 0) {
                rpm = 0;
            } else {
                rpm = -1;
            }
        }
        recordFanRpm(s, rpm, estimated);
    }

    /** Upload/download throughput since the previous sample. */
    private void readNetwork(PerfStats s) {
        long rx;
        long tx;
        try {
            rx = android.net.TrafficStats.getTotalRxBytes();
            tx = android.net.TrafficStats.getTotalTxBytes();
        } catch (Throwable t) {
            return;
        }
        if (rx < 0 || tx < 0) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (prevNetRx >= 0 && now > prevNetAt) {
            long dt = now - prevNetAt;
            if (dt <= 10_000L) {
                s.netRxBps = Math.max(0L, (rx - prevNetRx) * 1000L / dt);
                s.netTxBps = Math.max(0L, (tx - prevNetTx) * 1000L / dt);
                s.netKnown = true;
            }
        }
        prevNetRx = rx;
        prevNetTx = tx;
        prevNetAt = now;
    }

    private static float alphaFor(long dtNs, double tauSec) {
        double dt = Math.max(0.05, Math.min(3.0, dtNs / 1_000_000_000.0));
        return (float) (1.0 - Math.exp(-dt / Math.max(0.1, tauSec)));
    }

    private static float clampPercent(float v) {
        return Math.max(0f, Math.min(100f, v));
    }

    private static float windowMedian(float[] window, int count) {
        float[] copy = java.util.Arrays.copyOf(window, count);
        java.util.Arrays.sort(copy);
        if ((count & 1) == 1) return copy[count / 2];
        return (copy[count / 2 - 1] + copy[count / 2]) / 2f;
    }

    private void applyCpuUsage(PerfStats s, float raw, long nowNs) {
        if (raw >= 0f) {
            cpuRawWindow[cpuRawIndex] = clampPercent(raw);
            cpuRawIndex = (cpuRawIndex + 1) % cpuRawWindow.length;
            if (cpuRawCount < cpuRawWindow.length) cpuRawCount++;
            raw = windowMedian(cpuRawWindow, cpuRawCount);
            if (!haveSmoothedCpu) {
                haveSmoothedCpu = true;
                smoothedCpu = raw;
                shownCpu = Math.round(raw);
            } else {
                float a = alphaFor(nowNs - lastCpuSmoothNs, 1.6);
                smoothedCpu += a * (raw - smoothedCpu);
                int rounded = Math.round(smoothedCpu);
                if (rounded != shownCpu) shownCpu = rounded;
            }
            lastCpuSmoothNs = nowNs;
            cpuShownValid = true;
            lastCpuShownAtNs = nowNs;
            s.cpuUsage = shownCpu;
            s.cpuUsageKnown = true;
        } else if (cpuShownValid && nowNs - lastCpuShownAtNs <= SNAPSHOT_HOLD_NS) {
            s.cpuUsage = shownCpu;
            s.cpuUsageKnown = true;
        } else {
            s.cpuUsage = 0;
            s.cpuUsageKnown = false;
        }
    }

    private void applyGpuUsage(PerfStats s, int raw, long nowNs) {
        if (raw >= 0) {
            gpuRawWindow[gpuRawIndex] = Math.max(0, Math.min(100, raw));
            gpuRawIndex = (gpuRawIndex + 1) % gpuRawWindow.length;
            if (gpuRawCount < gpuRawWindow.length) gpuRawCount++;
            float filtered = windowMedian(gpuRawWindow, gpuRawCount);
            if (!haveSmoothedGpu) {
                haveSmoothedGpu = true;
                smoothedGpu = filtered;
                shownGpu = Math.round(filtered);
            } else {
                float a = alphaFor(nowNs - lastGpuSmoothNs, 1.5);
                smoothedGpu += a * (filtered - smoothedGpu);
                int rounded = Math.round(smoothedGpu);
                if (rounded != shownGpu) shownGpu = rounded;
            }
            lastGpuSmoothNs = nowNs;
            gpuShownValid = true;
            lastGpuShownAtNs = nowNs;
            s.gpuUsage = shownGpu;
            s.gpuUsageKnown = true;
        } else if (gpuShownValid && nowNs - lastGpuShownAtNs <= SNAPSHOT_HOLD_NS) {
            s.gpuUsage = shownGpu;
            s.gpuUsageKnown = true;
        } else {
            s.gpuUsage = 0;
            s.gpuUsageKnown = false;
        }
    }

    private void readCpu(PerfStats s, Context context) {
        long nowNs = System.nanoTime();
        long maxCur = 0;
        long maxCap = 0;
        for (int i = 0; i < s.coreCount; i++) {
            File base = new File("/sys/devices/system/cpu/cpu" + i);
            boolean isOnline;
            if (i == 0) {
                isOnline = true;
            } else {
                File onlineFile = new File(base, "online");
                String ot = onlineFile.exists() ? readText(onlineFile) : null;
                if (ot != null) isOnline = !"0".equals(ot.trim());
                else if (!onlineFile.exists()) isOnline = true;
                else isOnline = coreOnlineSeen[i];
            }
            coreOnlineSeen[i] = isOnline;
            s.coreOnline[i] = isOnline;
            long cap = cachedCoreCapHz[i];
            if (cap <= 0) {
                cap = readLong(new File(base, "cpufreq/cpuinfo_max_freq")) * 1000L;
                if (cap > 0) cachedCoreCapHz[i] = cap;
            }
            long cur = readLong(new File(base, "cpufreq/scaling_cur_freq")) * 1000L;
            if (cur > 0) {
                lastCoreCurHz[i] = cur;
                lastCoreCurAtNs[i] = nowNs;
            } else if (nowNs - lastCoreCurAtNs[i] <= SNAPSHOT_HOLD_NS) {
                cur = lastCoreCurHz[i];
            }
            long policyMax = readLong(new File(base, "cpufreq/scaling_max_freq")) * 1000L;
            if (isOnline && cap > 0 && policyMax > 0 && policyMax < cap * 0.92f) {
                s.cpuCapped = true;
            }
            s.coreMaxHz[i] = cap;
            s.coreHz[i] = cur;
            if (isOnline) {
                if (cur > maxCur) maxCur = cur;
                if (cap > maxCap) maxCap = cap;
            }
        }
        if (maxCur > 0) {
            heldCpuHz = maxCur;
            heldCpuMaxHz = maxCap;
            heldClockAtNs = nowNs;
        } else {
            if (nowNs - heldClockAtNs <= SNAPSHOT_HOLD_NS) {
                maxCur = heldCpuHz;
                maxCap = heldCpuMaxHz;
            }
        }
        if (maxCap <= 0 && nowNs - heldClockAtNs <= SNAPSHOT_HOLD_NS) {
            maxCap = heldCpuMaxHz;
        }
        s.cpuHz = maxCur;
        s.cpuMaxHz = maxCap;

        float cpuTemp = ThermalSensors.cpuTemp();
        if (cpuTemp > 0f) {
            heldCpuTempC = cpuTemp;
            heldCpuTempAtNs = nowNs;
        } else if (nowNs - heldCpuTempAtNs <= SNAPSHOT_HOLD_NS) {
            cpuTemp = heldCpuTempC;
        }
        s.cpuTempC = cpuTemp;

        rootText = null;
        String stat = readAllText(new File("/proc/stat"));
        if (stat != null && stat.contains("cpu0")) {
            parseStatUsage(s, stat, nowNs);
            return;
        }
        // /proc/stat is hidden from untrusted apps on this firmware. Prefer
        // the privileged snapshot over cpuidle residency: cluster-power-collapse
        // cores freeze their cpuidle timers, which makes residency read them as
        // 100% busy and inflates CPU% from ~5% to ~40%. The same snapshot also
        // serves the GPU counters below, so this is still one script per sample.
        if (PServer.available()) {
            rootText = rootSnapshot(context, nowNs);
            if (rootText != null) {
                String rootStat = section(rootText, "STAT");
                if (rootStat != null && rootStat.contains("cpu0")) {
                    parseStatUsage(s, rootStat, nowNs);
                    return;
                }
            }
            applyCpuUsage(s, -1f, nowNs);
            s.coreStatsKnown = false;
            return;
        }
        if (readUsageFromIdle(s, nowNs)) return;
        applyCpuUsage(s, -1f, nowNs);
        s.coreStatsKnown = false;
    }

    private void parseStatUsage(PerfStats s, String stat, long nowNs) {
        float alpha = haveSmoothedCpu
                ? alphaFor(nowNs - lastCpuSmoothNs, 1.3) : 1f;
        long aggregateTotal = 0;
        long aggregateIdle = 0;
        boolean haveAggregate = false;
        long onlineDt = 0;
        long onlineDi = 0;
        for (String line : stat.split("\n")) {
            if (!line.startsWith("cpu")) break;
            String[] p = line.trim().split("\\s+");
            if (p.length < 5) continue;
            if (line.startsWith("cpu ")) {
                long total = 0;
                int fields = Math.min(8, p.length - 1);
                for (int i = 1; i <= fields; i++) total += parseLong(p[i]);
                aggregateTotal = total;
                aggregateIdle = parseLong(p[4])
                        + (p.length > 5 ? parseLong(p[5]) : 0);
                haveAggregate = true;
                continue;
            }
            int index;
            try {
                index = Integer.parseInt(p[0].substring(3));
            } catch (Throwable ignored) {
                continue;
            }
            if (index < 0 || index >= s.coreCount) continue;
            long total = 0;
            int fields = Math.min(8, p.length - 1);
            for (int i = 1; i <= fields; i++) total += parseLong(p[i]);
            long idle = parseLong(p[4]) + (p.length > 5 ? parseLong(p[5]) : 0);
            long dt = total - prevTotal[index];
            long di = idle - prevIdle[index];
            if (prevTotal[index] > 0 && dt > 0) {
                float raw = clampPercent((dt - di) * 100f / dt);
                if (!coreSmoothed[index]) {
                    smoothedCore[index] = raw;
                    coreSmoothed[index] = true;
                } else {
                    smoothedCore[index] += alpha * (raw - smoothedCore[index]);
                }
                s.coreUsage[index] = smoothedCore[index];
                if (s.coreOnline[index]) {
                    onlineDt += dt;
                    onlineDi += di;
                }
            } else {
                s.coreUsage[index] = 0f;
            }
            prevTotal[index] = total;
            prevIdle[index] = idle;
        }
        s.coreStatsKnown = true;
        float rawCpu = -1f;
        if (haveAggregate) {
            if (prevCpuTotal > 0 && aggregateTotal > prevCpuTotal) {
                long dt = aggregateTotal - prevCpuTotal;
                long di = aggregateIdle - prevCpuIdle;
                rawCpu = clampPercent((dt - di) * 100f / dt);
            }
            prevCpuTotal = aggregateTotal;
            prevCpuIdle = aggregateIdle;
        } else if (onlineDt > 0) {
            rawCpu = clampPercent((onlineDt - onlineDi) * 100f / onlineDt);
        }
        applyCpuUsage(s, rawCpu, nowNs);
    }

    /**
     * CPU load from cpuidle residency: a core is busy whenever it is not in an
     * idle state. Works on firmwares that deny /proc/stat to untrusted apps.
     */
    private boolean readUsageFromIdle(PerfStats s, long nowNs) {
        if (!scanIdleFiles(s.coreCount)) return false;
        long now = android.os.SystemClock.elapsedRealtime();
        int measured = 0;
        float sum = 0f;
        for (int i = 0; i < s.coreCount; i++) {
            if (!s.coreOnline[i]) {
                prevIdleAt[i] = 0;
                continue;
            }
            File[] files = idleTimeFiles[i];
            if (files == null || files.length == 0) continue;
            long idleUs = idleTimeUs(files);
            if (idleUs < 0) {
                prevIdleAt[i] = 0;
                continue;
            }
            long at = prevIdleAt[i];
            long before = prevIdleUs[i];
            prevIdleUs[i] = idleUs;
            prevIdleAt[i] = now;
            if (at <= 0 || now <= at) continue;
            double elapsedUs = (now - at) * 1000.0;
            double idle = idleUs - before;
            if (elapsedUs <= 0 || idle < 0) continue;
            float raw = clampPercent((float) (100.0 - 100.0 * idle / elapsedUs));
            if (!coreSmoothed[i]) {
                smoothedCore[i] = raw;
                coreSmoothed[i] = true;
            } else {
                float alpha = alphaFor(nowNs - lastCpuSmoothNs, 1.3);
                smoothedCore[i] += alpha * (raw - smoothedCore[i]);
            }
            s.coreUsage[i] = smoothedCore[i];
            sum += s.coreUsage[i];
            measured++;
        }
        s.coreStatsKnown = true;
        if (measured == 0) {
            // Usable but still warming up: hold the previous display instead of
            // falling through to the root snapshot or flashing a dash.
            applyCpuUsage(s, -1f, nowNs);
            return true;
        }
        applyCpuUsage(s, sum / measured, nowNs);
        return true;
    }

    private boolean scanIdleFiles(int cores) {
        if (idleFilesScanned) return idleTimeFiles != null;
        idleFilesScanned = true;
        idleTimeFiles = new File[cores][];
        boolean any = false;
        for (int i = 0; i < cores; i++) {
            File base = new File("/sys/devices/system/cpu/cpu" + i + "/cpuidle");
            List<File> list = new ArrayList<>();
            File[] states = base.listFiles();
            if (states != null) {
                for (File st : states) {
                    if (st == null || !st.isDirectory()) continue;
                    String name = readText(new File(st, "name"));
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
            if (!list.isEmpty()) {
                idleTimeFiles[i] = list.toArray(new File[0]);
                any = true;
            }
        }
        return any;
    }

    /** Total time (microseconds) each core has spent in idle states, or -1. */
    private static long idleTimeUs(File[] files) {
        if (files == null || files.length == 0) return -1;
        long total = 0;
        boolean found = false;
        for (File f : files) {
            String text = readText(f);
            if (text == null) continue;
            long v = parseLong(text.trim());
            if (v < 0) continue;
            total += v;
            found = true;
        }
        return found ? total : -1;
    }

    private static int parseRatio(String text) {
        if (text == null || text.trim().isEmpty()) return -1;
        String[] p = text.trim().split("\\s+");
        if (p.length < 2) return -1;
        long busyCount = parseLong(p[0]);
        long totalCount = parseLong(p[1]);
        if (totalCount <= 0 || busyCount < 0 || busyCount > totalCount) return -1;
        return (int) Math.round(clampPercent(busyCount * 100f / totalCount));
    }

    private static long parseMaxFreq(String text) {
        if (text == null) return 0;
        long max = 0;
        for (String token : text.trim().split("\\s+")) {
            try {
                max = Math.max(max, Long.parseLong(token));
            } catch (Throwable ignored) {
            }
        }
        return max;
    }

    private void readGpu(PerfStats s, Context context) {
        DeviceProfile profile = DeviceProfile.get(null);
        File kgsl = profile.kgsl && profile.gpuPath != null && !profile.gpuPath.isEmpty()
                ? new File(profile.gpuPath) : new File("/sys/class/kgsl/kgsl-3d0");
        long hz = readLong(new File(kgsl, "devfreq/cur_freq"));
        if (hz <= 0) hz = readLong(new File(kgsl, "gpuclk"));
        long max = readLong(new File(kgsl, "max_gpuclk"));
        long cap = readLong(new File(kgsl, "devfreq/max_freq"));
        int busy = parseRatio(readText(new File(kgsl, "gpubusy")));
        if (busy < 0) {
            int pct = readPercentValue(new File(kgsl, "gpu_busy_percentage"));
            if (pct >= 0) busy = pct;
        }
        if (busy < 0) {
            int vendor = readPercentValue(new File("/sys/kernel/gpu/gpu_busy"));
            if (vendor >= 0) busy = vendor;
        }
        long hwMax = parseMaxFreq(readText(new File(kgsl, "gpu_available_frequencies")));
        if (hwMax > 0) heldGpuHwMax = hwMax;

        if (busy < 0 || hz <= 0 || max <= 0 || cap <= 0 || hwMax <= 0) {
            if (rootText == null) rootText = rootSnapshot(context, System.nanoTime());
            if (rootText != null) {
                if (busy < 0) {
                    int ratio = parseRatio(section(rootText, "GPUBUSY"));
                    if (ratio >= 0) {
                        busy = ratio;
                    } else {
                        String pct = section(rootText, "GPUPCT");
                        if (pct != null && !pct.trim().isEmpty()) {
                            long v = parseLong(pct.trim());
                            if (v >= 0) busy = (int) Math.round(clampPercent(v));
                        }
                    }
                }
                if (hz <= 0) {
                    String clock = section(rootText, "GPUCLK");
                    if (clock != null) hz = parseLong(clock.trim());
                }
                if (max <= 0) {
                    String rootMax = section(rootText, "GPUMAX");
                    if (rootMax != null) max = parseLong(rootMax.trim());
                }
                if (cap <= 0) {
                    String rootCap = section(rootText, "GPUCAP");
                    if (rootCap != null) cap = parseLong(rootCap.trim());
                }
                long rootHw = parseMaxFreq(section(rootText, "GPUAVAIL"));
                if (rootHw > 0) {
                    hwMax = rootHw;
                    heldGpuHwMax = rootHw;
                }
            }
        }

        if (hz <= 0 || max <= 0) {
            long cur = readLong(new File(kgsl, "devfreq/cur_freq"));
            long devCap = readLong(new File(kgsl, "devfreq/max_freq"));
            if (cur > 0) hz = cur;
            if (devCap > 0) {
                max = devCap;
                if (cap <= 0) cap = devCap;
            }
        }
        if (hz <= 0 || max <= 0 || cap <= 0 || hwMax <= 0) {
            File devfreq = new File("/sys/class/devfreq");
            File[] dirs = devfreq.listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    String name = readText(new File(d, "name"));
                    if (name == null) continue;
                    String n = (name + " " + d.getName()).toLowerCase(Locale.US);
                    if (!n.contains("kgsl") && !n.contains("gpu")
                            && !n.contains("mali") && !n.contains("3d")) continue;
                    long cur = readLong(new File(d, "cur_freq"));
                    long devCap = readLong(new File(d, "max_freq"));
                    if (cur > 0) hz = cur;
                    if (devCap > 0) {
                        max = devCap;
                        if (cap <= 0) cap = devCap;
                    }
                    break;
                }
            }
        }

        long nowNs = System.nanoTime();
        if (hz > 0) {
            heldGpuHz = hz;
            heldGpuClockAtNs = nowNs;
        } else if (nowNs - heldGpuClockAtNs <= SNAPSHOT_HOLD_NS) {
            hz = heldGpuHz;
        }
        if (max > 0) heldGpuMaxHz = max;
        else if (nowNs - heldGpuClockAtNs <= SNAPSHOT_HOLD_NS) max = heldGpuMaxHz;
        if (cap > 0) heldGpuCapHz = cap;
        else if (nowNs - heldGpuClockAtNs <= SNAPSHOT_HOLD_NS) cap = heldGpuCapHz;
        if (hwMax > 0) heldGpuHwMax = hwMax;
        else hwMax = heldGpuHwMax;

        if (hwMax > 0 && cap > 0 && cap < hwMax * 0.92f) {
            s.gpuCapped = true;
        }
        s.gpuHz = Math.max(0, hz);
        // Grade against the hardware maximum, never the current devfreq cap.
        s.gpuMaxHz = hwMax > 0 ? hwMax : Math.max(0, max);
        s.gpuCapHz = cap > 0 ? cap : Math.max(0, max);
        applyGpuUsage(s, busy, nowNs);
        float gpuTemp = ThermalSensors.gpuTemp();
        if (gpuTemp > 0f) {
            heldGpuTempC = gpuTemp;
            heldGpuTempAtNs = nowNs;
        } else if (nowNs - heldGpuTempAtNs <= SNAPSHOT_HOLD_NS) {
            gpuTemp = heldGpuTempC;
        }
        s.gpuTempC = gpuTemp;
    }

    private void readMemory(PerfStats s) {
        long total = 0;
        long avail = 0;
        long free = 0;
        long buffers = 0;
        long cached = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream("/proc/meminfo")))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 2) continue;
                long value = 0;
                try {
                    value = Long.parseLong(p[1]);
                } catch (Throwable ignored) {
                }
                if ("MemTotal:".equals(p[0])) total = value;
                else if ("MemAvailable:".equals(p[0])) avail = value;
                else if ("MemFree:".equals(p[0])) free = value;
                else if ("Buffers:".equals(p[0])) buffers = value;
                else if ("Cached:".equals(p[0])) cached = value;
            }
        } catch (Throwable ignored) {
        }
        if (avail <= 0) avail = free + buffers + cached;
        s.memTotalKb = total;
        s.memAvailKb = avail;
        s.memPercent = total > 0
                ? (int) Math.max(0, Math.min(100, Math.round((total - avail) * 100f / total)))
                : 0;
    }

    private void readBattery(Context context, PerfStats s) {
        try {
            BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
            IntentFilter batteryFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent battery = Build.VERSION.SDK_INT >= 33
                    ? context.registerReceiver(null, batteryFilter, Context.RECEIVER_NOT_EXPORTED)
                    : context.registerReceiver(null, batteryFilter);
            int pct = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            if (pct < 0 && battery != null) {
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) pct = Math.round(level * 100f / scale);
            }
            if (pct < 0) pct = readInt(new File("/sys/class/power_supply/battery/capacity"), -1);
            // -1 means unknown; never collapse that to 0% and pretend the battery is empty.
            s.battery = pct < 0 ? -1 : Math.max(0, Math.min(100, pct));

            long currentUa = 0;
            if (bm != null) {
                currentUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            }
            if (currentUa == 0 || currentUa == Integer.MIN_VALUE) {
                if (bm == null) {
                    currentUa = readLong(new File("/sys/class/power_supply/battery/current_now"));
                }
            }
            int plugged = battery == null ? 0
                    : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            if (battery != null) {
                int st = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                s.charging = st == BatteryManager.BATTERY_STATUS_CHARGING
                        || st == BatteryManager.BATTERY_STATUS_FULL;
            } else {
                String status = readText(new File("/sys/class/power_supply/battery/status"));
                if (status != null) {
                    s.charging = "Charging".equalsIgnoreCase(status)
                            || "Full".equalsIgnoreCase(status);
                }
            }
            long voltageUv = 0;
            if (battery != null) {
                voltageUv = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) * 1000L;
            }
            if (voltageUv <= 0) {
                voltageUv = readLong(new File("/sys/class/power_supply/battery/voltage_now"));
            }
            long tenths = 0;
            if (battery != null) {
                tenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
            }
            if (tenths <= 0) {
                tenths = readLong(new File("/sys/class/power_supply/battery/temp"));
            }
            if (tenths > 0) s.batteryTempC = tenths / 10f;
            if (voltageUv > 0 && currentUa != 0 && currentUa != Integer.MIN_VALUE) {
                float battW = currentUa / 1_000_000f * (voltageUv / 1_000_000f);
                long inUv = 0;
                long inUa = 0;
                if (plugged != 0) {
                    for (String dir : new String[]{"usb", "wireless"}) {
                        if (readInt(new File("/sys/class/power_supply/" + dir + "/online"), 0) != 1) {
                            continue;
                        }
                        long uv = readLong(new File("/sys/class/power_supply/" + dir + "/voltage_now"));
                        long ua = readLong(new File("/sys/class/power_supply/" + dir + "/current_now"));
                        if (uv > 0 && ua > 0) {
                            inUv = uv;
                            inUa = ua;
                            break;
                        }
                    }
                }
                if (inUv > 0 && inUa > 0) {
                    float inW = inUv / 1_000_000f * (inUa / 1_000_000f);
                    s.powerW = Math.max(0f, inW - battW);
                } else {
                    s.powerW = Math.abs(battW);
                }
            }
            if (bm != null) {
                s.chargeCounterUah = bm.getLongProperty(
                        BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
            }
        } catch (Throwable ignored) {
            s.battery = -1;
        }
    }

    private void readFps(PerfStats s, Context context) {
        long now = System.nanoTime();
        if (cachedLayer == null && now < noLayerUntil) {
            applyFpsHold(s, now);
        } else {
            readFpsViaPServer(s, context, now);
            if (!s.fpsValid) applyFpsHold(s, System.nanoTime());
        }
        if (cachedTargetPkg != null && !cachedTargetPkg.isEmpty()) {
            s.targetPkg = cachedTargetPkg;
            s.targetCls = cachedTargetCls;
            s.gameLabel = cachedGameLabel;
            if (cachedAppRamKb > 0L) s.appRamKb = cachedAppRamKb;
        }
    }

    /** Keep the last good reading over a missed/blocked sample. */
    private void applyFpsHold(PerfStats s, long now) {
        boolean samePkg = lastFpsPkg == null || cachedTargetPkg == null
                || lastFpsPkg.equals(cachedTargetPkg);
        if (lastFpsValid && now - lastFpsAtNs <= FPS_HOLD_NS && samePkg) {
            s.fps = lastFps;
            s.fpsValid = true;
        }
    }

    /** Target app changed: drop the old readings and re-resolve the layer. */
    private void resetFpsHold() {
        lastFpsValid = false;
        lastFpsPkg = null;
        fpsMisses = 0;
        cachedLayer = null;
        noLayerUntil = 0;
        fpsRecentLayer = null;
        fpsRecentCount = 0;
        fpsRecentIndex = 0;
        fpsFrameLayer = null;
        fpsFrameLast = -1;
        fpsFrameAtNs = 0;
    }

    /** Store the resolved layer for the next run; PServer commands must stay short. */
    private void writeLayerHint(File cache, String layer) {
        String next = layer == null ? "" : layer;
        File hint = new File(cache, "aurora-fps.layer");
        if (next.equals(writtenLayerHint) && (next.isEmpty() || hint.isFile())) return;
        writtenLayerHint = next;
        try {
            if (next.isEmpty()) {
                hint.delete();
                return;
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(hint);
            fos.write(next.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    private boolean pserverActive(Context context, long now) {
        if (context == null || now < pserverOffUntil) return false;
        return PServer.available();
    }

    /**
     * PServer is fire-and-forget: each sample kicks off a script run and the
     * next sample picks the file up. Nothing blocks the sampler thread, and a
     * slow layer scan on a SurfaceView app still resolves within a tick or two.
     */
    private void readFpsViaPServer(PerfStats s, Context context, long now) {
        if (now < pserverOffUntil || context == null) return;
        File cache = context.getCacheDir();
        if (cache == null) return;
        if (pserverScript == null || !pserverScript.exists()) {
            pserverScript = freshScript(cache, "aurora-fps-", PSERVER_SCRIPT);
            if (pserverScript == null) {
                pserverOffUntil = now + PSERVER_OFF_NS;
                return;
            }
        }
        boolean consumed = false;
        if (pserverToken != null && pserverOut != null) {
            String text = readAllText(pserverOut);
            if (text != null && text.contains("TOKEN:" + pserverToken)) {
                String token = pserverToken;
                File out = pserverOut;
                pserverToken = null;
                pserverOut = null;
                try {
                    out.delete();
                } catch (Throwable ignored) {
                }
                parseFpsLatency(s, text, true, now, FPS_STALE_NS);
                consumed = true;
            } else if (text != null) {
                // Wrong/partial file: drop it and back off briefly instead of
                // reading a stale response forever.
                File out = pserverOut;
                pserverToken = null;
                pserverOut = null;
                try {
                    out.delete();
                } catch (Throwable ignored) {
                }
                pserverOffUntil = now + 500_000_000L;
            } else if (now - pserverStartedNs > 4_000_000_000L) {
                // The daemon never came back with this run; try again next tick
                // instead of disabling the meter for a minute.
                File out = pserverOut;
                pserverToken = null;
                pserverOut = null;
                try {
                    out.delete();
                } catch (Throwable ignored) {
                }
            }
        }
        if (now < pserverOffUntil) return;
        // Keep the pipeline full: a run started right after a sample is read
        // on the next tick, so the overlay still refreshes once per sample.
        if (pserverToken == null) {
            String token = Long.toString(now) + "-" + (++pserverSeq);
            File out = new File(cache, "aurora-fps-" + token + ".txt");
            // The PServer transaction has a tight length limit, so the cached
            // layer is handed over in a sibling file instead of an argument.
            writeLayerHint(cache, cachedLayer);
            if (!PServer.run("sh " + pserverScript.getAbsolutePath() + " "
                    + out.getAbsolutePath() + " " + token)) {
                pserverOffUntil = now + PSERVER_OFF_NS;
                return;
            }
            pserverToken = token;
            pserverOut = out;
            pserverStartedNs = now;
        }
        if (consumed) return;
    }

    private void parseFpsLatency(PerfStats s, String out, boolean resolved, long now,
                                 long staleLimit) {
        boolean layerFound = !resolved;
        long newest = 0;
        long refreshNs = 0;
        String layer = null;
        long frameCount = -1;
        List<Long> times = new ArrayList<>();
        String[] lines = out.split("\n");
        String parsedGame = null;
        boolean sawApp = false;
        boolean emulatorTarget = false;
        for (String line : lines) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("APP:")) {
                sawApp = true;
                String comp = line.substring("APP:".length()).trim();
                int slash = comp.indexOf('/');
                if (slash > 0 && slash < comp.length() - 1 && comp.indexOf('/', slash + 1) < 0) {
                    String pkg = comp.substring(0, slash);
                    String cls = comp.substring(slash + 1);
                    boolean changed = !pkg.equals(cachedTargetPkg)
                            || !cls.equals(cachedTargetCls);
                    if (changed) resetFpsHold();
                    cachedTargetPkg = pkg;
                    cachedTargetCls = cls;
                    emulatorTarget = isEmulatorTarget(pkg, cls);
                    if (changed || !emulatorTarget) cachedGameLabel = null;
                } else {
                    if (cachedTargetPkg != null || cachedTargetCls != null) resetFpsHold();
                    cachedTargetPkg = null;
                    cachedTargetCls = null;
                    cachedAppRamKb = 0L;
                    cachedGameLabel = null;
                    emulatorTarget = false;
                }
                continue;
            }
            if (line.startsWith("GAME:")) {
                String game = sanitizeGameLabel(line.substring("GAME:".length()));
                if (!game.isEmpty()) parsedGame = game;
                continue;
            }
            if (line.startsWith("RSS:")) {
                try {
                    cachedAppRamKb = Long.parseLong(line.substring("RSS:".length()).trim());
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (line.startsWith("FRAME:")) {
                try {
                    frameCount = Long.parseLong(line.substring("FRAME:".length()).trim());
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (line.startsWith("LAYER:")) {
                layer = line.substring("LAYER:".length()).trim();
                layerFound = !layer.isEmpty();
                continue;
            }
            if (!layerFound) continue;
            String[] p = line.split("\\s+");
            if (p.length == 1) {
                // Header line of --latency: the panel's current vsync period.
                try {
                    long v = Long.parseLong(p[0]);
                    if (v >= 1_000_000L && v <= 40_000_000L) refreshNs = v;
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (p.length < 3) continue;
            long actual;
            try {
                actual = Long.parseLong(p[1]);
            } catch (Throwable ignored) {
                continue;
            }
            if (actual <= 0 || actual == Long.MAX_VALUE) continue;
            // Some drivers repeat the same present time for queued frames;
            // counting duplicates inflates the rate.
            if (!times.isEmpty() && actual <= times.get(times.size() - 1)) continue;
            times.add(actual);
            if (actual > newest) newest = actual;
        }
        if (parsedGame != null) cachedGameLabel = parsedGame;
        else if (sawApp && !emulatorTarget) cachedGameLabel = null;
        if (resolved) {
            if (layerFound) {
                cachedLayer = layer;
                fpsMisses = 0;
            }
        }
        if (layerFound && times.isEmpty() && frameCount >= 0) {
            // SurfaceView/BLAST layers expose no --latency rows on this
            // firmware; their frame counter in the layer dump still advances
            // once per presented game frame.
            s.targetPkg = cachedTargetPkg;
            s.targetCls = cachedTargetCls;
            s.gameLabel = cachedGameLabel;
            s.appRamKb = cachedAppRamKb;
            if (layer != null && layer.equals(fpsFrameLayer)
                    && fpsFrameLast >= 0 && now > fpsFrameAtNs) {
                long delta = frameCount - fpsFrameLast;
                long dt = now - fpsFrameAtNs;
                if (delta > 0 && dt > 200_000_000L && dt <= FPS_STALE_NS) {
                    long raw = Math.round(delta * 1_000_000_000.0 / dt);
                    long cap = fpsCap(refreshNs);
                    int fps = pushFpsRecent(layer, raw, cap);
                    if (fps > 0) {
                        s.fps = fps;
                        s.fpsValid = true;
                        lastFps = fps;
                        lastFpsValid = true;
                        lastFpsAtNs = now;
                        lastFpsPkg = cachedTargetPkg;
                        fpsMisses = 0;
                    }
                }
            } else if (layer != null && !layer.equals(fpsFrameLayer)) {
                fpsFrameLast = -1;
            }
            fpsFrameLayer = layer;
            fpsFrameLast = frameCount;
            fpsFrameAtNs = now;
            cachedLayer = layer;
            return;
        }
        if (!layerFound || times.isEmpty() || newest <= 0) {
            // Keep the cached layer for one retry; only re-resolve after a
            // second consecutive miss. The sticky reading covers the gap.
            fpsMisses++;
            if (fpsMisses >= 2) {
                cachedLayer = null;
                noLayerUntil = now + 400_000_000L;
            }
            return;
        }
        s.targetPkg = cachedTargetPkg;
        s.targetCls = cachedTargetCls;
        s.gameLabel = cachedGameLabel;
        s.appRamKb = cachedAppRamKb;
        long age = now - newest;
        if (age > staleLimit) {
            // A stale layer is often the wrong SurfaceView or a just-created one.
            // Re-resolve after a second miss, but keep the last reading on
            // screen instead of flashing a zero.
            fpsMisses++;
            if (fpsMisses >= 2) {
                cachedLayer = null;
                noLayerUntil = now + 400_000_000L;
            }
            return;
        }
        int count = 0;
        long oldest = newest;
        long from = newest - FPS_WINDOW_NS;
        for (long t : times) {
            if (t >= from) {
                count++;
                if (t < oldest) oldest = t;
            }
        }
        long raw;
        if (count > 1 && newest > oldest) {
            raw = Math.round((count - 1) * 1_000_000_000.0 / (newest - oldest));
        } else {
            raw = count;
        }
        raw = Math.round(raw);
        int fps = pushFpsRecent(layer, raw, fpsCap(refreshNs));
        if (fps <= 0) return;
        s.fps = fps;
        s.fpsValid = true;
        lastFps = fps;
        lastFpsValid = true;
        lastFpsAtNs = now;
        lastFpsPkg = cachedTargetPkg;
        fpsMisses = 0;
    }

    private static boolean isEmulatorTarget(String pkg, String cls) {
        if (pkg == null || cls == null) return false;
        String p = pkg.toLowerCase(Locale.US);
        boolean emulatorPkg = p.contains("winlator") || p.contains("winplay")
                || p.contains("ludashi") || p.contains("amphora");
        return emulatorPkg && cls.contains("XServerDisplayActivity");
    }

    private static String sanitizeGameLabel(String raw) {
        if (raw == null) return "";
        StringBuilder b = new StringBuilder(Math.min(80, raw.length()));
        boolean space = false;
        for (int i = 0; i < raw.length() && b.length() < 80; i++) {
            char ch = raw.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch == '|') ch = ' ';
            if (ch < 0x20 || ch == 0x7f) continue;
            if (Character.isWhitespace(ch)) {
                if (!space && b.length() > 0) b.append(' ');
                space = true;
            } else {
                b.append(ch);
                space = false;
            }
        }
        int end = b.length();
        while (end > 0 && b.charAt(end - 1) == ' ') end--;
        return b.substring(0, end).trim();
    }

    /** Never report more frames than the panel can show (10% headroom). */
    private static long fpsCap(long refreshNs) {
        long cap = refreshNs > 0
                ? Math.round(1_000_000_000.0 / refreshNs * 1.10) : 240L;
        return Math.max(1L, Math.min(240L, cap));
    }

    private int pushFpsRecent(String layer, long raw, long cap) {
        raw = Math.max(0L, Math.min(Math.max(1L, cap), raw));
        if (raw <= 0L) return 0;
        if (fpsRecentLayer == null || !fpsRecentLayer.equals(layer)) {
            fpsRecentLayer = layer;
            fpsRecentCount = 0;
            fpsRecentIndex = 0;
            // Seed the new layer with the last good reading so a one-sample
            // empty window does not flash 1 fps on a layer transition.
            if (lastFpsValid && System.nanoTime() - lastFpsAtNs <= FPS_HOLD_NS) {
                fpsRecent[0] = lastFps;
                fpsRecentCount = 1;
                fpsRecentIndex = 1;
            }
        }
        fpsRecent[fpsRecentIndex] = raw;
        fpsRecentIndex = (fpsRecentIndex + 1) % fpsRecent.length;
        if (fpsRecentCount < fpsRecent.length) fpsRecentCount++;
        long[] sorted = new long[fpsRecentCount];
        System.arraycopy(fpsRecent, 0, sorted, 0, fpsRecentCount);
        java.util.Arrays.sort(sorted);
        return (int) sorted[sorted.length / 2];
    }

    private static long readLong(File f) {
        String s = readText(f);
        if (s == null) return 0;
        try {
            int end = 0;
            while (end < s.length()
                    && (Character.isDigit(s.charAt(end)) || s.charAt(end) == '-')) {
                end++;
            }
            if (end == 0) return 0;
            return Long.parseLong(s.substring(0, end));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int readInt(File f, int fallback) {
        long v = readLong(f);
        return v == 0 && !f.exists() ? fallback : (int) v;
    }

    private static int readPercent(File f) {
        long v = readLong(f);
        return (int) Math.max(0, Math.min(100, v));
    }

    /** Like readPercent, but keeps "no such node" distinct from a real 0%. */
    private static int readPercentValue(File f) {
        String s = readText(f);
        if (s == null || s.trim().isEmpty()) return -1;
        return readPercent(f);
    }

    /** Full read for the latency dump; readText() only samples sysfs-sized files. */
    private static String readAllText(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] data = new byte[64 * 1024];
            int n = in.read(data);
            if (n <= 0) return null;
            return new String(data, 0, n);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readText(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] data = new byte[256];
            int n = in.read(data);
            if (n <= 0) return null;
            return new String(data, 0, n).trim();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
