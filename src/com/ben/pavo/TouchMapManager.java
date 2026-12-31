package com.ben.pavo;

import android.content.Context;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Owns the PServer-launched virtual-touch daemon. The normal controller remapper
 * is stopped while this daemon is active because both helpers need EVIOCGRAB on
 * the physical Odin controller.
 */
final class TouchMapManager {
    private static final String TAG = "AuroraTouchMap";
    private static final String BINARY = "pavo-touchmap";
    private static final String CONFIG = "touchmap.conf";
    private static final String PID = "touchmap.pid";
    private static final String LAUNCHER = "touchmap-launch.sh";
    private static final String LOG = "touchmap.log";
    private static final int CONFIG_VERSION = 2;
    private static final String READY_MARKER = "touchmap-ready";
    private static final String REMAP_MARKER = "pavo-remap";
    private static final int MAX_SHORTCUT_CODES = 16;
    private static final Object LOCK = new Object();
    private static volatile boolean starting;
    private static volatile boolean active;
    private static volatile String lastError = "";

    private TouchMapManager() {
    }

    static File pidFile(Context c) {
        return new File(c.getFilesDir(), PID);
    }

    static String lastError() {
        String error = lastError;
        return error == null ? "" : error;
    }

    private static void setError(String message) {
        String text = message == null ? "" : message;
        lastError = text;
        if (!text.isEmpty()) Log.w(TAG, text);
    }

    static boolean isRunning(Context c) {
        // /proc is hidepid-protected for this app UID, so the pid file is the
        // readiness signal. The helper refreshes it every second, so an old
        // timestamp means the process died without cleaning up.
        if (c == null) return false;
        File file = pidFile(c);
        if (!file.isFile()) return false;
        if (System.currentTimeMillis() - file.lastModified() > 6000L) return false;
        return readPid(c) > 0;
    }

    static boolean isStarting() {
        return starting;
    }

    /** True while Touch Mapper owns the controller; keeps the pass-through daemon away. */
    static boolean isActive() {
        return active;
    }

    /**
     * Starts (or restarts) the helper. Call only from a worker thread; the
     * controller daemon shutdown and PID handshake take a few hundred ms.
     */
    static boolean start(Context context, List<TouchTarget> targets,
                         TouchStick stick, boolean useStick, RightStick right,
                         List<TouchCombo> combos, boolean rightHold,
                         boolean controllerAlreadyStopped) {
        if (context == null || targets == null || combos == null) {
            setError("Touch map data missing");
            return false;
        }
        boolean hasControls = !targets.isEmpty() || useStick || !combos.isEmpty()
                || (right != null && right.mode != RightStick.OFF);
        if (!hasControls) {
            setError("No buttons, joystick or combos to map");
            return false;
        }
        if (!PServer.available()) {
            setError("PServerBinder unavailable");
            return false;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            if (starting) return isRunning(app);
            starting = true;
            boolean success = false;
            try {
                lastError = "";
                if (!stopBlockingLocked(app)) {
                    setError("Previous touch mapper helper could not be stopped");
                    return false;
                }
                // Hand the controller over transactionally: the normal remapper
                // must be fully stopped before our helper grabs the device.
                if (!stopRemapperForHandoff(app)) {
                    setError("Controller remapper did not release the controller");
                    return false;
                }
                active = true;

                File binary = new File(app.getFilesDir(), BINARY);
                if (!extract(app, binary)) {
                    setError("Could not extract touch mapper helper");
                    return false;
                }
                File config = new File(app.getFilesDir(), CONFIG);
                if (!writeConfig(config, targets, stick, useStick, right, combos,
                        rightHold, app)) {
                    setError("Could not write touch mapper config");
                    return false;
                }
                File launcher = writeLauncher(app);
                if (launcher == null) {
                    setError("Could not write touch mapper launcher");
                    return false;
                }
                if (!launchWithRetry(app, launcher)) {
                    setError("PServer rejected touch mapper launcher");
                    return false;
                }
                if (waitForReady(app, 7000L)) {
                    Log.i(TAG, "virtual touch daemon ready");
                    success = true;
                    return true;
                }
                String tail = logTail(app);
                setError("Touch mapper did not become ready"
                        + (tail.isEmpty() ? "" : ": " + tail));
                return false;
            } catch (Throwable t) {
                setError("Touch mapper start failed: " + t.getClass().getSimpleName());
                Log.w(TAG, "start failed", t);
                return false;
            } finally {
                if (!success) {
                    active = false;
                    // Never leave the controller permanently unclaimed if a start
                    // fails after the remapper was stopped.
                    try {
                        stopBlockingLocked(app);
                    } catch (Throwable ignored) {
                    }
                    try {
                        ControllerRemapManager.ensureInputDaemon(app);
                    } catch (Throwable t) {
                        Log.w(TAG, "could not restore input daemon", t);
                    }
                }
                starting = false;
            }
        }
    }

    static void stop(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            active = false;
            stopBlockingLocked(app);
        }
    }

    private static boolean launchWithRetry(Context app, File launcher) {
        String cmd = "sh " + shellQuote(launcher.getAbsolutePath());
        for (int attempt = 0; attempt < 2; attempt++) {
            if (PServer.available() && PServer.run(cmd)) return true;
            if (attempt == 0) sleepQuietly(150L);
        }
        return false;
    }

    private static boolean waitForReady(Context app, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        long pidSeenAt = 0L;
        while (System.currentTimeMillis() < end) {
            if (isRunning(app)) {
                if (pidSeenAt == 0L) pidSeenAt = System.currentTimeMillis();
                String log = readLog(app);
                if (log == null) return true;
                if (log.contains(READY_MARKER)) return true;
                if (System.currentTimeMillis() - pidSeenAt > 900L) return true;
            }
            sleepQuietly(80L);
        }
        return false;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean stopBlockingLocked(Context app) {
        File pid = pidFile(app);
        int pidValue = readPid(app);
        if (!PServer.available()) {
            // Without a privileged transport we cannot confirm the process is
            // dead, so do not remove the pid file here.
            if (!pid.exists() && pidValue <= 0) return true;
            return !isRunning(app);
        }
        boolean confirmed = killMarker(app, BINARY, 2200L);
        if (confirmed) {
            // Only remove the pid file after the marker process was confirmed gone.
            if (pid.exists() && !pid.delete()) {
                Log.w(TAG, "could not delete " + pid.getName());
            }
            return true;
        }
        Log.w(TAG, "touch mapper helper did not stop");
        return false;
    }

    private static boolean stopRemapperForHandoff(Context app) {
        if (ControllerRemapManager.isRunning(app)) {
            ControllerRemapManager.stop(app);
            long end = SystemClock.uptimeMillis() + 1600L;
            while (SystemClock.uptimeMillis() < end) {
                if (!ControllerRemapManager.isRunning(app)) break;
                sleepQuietly(70L);
            }
        }
        if (ControllerRemapManager.isRunning(app) || PServer.available()) {
            if (!killMarker(app, REMAP_MARKER, 1800L)) {
                return !ControllerRemapManager.isRunning(app);
            }
        }
        return !ControllerRemapManager.isRunning(app);
    }

    /**
     * Verified process termination by scanning /proc as root and confirming the
     * marker is gone. Returns false when the transport failed or a process
     * survived SIGKILL.
     */
    private static boolean killMarker(Context app, String marker, long timeoutMs) {
        if (!PServer.available()) return false;
        if (marker == null || !marker.matches("[A-Za-z0-9._-]+")) return false;
        String cmd = "m=" + marker + "\n"
                + "list() { for d in /proc/[0-9]*; do [ -r \"$d/cmdline\" ] || continue; "
                + "p=${d#/proc/}; if grep -aq \"$m\" \"$d/cmdline\" 2>/dev/null; "
                + "then echo \"$p\"; fi; done; }\n"
                + "plist=$(list)\n"
                + "if [ -n \"$plist\" ]; then\n"
                + "  for p in $plist; do kill -TERM \"$p\" 2>/dev/null; done\n"
                + "  i=0\n"
                + "  while [ $i -lt 12 ]; do plist=$(list); [ -z \"$plist\" ] && break; "
                + "sleep 0.05; i=$((i+1)); done\n"
                + "  plist=$(list)\n"
                + "  if [ -n \"$plist\" ]; then for p in $plist; do kill -KILL \"$p\" 2>/dev/null; done; "
                + "sleep 0.1; fi\n"
                + "fi\n"
                + "if [ -n \"$(list)\" ]; then echo alive; else echo dead; fi\n";
        String out = PServer.exec(cmd, timeoutMs);
        if (out == null) return false;
        String trimmed = out.trim();
        return trimmed.endsWith("dead");
    }

    private static boolean writeConfig(File file, List<TouchTarget> targets,
                                       TouchStick stick, boolean useStick, RightStick right,
                                       List<TouchCombo> combos, boolean rightHold,
                                       Context context) {
        StringBuilder b = new StringBuilder();
        Prefs prefs = new Prefs(context);
        b.append("version ").append(CONFIG_VERSION).append('\n');
        int[] screen = screenInfo(context);
        b.append("screen ").append(screen[0]).append(' ').append(screen[1])
                .append(' ').append(screen[2]).append('\n');

        List<Integer> shortcuts = new ArrayList<>();
        addShortcut(shortcuts, prefs.perfControllerRaw());
        addShortcut(shortcuts, prefs.drawerControllerRaw());
        addShortcut(shortcuts, prefs.perfLogControllerRaw());
        addShortcut(shortcuts, prefs.quickControllerRaw());
        if (prefs.recentsOverlayEnabled()) {
            addShortcut(shortcuts, prefs.recentsLongRaw());
            addShortcut(shortcuts, prefs.recentsShortRaw());
        }
        for (int code : shortcuts) {
            b.append("shortcut ").append(code).append('\n');
        }

        for (TouchTarget t : targets) {
            if (t == null || t.code <= 0) continue;
            if (useStick && (t.code == TouchTarget.DPAD_UP
                    || t.code == TouchTarget.DPAD_DOWN
                    || t.code == TouchTarget.DPAD_LEFT
                    || t.code == TouchTarget.DPAD_RIGHT)) {
                continue;
            }
            if (t.code == TouchTarget.R3_STICK) {
                b.append("r3stick ")
                        .append(fmt(t.x)).append(' ')
                        .append(fmt(t.y)).append(' ')
                        .append(fmt(TouchStick.clampRadius(t.radius))).append('\n');
                continue;
            }
            b.append("map ").append(t.code).append(' ')
                    .append(fmt(t.x)).append(' ')
                    .append(fmt(t.y)).append('\n');
        }
        int comboCount = 0;
        for (TouchCombo c : combos) {
            if (c == null || comboCount >= TouchCombo.MAX_COUNT) continue;
            if (!TouchCombo.isValidPair(c.modifier, c.button)) continue;
            b.append("combo ").append(c.modifier).append(' ').append(c.button).append(' ')
                    .append(fmt(c.x)).append(' ')
                    .append(fmt(c.y)).append(' ')
                    .append(fmt(TouchCombo.clampRadius(c.radius))).append('\n');
            comboCount++;
        }
        if (useStick) {
            TouchStick s = stick == null ? TouchStick.defaults() : stick;
            b.append("stick 0 1 ")
                    .append(fmt(s.x)).append(' ')
                    .append(fmt(s.y)).append(' ')
                    .append(fmt(TouchStick.clampRadius(s.radius))).append('\n');
        }
        if (right != null && right.mode != RightStick.OFF) {
            TouchStick z = right.zone;
            // ABS_Z / ABS_RZ are the Odin's right-stick axes.
            b.append("rstick ").append(right.mode).append(" 2 5 ")
                    .append(fmt(z.x)).append(' ')
                    .append(fmt(z.y)).append(' ')
                    .append(fmt(TouchStick.clampRadius(z.radius))).append('\n');
        }
        if (rightHold) {
            b.append("rhold ").append(TouchTarget.R3).append('\n');
        }
        return writeTextAtomic(file, b.toString());
    }

    private static void addShortcut(List<Integer> out, String label) {
        if (out.size() >= MAX_SHORTCUT_CODES) return;
        int code = RootlessUinput.rawForLabel(label);
        if (code > 0 && !out.contains(code)) out.add(code);
    }

    private static String fmt(float value) {
        if (!Float.isFinite(value)) value = 0.5f;
        return String.format(java.util.Locale.US, "%.5f", value);
    }

    private static int[] screenInfo(Context context) {
        int width = 0;
        int height = 0;
        int rotation = 90;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(
                    Context.WINDOW_SERVICE);
            Display display = wm == null ? null : wm.getDefaultDisplay();
            if (display != null) {
                DisplayMetrics dm = new DisplayMetrics();
                display.getRealMetrics(dm);
                width = dm.widthPixels;
                height = dm.heightPixels;
                int r = display.getRotation() & 3;
                boolean naturalLandscape;
                try {
                    Display.Mode mode = display.getMode();
                    naturalLandscape = mode != null
                            ? mode.getPhysicalWidth() > mode.getPhysicalHeight()
                            : (r == 0 && width > height);
                } catch (Throwable ignored) {
                    naturalLandscape = r == 0 && width > height;
                }
                // The touch controller reports a portrait raw frame on the
                // Odin's natural-landscape panel. Its existing landscape
                // mapping is R90; each display rotation step subtracts 90.
                if (naturalLandscape) {
                    rotation = (90 - r * 90 + 360) % 360;
                } else {
                    rotation = (360 - r * 90) % 360;
                }
            }
        } catch (Throwable ignored) {
        }
        if (width <= 0 || height <= 0) {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            width = Math.max(1, dm.widthPixels);
            height = Math.max(1, dm.heightPixels);
            rotation = 90;
        }
        return new int[]{width, height, rotation};
    }

    private static boolean writeTextAtomic(File file, String text) {
        File tmp = new File(file.getParentFile(), file.getName() + ".new");
        try {
            if (tmp.exists()) tmp.delete();
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            tmp.setReadable(true, false);
            if (tmp.renameTo(file)) return true;
            if (file.exists() && file.delete() && tmp.renameTo(file)) return true;
            tmp.delete();
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "could not write " + file.getName(), t);
            tmp.delete();
            return false;
        }
    }

    private static File writeLauncher(Context app) {
        File launcher = new File(app.getFilesDir(), LAUNCHER);
        String dir = app.getFilesDir().getAbsolutePath();
        StringBuilder s = new StringBuilder();
        s.append("#!/system/bin/sh\n");
        s.append("umask 022\n");
        s.append("cd ").append(shellQuote(dir)).append(" || exit 1\n");
        s.append("nohup setsid ./").append(BINARY)
                .append(" --config ").append(shellQuote("./" + CONFIG))
                .append(" --pid ").append(shellQuote("./" + PID))
                .append(" --client ").append(android.os.Process.myPid())
                .append(" --uid ").append(android.os.Process.myUid())
                .append(" >").append(shellQuote("./" + LOG))
                .append(" 2>&1 </dev/null &\n");
        if (!writeTextAtomic(launcher, s.toString())) return null;
        launcher.setExecutable(true, false);
        launcher.setReadable(true, false);
        return launcher;
    }

    private static boolean extract(Context app, File out) {
        File tmp = new File(out.getParentFile(), out.getName() + ".new");
        try {
            if (tmp.exists()) tmp.delete();
            long total = 0;
            byte[] head = new byte[4];
            int headLen = 0;
            try (InputStream in = app.getAssets().open(BINARY);
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    if (headLen < head.length) {
                        int copy = Math.min(n, head.length - headLen);
                        System.arraycopy(buffer, 0, head, headLen, copy);
                        headLen += copy;
                    }
                    fos.write(buffer, 0, n);
                    total += n;
                }
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {
                }
            }
            if (total <= 0 || headLen < 4 || head[0] != 0x7f
                    || head[1] != 'E' || head[2] != 'L' || head[3] != 'F') {
                tmp.delete();
                setError("Touch mapper helper asset is invalid");
                return false;
            }
            tmp.setReadable(true, false);
            tmp.setExecutable(true, false);
            if (tmp.renameTo(out)) return true;
            if (out.exists() && !out.delete()) {
                tmp.delete();
                setError("Could not replace running touch mapper helper");
                return false;
            }
            if (tmp.renameTo(out)) return true;
            tmp.delete();
            setError("Could not install touch mapper helper");
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "could not extract helper", t);
            tmp.delete();
            setError("Could not extract touch mapper helper");
            return false;
        }
    }

    private static String readLog(Context app) {
        File file = new File(app.getFilesDir(), LOG);
        if (!file.isFile() || !file.canRead()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            int size = (int) Math.min(64 * 1024L, file.length());
            byte[] data = new byte[Math.max(0, size)];
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(data, 0, off, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String logTail(Context app) {
        String log = readLog(app);
        if (log == null || log.isEmpty()) return "";
        String[] lines = log.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.isEmpty()) {
                return line.length() > 160 ? line.substring(0, 160) : line;
            }
        }
        return "";
    }

    private static int readPid(Context c) {
        File file = new File(c.getFilesDir(), PID);
        if (!file.isFile()) return -1;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.FileReader(file))) {
            String line = r.readLine();
            if (line == null) return -1;
            int pid = Integer.parseInt(line.trim());
            return pid > 0 ? pid : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
