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

/**
 * Post-processes a finished screen recording with Omacut's encoder settings:
 * libx264, veryfast, CRF 18, yuv420p, AAC stream copy and faststart. The
 * compacted file replaces the raw hardware-encoded recording. If anything
 * fails the original recording is left untouched.
 */
final class ScreenRecorderCompactor {
    interface Listener {
        void onProgress(int percent);
    }

    private static final String TAG = "PavoRecorderCompactor";
    private static final String BINARY = "libpavo_ffmpeg.so";

    private ScreenRecorderCompactor() {}

    static File compact(Context context, File input, Listener listener) {
        if (context == null || input == null || !input.isFile() || input.length() <= 0L) {
            return input;
        }
        File binary = ffmpegBinary(context);
        if (binary == null) {
            Log.w(TAG, "ffmpeg binary unavailable; keeping original recording");
            return input;
        }
        File tmp = null;
        Process process = null;
        try {
            File dir = input.getParentFile();
            tmp = File.createTempFile("pavo-compact-", ".mp4", dir);
            long durationMs = durationMs(input);
            List<String> cmd = new ArrayList<>();
            cmd.add(binary.getAbsolutePath());
            cmd.add("-y");
            cmd.add("-hide_banner");
            cmd.add("-loglevel");
            cmd.add("error");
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
            cmd.add("veryfast");
            cmd.add("-crf");
            cmd.add("18");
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

            int lastPercent = -1;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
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
            errThread.join(2000L);
            if (code == 0 && tmp.isFile() && tmp.length() > 0L) {
                try {
                    Files.move(tmp.toPath(), input.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (Throwable atomicFailed) {
                    Files.move(tmp.toPath(), input.toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                tmp = null;
                Log.i(TAG, "Compacted recording to " + input.length() + " bytes");
                return input;
            }
            Log.w(TAG, "ffmpeg failed (" + code + "): " + err.toString().trim());
        } catch (Throwable t) {
            Log.w(TAG, "Could not compact recording", t);
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Throwable ignored) {
                }
            }
            if (tmp != null && tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {
                }
            }
        }
        return input;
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
