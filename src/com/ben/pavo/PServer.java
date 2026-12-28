package com.ben.pavo;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * AYN/Retroid firmware exposes a privileged PServerBinder service. It accepts a
 * short shell command and runs it as root in the pservice context. ClusterTune
 * and PULSE use this service to tune protected sysfs nodes without Magisk or a
 * user-granted root shell.
 */
final class PServer {

    private static final String WP_SOCKET = "/dev/socket/wpserver";
    private static final int WP_MAGIC = 0x57505331;
    private static final int WP_CMD_RUN = 1;
    private static final int WP_CMD_SELINUX_GET = 2;
    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/su/bin/su",
            "/sbin/su", "/debug_ramdisk/su"
    };
    private static IBinder binder;
    private static boolean wpserver;
    private static boolean root;
    private static String rootSu;
    private static Process rootShell;
    private static java.io.OutputStream rootShellIn;
    private static long rootShellRetryAt;
    private static final Object ROOT_LOCK = new Object();
    private static boolean checked;
    private static long checkedAt;
    /** A failed lookup must not disable every later write for the whole process. */
    private static final long RETRY_MS = 5000L;

    private PServer() {}

    static boolean available() {
        synchronized (PServer.class) {
            if (binder != null && binder.isBinderAlive()) return true;
            if (wpserver) return true;
            if (root) return true;
            binder = null;
            long now = SystemClock.uptimeMillis();
            if (checked && now - checkedAt < RETRY_MS) return false;
            checked = true;
            checkedAt = now;
            try {
                Class<?> manager = Class.forName("android.os.ServiceManager");
                Method getService = manager.getDeclaredMethod("getService", String.class);
                getService.setAccessible(true);
                binder = (IBinder) getService.invoke(null, "PServerBinder");
            } catch (Throwable ignored) {
                binder = null;
            }
            if (binder != null && binder.isBinderAlive()) return true;
            binder = null;
            // Winplay OS uses the wpserver Unix-socket daemon instead of PServerBinder.
            wpserver = wpRequest(WP_CMD_SELINUX_GET, "", 1500L) != null;
            if (wpserver) return true;
            // Rooted LineageOS/KernelSU/Magisk: keep PServer when present and
            // use a root shell only when neither PServer transport is available.
            root = rootExecutable();
            return root;
        }
    }

    /** Root fallback for devices without PServerBinder or wpserver (KernelSU/Magisk). */
    private static boolean rootExecutable() {
        if (rootSu == null) {
            for (String path : SU_PATHS) {
                try {
                    File f = new File(path);
                    if (f.isFile() && f.canExecute()) {
                        rootSu = path;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (rootSu == null) return false;
        // A su binary can exist on a device where root is denied. Only treat
        // root as available when a bounded probe actually returns uid 0.
        return probeRootSu(rootSu);
    }

    private static boolean probeRootSu(String su) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(su, "-c", "id -u");
            pb.redirectErrorStream(true);
            process = pb.start();
            final InputStream in = process.getInputStream();
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[256];
                    try {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (out.size() < 4096) out.write(buf, 0, n);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "PavoSuProbe");
            reader.setDaemon(true);
            reader.start();
            boolean finished;
            try {
                finished = process.waitFor(2500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                finished = false;
            }
            if (!finished) {
                try {
                    process.destroy();
                    if (!process.waitFor(300L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (Throwable ignored) {
                }
                return false;
            }
            try {
                reader.join(300L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (process.exitValue() != 0) return false;
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if ("0".equals(line.trim())) return true;
            }
            return false;
        } catch (Throwable ignored) {
            if (process != null) {
                try { process.destroyForcibly(); } catch (Throwable ignored2) {}
            }
            return false;
        }
    }

    static boolean isRootFallback() {
        synchronized (PServer.class) {
            return root && (binder == null || !binder.isBinderAlive()) && !wpserver;
        }
    }

    /** Runs fire-and-forget commands through PServerBinder or the wpserver root daemon. */
    static boolean run(String command) {
        if (command == null || command.isEmpty()) return false;
        if (!available()) return false;
        IBinder b = binder;
        if (b != null && b.isBinderAlive()) {
            try {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeStringArray(new String[]{command, "0"});
                    return b.transact(0, data, reply, 0);
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            } catch (Throwable t) {
                synchronized (PServer.class) {
                    if (binder != null && !binder.isBinderAlive()) {
                        binder = null;
                        checked = false;
                    }
                }
                if (binder != null) return false;
                // The binder died mid-call: probe the remaining transports
                // (wpserver, then root) instead of dropping the command.
                if (available()) return run(command);
            }
        }
        if (wpserver) {
            String result = wpRequest(WP_CMD_RUN, command, 15000L);
            if (result != null) return true;
            synchronized (PServer.class) {
                wpserver = false;
                checked = false;
            }
        }
        if (root) return rootRun(command);
        return false;
    }

    private static boolean rootRun(String command) {
        // Subshell: each command starts clean (no leaked cwd/vars) and a stray
        // `exit` cannot kill the persistent root shell.
        return rootWrite("( " + command + "\n)");
    }

    /** Sends one command line to the persistent root shell. Caller holds no lock. */
    private static boolean rootWrite(String line) {
        synchronized (ROOT_LOCK) {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (!ensureRootShellLocked()) return false;
                try {
                    rootShellIn.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    rootShellIn.flush();
                    return true;
                } catch (Throwable t) {
                    closeRootShellLocked();
                }
            }
        }
        return false;
    }

    private static boolean ensureRootShellLocked() {
        if (rootShell != null && rootShell.isAlive() && rootShellIn != null) return true;
        closeRootShellLocked();
        long now = SystemClock.uptimeMillis();
        if (now < rootShellRetryAt) return false;
        try {
            ProcessBuilder pb = new ProcessBuilder(rootSu);
            pb.redirectErrorStream(true);
            final Process process = pb.start();
            final java.io.InputStream drain = process.getInputStream();
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] buf = new byte[4096];
                    try {
                        while (drain.read(buf) >= 0) {
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "PavoRootShellDrain");
            reader.setDaemon(true);
            reader.start();
            rootShell = process;
            rootShellIn = new BufferedOutputStream(process.getOutputStream());
            // Explicit PATH: KernelSU/Magisk su can start with a minimal env.
            rootShellIn.write(("export PATH=/system/bin:/system/xbin:/system_ext/bin:"
                    + "/vendor/bin:/product/bin:/sbin:/su/bin:/debug_ramdisk:$PATH\n")
                    .getBytes(StandardCharsets.UTF_8));
            rootShellIn.flush();
            return true;
        } catch (Throwable t) {
            closeRootShellLocked();
            rootShellRetryAt = now + 5000L;
            return false;
        }
    }

    private static void closeRootShellLocked() {
        try {
            if (rootShellIn != null) rootShellIn.close();
        } catch (Throwable ignored) {
        }
        try {
            if (rootShell != null) rootShell.destroy();
        } catch (Throwable ignored) {
        }
        rootShellIn = null;
        rootShell = null;
    }

    private static String rootExec(String command, long timeoutMs) {
        Context context = appContext();
        if (context == null) return "";
        File cache = context.getCacheDir();
        if (cache == null) return "";
        File script = null;
        File out = null;
        File rc = null;
        try {
            // Fresh private temp files per call: no predictable root-executed
            // cache path and concurrent exec calls cannot collide.
            script = File.createTempFile("pavo-root-", ".sh", cache);
            out = File.createTempFile("pavo-root-", ".out", cache);
            rc = File.createTempFile("pavo-root-", ".rc", cache);
            hardenPrivate(script);
            hardenPrivate(out);
            hardenPrivate(rc);
            write(script, "#!/system/bin/sh\n" + command + "\n");
            String line = "sh " + shellQuote(script.getAbsolutePath())
                    + " > " + shellQuote(out.getAbsolutePath())
                    + " 2>&1; echo $? > " + shellQuote(rc.getAbsolutePath());
            if (!rootWrite(line)) return "";
            long wait = Math.max(1500L,
                    Math.min(300000L, timeoutMs <= 0 ? 900L : timeoutMs + 1000L));
            long deadline = SystemClock.uptimeMillis() + wait;
            while (SystemClock.uptimeMillis() < deadline) {
                if (rc.length() > 0) break;
                try {
                    Thread.sleep(15L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return read(out);
        } catch (Throwable t) {
            return "";
        } finally {
            if (script != null) script.delete();
            if (out != null) out.delete();
            if (rc != null) rc.delete();
        }
    }

    private static void hardenPrivate(File file) {
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setExecutable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** Sends one framed request to the Winplay OS wpserver daemon. Null on transport failure. */
    private static String wpRequest(int cmd, String payload, long timeoutMs) {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(WP_SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
            int t = (int) Math.max(100L, Math.min(60000L, timeoutMs));
            socket.setSoTimeout(t + 2000);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            out.writeInt(WP_MAGIC);
            out.writeInt(cmd);
            out.writeInt(t);
            out.writeInt(bytes.length);
            out.write(bytes);
            out.flush();
            int magic = in.readInt();
            int status = in.readInt();
            int length = in.readInt();
            if (magic != WP_MAGIC || length < 0 || length > MAX_OUTPUT) return null;
            byte[] response = new byte[length];
            in.readFully(response);
            return new String(response, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Runs a command through PServer and returns its output. PService is
     * fire-and-forget, so the command is written to a script in the app cache
     * and its output is picked up from a sibling file. Call from a worker
     * thread; this waits for the command to finish.
     */
    static String exec(String command) {
        return exec(command, 900L);
    }

    static String exec(String command, long timeoutMs) {
        if (command == null || command.isEmpty() || !available()) return "";
        IBinder b = binder;
        if (b == null || !b.isBinderAlive()) {
            if (wpserver) {
                String out = wpRequest(WP_CMD_RUN, command, timeoutMs);
                if (out != null) return out;
                synchronized (PServer.class) {
                    wpserver = false;
                    checked = false;
                }
            }
            if (root) return rootExec(command, timeoutMs);
            if (available()) return exec(command, timeoutMs);
            return "";
        }
        Context context = appContext();
        if (context == null) return "";
        File cache = context.getCacheDir();
        if (cache == null) return "";
        File script = null;
        File out = null;
        File rc = null;
        try {
            String tag = "p" + Long.toHexString(
                    EXEC_SEQ.incrementAndGet() & 0xffffffffL);
            script = new File(cache, tag + ".sh");
            if (!script.createNewFile()) return "";
            out = new File(cache, tag + ".out");
            rc = new File(cache, tag + ".rc");
            if (!out.createNewFile() || !rc.createNewFile()) return "";
            script.setReadable(false, false);
            script.setWritable(false, false);
            script.setReadable(true, true);
            script.setWritable(true, true);
            write(script, "#!/system/bin/sh\n" + command + "\n");
            String line = "cd " + cache.getAbsolutePath()
                    + "; sh " + script.getName() + " > " + out.getName()
                    + " 2>&1; echo $? > " + rc.getName();
            if (line.length() > 250 || !run(line)) return "";
            long deadline = SystemClock.uptimeMillis() + timeoutMs;
            while (SystemClock.uptimeMillis() < deadline) {
                if (rc.length() > 0) break;
                Thread.sleep(15L);
            }
            return read(out);
        } catch (Throwable t) {
            return "";
        } finally {
            if (script != null) script.delete();
            if (out != null) out.delete();
            if (rc != null) rc.delete();
        }
    }

    /**
     * Kills a PID only when its /proc cmdline still contains the expected
     * binary name. A stale PID file after a crash or reboot can otherwise
     * point at an unrelated process that reused the number.
     */
    static boolean killVerified(int pid, String marker, boolean force) {
        if (pid <= 0 || marker == null || !marker.matches("[A-Za-z0-9._-]+")) {
            return false;
        }
        String signal = force ? "-KILL" : "-TERM";
        return run("p=" + pid + "; grep -q " + marker
                + " /proc/$p/cmdline 2>/dev/null && kill " + signal + " $p");
    }

    private static final java.util.concurrent.atomic.AtomicLong EXEC_SEQ =
            new java.util.concurrent.atomic.AtomicLong(
                    new java.util.Random().nextInt(0x10000) + 1);
    private static final int MAX_OUTPUT = 256 * 1024;

    private static Context appContext() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Method current = thread.getMethod("currentApplication");
            return (Context) current.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void write(File file, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    private static String read(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[8192];
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(data)) > 0) {
                int room = MAX_OUTPUT - buffer.size();
                if (room <= 0) break;
                buffer.write(data, 0, Math.min(n, room));
            }
            return new String(buffer.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    static void reset() {
        synchronized (PServer.class) {
            binder = null;
            wpserver = false;
            root = false;
            rootSu = null;
            checked = false;
        }
        synchronized (ROOT_LOCK) {
            closeRootShellLocked();
            rootShellRetryAt = 0L;
        }
    }
}
