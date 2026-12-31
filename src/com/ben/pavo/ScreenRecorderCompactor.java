package com.ben.pavo;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Post-processes a finished screen recording with a lighter, power-frugal
 * compaction pass: libx264 (veryfast, CRF 23, yuv420p, 4 threads), AAC stream
 * copy and faststart. The compacted file replaces the raw recording only when
 * it is meaningfully smaller; otherwise the original is kept.
 */
final class ScreenRecorderCompactor {
    interface Listener {
        void onProgress(int percent);
    }

    private static final String TAG = "PavoRecorderCompactor";
    private static final String BINARY = "libpavo_ffmpeg.so";
    private static final String TEMP_PREFIX = ".pavo-compact-";
    private static final String TEMP_SUFFIX = ".tmp";
    private static final String PRESET = "veryfast";
    private static final int CRF = 23;
    private static final int THREADS = 4;
    private static final long IDLE_TIMEOUT_MS = 45_000L;
    private static final long MIN_TIMEOUT_MS = 60_000L;
    private static final long MAX_TIMEOUT_MS = 10 * 60_000L;
    private static final double MIN_SAVING_RATIO = 0.97;

    private static final AtomicReference<Process> ACTIVE = new AtomicReference<>();
    private static final AtomicBoolean CANCELLED = new AtomicBoolean(false);
    private static volatile String lastOutcome = "skipped";

    private ScreenRecorderCompactor() {}

    static void resetCancel() {
        CANCELLED.set(false);
        lastOutcome = "skipped";
    }

    static boolean isCancelled() {
        return CANCELLED.get();
    }

    static String lastOutcome() {
        return lastOutcome;
    }

    static void cancelActive() {
        CANCELLED.set(true);
        Process process = ACTIVE.getAndSet(null);
        if (process != null) {
            try { process.destroyForcibly(); } catch (Throwable ignored) {}
        }
    }

    static File compact(Context context, File input, Listener listener) {
        lastOutcome = "skipped";
        if (context == null || input == null || !input.isFile() || input.length() <= 0L) {
            return input;
        }
        if (CANCELLED.get()) {
            lastOutcome = "cancelled";
            return input;
        }
        File binary = ffmpegBinary(context);
        if (binary == null) {
            Log.w(TAG, "ffmpeg binary unavailable; keeping original recording");
            lastOutcome = "unavailable";
            return input;
        }
        File dir = input.getParentFile();
        if (dir == null) return input;
        cleanupStaleTemps(dir);
        File tmp = null;
        Process process = null;
        Thread watchdog = null;
        final AtomicBoolean done = new AtomicBoolean(false);
        try {
            tmp = File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, dir);
            long durationMs = durationMs(input);
            final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
            final long maxMs = durationMs > 0L
                    ? Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, durationMs * 3L))
                    : MAX_TIMEOUT_MS;
            List<String> cmd = new ArrayList<>();
            cmd.add(binary.getAbsolutePath());
            cmd.add("-y");
            cmd.add("-hide_banner");
            cmd.add("-loglevel");
            cmd.add("error");
            cmd.add("-nostdin");
            cmd.add("-progress");
            cmd.add("pipe:1");
            cmd.add("-nostats");
            cmd.add("-i");
            cmd.add(input.getAbsolutePath());
            cmd.add("-map");
            cmd.add("0:v:0");
            cmd.add("-map");
            cmd.add("0:a?");
            cmd.add("-c:v");
            cmd.add("libx264");
            cmd.add("-pix_fmt");
            cmd.add("yuv420p");
            cmd.add("-preset");
            cmd.add(PRESET);
            cmd.add("-crf");
            cmd.add(String.valueOf(CRF));
            cmd.add("-threads");
            cmd.add(String.valueOf(THREADS));
            cmd.add("-c:a");
            cmd.add("copy");
            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add("-f");
            cmd.add("mp4");
            cmd.add(tmp.getAbsolutePath());

            ProcessBuilder builder = new ProcessBuilder(cmd);
            final Process p = builder.start();
            process = p;
            ACTIVE.set(p);
            final StringBuilder err = new StringBuilder();
            final Thread errThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                            p.getErrorStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (err.length() < 4096) err.append(line).append('\n');
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "pavo-compact-err");
            errThread.start();

            final long startMs = System.currentTimeMillis();
            final AtomicBoolean timedOut = new AtomicBoolean(false);
            watchdog = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!done.get() && p.isAlive()) {
                        try { Thread.sleep(1000L); } catch (InterruptedException ignored) {
                            return;
                        }
                        long now = System.currentTimeMillis();
                        if (CANCELLED.get() || now - startMs > maxMs
                                || now - lastActivity.get() > IDLE_TIMEOUT_MS) {
                            timedOut.set(true);
                            try { p.destroyForcibly(); } catch (Throwable ignored) {}
                            return;
                        }
                    }
                }
            }, "pavo-compact-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();

            int lastPercent = -1;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastActivity.set(System.currentTimeMillis());
                    if (line.startsWith("out_time_us=")) {
                        String value = line.substring("out_time_us=".length()).trim();
                        try {
                            long us = Long.parseLong(value);
                            if (durationMs > 0L && listener != null) {
                                int percent = (int) Math.max(0L, Math.min(100L,
                                        Math.round(us / 1000.0 * 100.0 / durationMs)));
                                if (percent != lastPercent) {
                                    lastPercent = percent;
                                    listener.onProgress(percent);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    } else if (line.startsWith("progress=end")) {
                        if (listener != null && lastPercent != 100) {
                            lastPercent = 100;
                            listener.onProgress(100);
                        }
                    }
                }
            }
            int code = p.waitFor();
            done.set(true);
            errThread.join(2000L);
            if (watchdog != null) watchdog.interrupt();
            ACTIVE.compareAndSet(p, null);
            if (CANCELLED.get()) {
                lastOutcome = "cancelled";
                Log.i(TAG, "Compaction cancelled; keeping original recording");
            } else if (timedOut.get()) {
                lastOutcome = "timed_out";
                Log.w(TAG, "Compaction timed out; keeping original recording");
            } else if (code == 0 && tmp.isFile() && tmp.length() > 0L) {
                boolean smaller = tmp.length() < input.length() * MIN_SAVING_RATIO;
                if (!smaller) {
                    lastOutcome = "kept_original";
                    Log.i(TAG, "Compacted file not smaller; keeping original recording");
                } else {
                    try {
                        Files.move(tmp.toPath(), input.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } catch (Throwable atomicFailed) {
                        Files.move(tmp.toPath(), input.toPath(),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                    tmp = null;
                    lastOutcome = "compacted";
                    Log.i(TAG, "Compacted recording to " + input.length() + " bytes");
                    return input;
                }
            } else {
                lastOutcome = "failed";
                Log.w(TAG, "ffmpeg failed (" + code + (timedOut.get() ? ", timeout" : "")
                        + "): " + err.toString().trim());
            }
        } catch (Throwable t) {
            lastOutcome = "failed";
            Log.w(TAG, "Could not compact recording", t);
        } finally {
            if (watchdog != null) watchdog.interrupt();
            if (process != null) {
                try { process.destroyForcibly(); } catch (Throwable ignored) {}
                try { process.waitFor(2, TimeUnit.SECONDS); } catch (Throwable ignored) {}
                ACTIVE.compareAndSet(process, null);
            }
            if (tmp != null && tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
        return input;
    }

    private static void cleanupStaleTemps(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File file : files) {
                String name = file.getName();
                if (name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)) {
                    try { file.delete(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private static File ffmpegBinary(Context context) {
        String dir = null;
        try {
            dir = context.getApplicationInfo().nativeLibraryDir;
        } catch (Throwable ignored) {
        }
        if (dir != null && !dir.isEmpty()) {
            File file = new File(dir, BINARY);
            if (file.isFile() && file.canExecute()) return file;
        }
        return null;
    }

    private static long durationMs(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String value = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (value != null) return Math.max(0L, Long.parseLong(value.trim()));
        } catch (Throwable ignored) {
        } finally {
            try { retriever.release(); } catch (Throwable ignored) {
            }
        }
        return 0L;
    }
}
