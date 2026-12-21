package com.ben.pavo;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;

/**
 * AYN/Retroid firmware exposes a privileged PServerBinder service. It accepts a
 * short shell command and runs it as root in the pservice context. ClusterTune
 * and PULSE use this service to tune protected sysfs nodes without Magisk or a
 * user-granted root shell.
 */
final class PServer {

    private static IBinder binder;
    private static boolean checked;
    private static long checkedAt;
    /** A failed lookup must not disable every later write for the whole process. */
    private static final long RETRY_MS = 5000L;

    private PServer() {}

    static boolean available() {
        synchronized (PServer.class) {
            if (binder != null && binder.isBinderAlive()) return true;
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
            return binder != null && binder.isBinderAlive();
        }
    }

    /** Fire-and-forget. PServer truncates commands beyond roughly 255 bytes. */
    static boolean run(String command) {
        if (command == null || command.isEmpty()) return false;
        if (!available()) return false;
        try {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeStringArray(new String[]{command, "0"});
                return binder.transact(0, data, reply, 0);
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
            return false;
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
            checked = false;
        }
    }
}
