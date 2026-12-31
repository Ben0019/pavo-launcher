package com.ben.pavo;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * MediaProjection -> MediaCodec -> muxer pipeline.  Video and audio are encoded
 * independently and joined by the sink; this keeps internal audio capture
 * possible without MediaRecorder's microphone-only audio source.
 */
final class ScreenRecorderEngine {
    interface Listener {
        void onInfo(String message);
        void onError(String message);
    }

    private static final String TAG = "AuroraRecorder";
    private static final int SAMPLE_RATE = 48000;
    // 10 ms chunks keep the capture path responsive without over-fragmenting
    // the encoder input queue.
    private static final int AUDIO_CHUNK_FRAMES = 480;
    private static final int AUDIO_READ_FRAMES = 960;
    private static final int AUDIO_RING_FRAMES = SAMPLE_RATE;
    private static final long VIDEO_WAIT_US = 10_000L;
    private static final long PREFILL_NS = 60_000_000L;

    private final Context context;
    private final ScreenRecorderConfig config;
    private final MediaProjection projection;
    private final Listener listener;

    private MediaCodec videoCodec;
    private Surface videoSurface;
    private volatile VirtualDisplay virtualDisplay;
    private MediaCodec audioCodec;
    private AudioRecord deviceRecord;
    private AudioRecord micRecord;
    private Thread videoThread;
    private Thread audioThread;
    private Sink sink;
    private File output;

    private volatile boolean running;
    private volatile boolean stopRequested;
    private volatile Throwable failure;
    private volatile boolean audioEnabled;
    private volatile boolean failureReported;
    private volatile boolean paused;
    private volatile boolean deviceAudioOn;
    private volatile boolean micAudioOn;
    private boolean stopped;
    private Exception stopError;
    private long sessionEpochNs;
    private long videoStartWallUs;
    private long videoPtsBiasUs;
    private boolean videoClockSet;
    private long lastVideoPtsUs = -1L;
    private volatile long videoFramesWritten;
    private long lastAudioPtsUs;
    private boolean audioPtsSet;
    private int encoderWidth;
    private int encoderHeight;
    private int encoderFps;
    private int encoderBitrate;
    private String encoderMime;
    private volatile boolean deviceAvailable;
    private volatile boolean micAvailable;
    private boolean deviceStarted;
    private boolean micStarted;
    private boolean deviceStartedOnce;
    private boolean micStartedOnce;
    private boolean deviceTimestampAllowed = true;
    private boolean micTimestampAllowed = true;
    private AudioRing deviceRing;
    private AudioRing micRing;

    ScreenRecorderEngine(Context context, ScreenRecorderConfig config,
            MediaProjection projection, Listener listener) {
        this.context = context.getApplicationContext();
        this.config = config;
        this.projection = projection;
        this.listener = listener;
        this.deviceAudioOn = config.deviceAudio;
        this.micAudioOn = config.micAudio;
    }

    synchronized void setPaused(boolean value) {
        paused = value;
        VirtualDisplay display = virtualDisplay;
        Surface surface = videoSurface;
        if (display == null || surface == null) return;
        try {
            display.setSurface(value ? null : surface);
        } catch (Throwable t) {
            // A failed resume must not silently leave audio running without video.
            Log.w(TAG, "Could not change capture pause state", t);
            if (!value) recordFailure(t);
        }
    }

    boolean isPaused() { return paused; }
    boolean hasDeviceAudio() { return audioEnabled && deviceAvailable && deviceRecord != null; }
    boolean hasMicAudio() { return audioEnabled && micAvailable && micRecord != null; }

    void setDeviceAudioEnabled(boolean enabled) { deviceAudioOn = enabled; }
    void setMicAudioEnabled(boolean enabled) { micAudioOn = enabled; }

    File outputFile() {
        return output;
    }

    void start() throws Exception {
        if (running) return;
        try {
            output = createOutputFile();
            prepareVideo();
            prepareAudio();
            sink = config.isAvi()
                    ? new AviSink(output, encoderWidth, encoderHeight, encoderFps, audioEnabled)
                    : new MuxerSink(output, config, audioEnabled);
        } catch (Throwable t) {
            releasePartial();
            sink = null;
            if (output != null) {
                try { output.delete(); } catch (Throwable ignored) {}
                output = null;
            }
            throw t instanceof Exception ? (Exception) t
                    : new IOException("Could not start screen capture", t);
        }
        running = true;
        try {
            // Both audio and video timestamps are mapped onto this monotonic
            // clock, so buffering/startup latency cannot slide the tracks apart.
            sessionEpochNs = System.nanoTime();
            startAudio();
            videoSurface = videoCodec.createInputSurface();
            videoCodec.start();
            videoStartWallUs = System.nanoTime() / 1000L;
            virtualDisplay = createCaptureDisplay();
            if (virtualDisplay == null) {
                throw new IOException("Could not create the capture display.");
            }
            startVideoThread();
        } catch (Throwable t) {
            running = false;
            stopRequested = true;
            joinQuietly(audioThread, 1500L);
            if (audioThread != null && audioThread.isAlive()) {
                audioThread.interrupt();
                joinQuietly(audioThread, 500L);
            }
            if (videoCodec != null) {
                try { videoCodec.signalEndOfInputStream(); } catch (Throwable ignored) {}
            }
            joinQuietly(videoThread, 1500L);
            if (videoThread != null && videoThread.isAlive()) {
                videoThread.interrupt();
                joinQuietly(videoThread, 500L);
            }
            stopRecord(deviceRecord);
            stopRecord(micRecord);
            releasePartial();
            sink = null;
            if (output != null) {
                try { output.delete(); } catch (Throwable ignored) {}
                output = null;
            }
            throw t instanceof Exception ? (Exception) t
                    : new IOException("Could not start screen capture", t);
        }
    }

    /** Requests the selected capture frame rate on Android 14+, falling back to the legacy display. */
    private VirtualDisplay createCaptureDisplay() {
        int width = encoderWidth > 0 ? encoderWidth : config.width;
        int height = encoderHeight > 0 ? encoderHeight : config.height;
        int fps = Math.max(1, encoderFps > 0 ? encoderFps : config.fps);
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                VirtualDisplayConfig.Builder builder = new VirtualDisplayConfig.Builder(
                        "Pavo recorder", width, height, config.densityDpi)
                        .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
                        .setSurface(videoSurface)
                        .setRequestedRefreshRate(fps);
                Object created = HiddenApi.invoke(MediaProjection.class, projection,
                        "createVirtualDisplay", builder, null, null);
                if (created instanceof VirtualDisplay) return (VirtualDisplay) created;
            } catch (Throwable t) {
                Log.w(TAG, "Requested capture refresh rate unavailable; using display default", t);
            }
        }
        return projection.createVirtualDisplay("Pavo recorder",
                width, height, config.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                videoSurface, null, null);
    }

    /**
     * Best-effort adaptation when the captured content changes size (rotation
     * or single-app window resize). The encoder stays on its configured size and
     * scales the new virtual-display output; failure is logged, never fatal.
     */
    void onCapturedContentResize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        int w = Math.max(2, Math.min(8192, width & ~1));
        int h = Math.max(2, Math.min(8192, height & ~1));
        if (w < 2 || h < 2) return;
        VirtualDisplay display = virtualDisplay;
        if (!running || display == null) return;
        if (w == encoderWidth && h == encoderHeight) return;
        try {
            display.resize(w, h, config.densityDpi);
            Log.i(TAG, "Capture display resized to " + w + "x" + h);
        } catch (Throwable t) {
            Log.w(TAG, "Could not resize capture display", t);
        }
    }

    /** Stops capture and finalises the output. Safe to call more than once. */
    synchronized File stop() throws Exception {
        if (stopped) {
            if (stopError != null) throw stopError;
            return output;
        }
        stopRequested = true;
        running = false;
        try {
            VirtualDisplay display = virtualDisplay;
            virtualDisplay = null;
            if (display != null) {
                try { display.release(); } catch (Throwable ignored) {}
            }
            // Signal video EOS early so the video encoder emits its format even
            // if the capture produced no frames; an audio thread waiting on the
            // muxer to start can then finish instead of timing out.
            if (videoCodec != null) {
                try { videoCodec.signalEndOfInputStream(); } catch (Throwable ignored) {}
            }
            // The audio thread owns the AudioRecord reads and stops the records
            // in its own finally block, so never call AudioRecord.stop() from
            // this thread while it may still be reading.
            joinQuietly(audioThread, 2500L);
            if (audioThread != null && audioThread.isAlive()) {
                audioThread.interrupt();
                joinQuietly(audioThread, 500L);
            }
            joinQuietly(videoThread, 5000L);
            if (videoThread != null && videoThread.isAlive() && !running) {
                // Stop feeding frames so the encoder can finish draining.
                if (videoCodec != null) {
                    try { videoCodec.signalEndOfInputStream(); } catch (Throwable ignored) {}
                }
                joinQuietly(videoThread, 1500L);
            }
            if ((audioThread != null && audioThread.isAlive())
                    || (videoThread != null && videoThread.isAlive())) {
                throw new IOException("Recording encoder did not stop in time.");
            }
            stopRecord(deviceRecord);
            stopRecord(micRecord);

            try {
                if (sink != null) {
                    if (audioEnabled) sink.disableAudio();
                    sink.finish();
                }
            } catch (Throwable t) {
                if (failure == null) failure = t;
            }

            if (failure != null) {
                throw failure instanceof Exception ? (Exception) failure
                        : new IOException("Recording failed", failure);
            }
            if (output == null || !output.isFile() || output.length() == 0L) {
                throw new IOException("The recording file is empty.");
            }
            if (videoFramesWritten <= 0L) {
                throw new IOException("The recording contains no video frames.");
            }
            return output;
        } catch (Exception e) {
            stopError = e;
            if (output != null && output.isFile()) {
                try { output.delete(); } catch (Throwable ignored) {}
            }
            throw e;
        } finally {
            releasePartial();
            stopped = true;
        }
    }

    private static void joinQuietly(Thread thread, long timeoutMs) {
        if (thread == null) return;
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private File createOutputFile() throws IOException {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .format(new Date());
        String baseName = "Aurora_" + stamp;
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES), "Pavo Recordings");
        try {
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdir failed");
            File file = createUniqueFile(dir, baseName, config.extension());
            if (file != null) return file;
        } catch (Throwable ignored) {}
        File fallback = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (fallback == null) fallback = context.getFilesDir();
        File fallbackDir = new File(fallback, "Pavo Recordings");
        if (!fallbackDir.exists() && !fallbackDir.mkdirs()) {
            throw new IOException("No writable recording directory.");
        }
        File file = createUniqueFile(fallbackDir, baseName, config.extension());
        if (file == null) throw new IOException("Could not create recording file.");
        return file;
    }

    private static File createUniqueFile(File dir, String baseName, String extension) {
        for (int i = 1; i <= 100; i++) {
            String name = (i == 1 ? baseName : baseName + "_" + i) + "." + extension;
            File file = new File(dir, name);
            try {
                if (file.createNewFile()) return file;
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Video
    // ------------------------------------------------------------------

    private static final class VideoPlan {
        final int width;
        final int height;
        final int fps;
        final int bitrate;

        VideoPlan(int width, int height, int fps, int bitrate) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.bitrate = bitrate;
        }
    }

    private void prepareVideo() throws IOException {
        String preferred = config.videoMime();
        String[] mimes = "video/hevc".equals(preferred)
                ? new String[]{"video/hevc", "video/avc"}
                : new String[]{preferred};
        Throwable[] lastError = new Throwable[1];
        for (int mi = 0; mi < mimes.length; mi++) {
            String mime = mimes[mi];
            List<MediaCodecInfo> candidates = encoderCandidates(mime);
            boolean attempted = false;
            for (MediaCodecInfo info : candidates) {
                VideoPlan plan = buildVideoPlan(info, mime);
                if (plan == null) continue;
                attempted = true;
                MediaCodec codec = configureVideoEncoder(info, mime, plan, lastError);
                if (codec != null) {
                    videoCodec = codec;
                    encoderMime = mime;
                    encoderWidth = plan.width;
                    encoderHeight = plan.height;
                    encoderFps = plan.fps;
                    encoderBitrate = plan.bitrate;
                    Log.i(TAG, "Video encoder " + info.getName() + " " + mime + " "
                            + plan.width + "x" + plan.height + "@" + plan.fps
                            + " " + plan.bitrate + "bps");
                    if (mi > 0) info("HEVC encoder unavailable; recording with H.264.");
                    return;
                }
            }
            if (!attempted) {
                VideoPlan plan = fallbackPlan();
                MediaCodec codec = configureVideoEncoder(null, mime, plan, lastError);
                if (codec != null) {
                    videoCodec = codec;
                    encoderMime = mime;
                    encoderWidth = plan.width;
                    encoderHeight = plan.height;
                    encoderFps = plan.fps;
                    encoderBitrate = plan.bitrate;
                    if (mi > 0) info("HEVC encoder unavailable; recording with H.264.");
                    return;
                }
            }
        }
        throw new IOException("No encoder available for " + preferred, lastError[0]);
    }

    private static List<MediaCodecInfo> encoderCandidates(String mime) {
        List<MediaCodecInfo> hardware = new ArrayList<>();
        List<MediaCodecInfo> other = new ArrayList<>();
        List<MediaCodecInfo> software = new ArrayList<>();
        try {
            MediaCodecInfo[] infos = new MediaCodecList(
                    MediaCodecList.REGULAR_CODECS).getCodecInfos();
            if (infos != null) {
                for (MediaCodecInfo info : infos) {
                    if (info == null || !info.isEncoder()) continue;
                    boolean supports = false;
                    String[] types = info.getSupportedTypes();
                    if (types != null) {
                        for (String type : types) {
                            if (mime.equalsIgnoreCase(type)) {
                                supports = true;
                                break;
                            }
                        }
                    }
                    if (!supports) continue;
                    if (info.isSoftwareOnly()) {
                        software.add(info);
                    } else if (info.isHardwareAccelerated()) {
                        hardware.add(info);
                    } else {
                        other.add(info);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not enumerate encoders for " + mime, t);
        }
        hardware.addAll(other);
        hardware.addAll(software);
        return hardware;
    }

    private VideoPlan fallbackPlan() {
        int w = Math.max(16, Math.min(8192, config.width)) & ~1;
        int h = Math.max(16, Math.min(8192, config.height)) & ~1;
        int fps = Math.max(1, Math.min(120, config.fps));
        long bitrate = Math.max(1L, (long) config.bitrateKbps * 1000L);
        if (bitrate > Integer.MAX_VALUE) bitrate = Integer.MAX_VALUE;
        return new VideoPlan(Math.max(2, w), Math.max(2, h), fps, (int) bitrate);
    }

    private VideoPlan buildVideoPlan(MediaCodecInfo info, String mime) {
        if (info == null) return fallbackPlan();
        MediaCodecInfo.VideoCapabilities caps = null;
        try {
            MediaCodecInfo.CodecCapabilities codecCaps = info.getCapabilitiesForType(mime);
            if (codecCaps != null) caps = codecCaps.getVideoCapabilities();
        } catch (Throwable t) {
            return null;
        }
        if (caps == null) return fallbackPlan();
        int w = config.width;
        int h = config.height;
        int fps = Math.max(1, Math.min(120, config.fps));
        long bitrate = Math.max(1L, (long) config.bitrateKbps * 1000L);
        try {
            Range<Integer> widths = caps.getSupportedWidths();
            Range<Integer> heights = caps.getSupportedHeights();
            if (widths == null || heights == null) return null;
            int minW = Math.max(2, widths.getLower());
            int maxW = Math.max(minW, widths.getUpper());
            int minH = Math.max(2, heights.getLower());
            int maxH = Math.max(minH, heights.getUpper());
            double scale = 1.0;
            if (w > maxW || h > maxH) {
                scale = Math.min((double) maxW / w, (double) maxH / h);
            } else if (w < minW || h < minH) {
                scale = Math.max((double) minW / w, (double) minH / h);
            }
            if (scale != 1.0) {
                w = (int) Math.floor(w * scale);
                h = (int) Math.floor(h * scale);
            }
            int widthAlign = evenAlignment(caps.getWidthAlignment());
            int heightAlign = evenAlignment(caps.getHeightAlignment());
            w = alignDimension(w, widthAlign, minW, maxW);
            h = alignDimension(h, heightAlign, minH, maxH);
            if (w <= 0 || h <= 0 || !caps.isSizeSupported(w, h)) {
                return null;
            }
            int minFps = 1;
            int maxFps = 120;
            try {
                Range<Double> rates = caps.getSupportedFrameRatesFor(w, h);
                if (rates != null && rates.getUpper() >= 1.0) {
                    minFps = (int) Math.max(1.0, Math.ceil(rates.getLower() - 0.0001));
                    maxFps = (int) Math.floor(rates.getUpper() + 0.0001);
                    if (maxFps < minFps) maxFps = minFps;
                }
            } catch (Throwable ignored) {
                try {
                    Range<Integer> rates = caps.getSupportedFrameRates();
                    if (rates != null && rates.getUpper() >= 1) {
                        minFps = Math.max(1, rates.getLower());
                        maxFps = Math.max(minFps, rates.getUpper());
                    }
                } catch (Throwable ignoredAgain) {}
            }
            fps = Math.max(minFps, Math.min(maxFps, fps));
            Range<Integer> bitrates = caps.getBitrateRange();
            if (bitrates != null) {
                long lo = Math.max(1L, (long) bitrates.getLower());
                long hi = Math.max(lo, (long) bitrates.getUpper());
                bitrate = Math.max(lo, Math.min(hi, bitrate));
            }
        } catch (Throwable t) {
            return null;
        }
        w = Math.max(2, w & ~1);
        h = Math.max(2, h & ~1);
        fps = Math.max(1, Math.min(120, fps));
        if (bitrate > Integer.MAX_VALUE) bitrate = Integer.MAX_VALUE;
        if (bitrate < 1L) bitrate = 1L;
        return new VideoPlan(w, h, fps, (int) bitrate);
    }

    private static int evenAlignment(int alignment) {
        int a = Math.max(1, alignment);
        return (a & 1) == 0 ? a : a * 2;
    }

    private static int alignDimension(int value, int alignment, int min, int max) {
        int v = (value / alignment) * alignment;
        if (v < min) v = ((min + alignment - 1) / alignment) * alignment;
        if (v > max) v = (max / alignment) * alignment;
        if (v < min) v = min;
        if (v > max) v = max;
        if ((v & 1) != 0) v = Math.max(2, v - 1);
        return v;
    }

    private MediaCodec configureVideoEncoder(MediaCodecInfo info, String mime,
            VideoPlan plan, Throwable[] lastError) {
        // Progressively drop optional keys so a vendor encoder that rejects one
        // hint (colour metadata, B-frame control or VBR) can still be used.
        for (int variant = 0; variant < 6; variant++) {
            MediaFormat format = MediaFormat.createVideoFormat(mime,
                    plan.width, plan.height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,
                    variant == 5 ? 1 : 2);
            if (variant <= 2) {
                format.setInteger("max-fps-to-encoder", plan.fps);
                format.setInteger("repeat-previous-frame-after",
                        Math.max(1, 1000000 / Math.max(1, plan.fps)));
            }
            if (variant <= 3) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            }
            if (variant <= 1) {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            }
            if (variant == 0) {
                format.setInteger(MediaFormat.KEY_COLOR_STANDARD,
                        MediaFormat.COLOR_STANDARD_BT709);
                format.setInteger(MediaFormat.KEY_COLOR_RANGE,
                        MediaFormat.COLOR_RANGE_LIMITED);
                format.setInteger(MediaFormat.KEY_COLOR_TRANSFER,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            }
            MediaCodec codec = null;
            try {
                codec = info != null && info.getName() != null
                        ? MediaCodec.createByCodecName(info.getName())
                        : MediaCodec.createEncoderByType(mime);
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return codec;
            } catch (Throwable t) {
                lastError[0] = t;
                releaseCodec(codec);
            }
        }
        return null;
    }

    private void startVideoThread() {
        videoThread = new Thread(new Runnable() {
            @Override public void run() {
                drainVideo();
            }
        }, "aurora-video-encode");
        videoThread.start();
    }

    private void drainVideo() {
        if (videoCodec == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean eos = false;
        long emptyReads = 0L;
        while (!eos) {
            try {
                int index = videoCodec.dequeueOutputBuffer(info, VIDEO_WAIT_US);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    sink.setVideoFormat(videoCodec.getOutputFormat());
                    emptyReads = 0L;
                } else if (index >= 0) {
                    emptyReads = 0L;
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        long rawUs = info.presentationTimeUs;
                        if (!videoClockSet) {
                            videoClockSet = true;
                            long epochUs = sessionEpochNs / 1000L;
                            long nowUs = System.nanoTime() / 1000L;
                            if (rawUs > 1_000_000_000L
                                    && Math.abs(rawUs - nowUs) < 30_000_000L) {
                                // Encoder surface timestamps are system monotonic
                                // microseconds; subtract the session epoch directly.
                                videoPtsBiasUs = -epochUs;
                            } else {
                                // Non-monotonic encoder clock: anchor its first
                                // frame to the display start on the shared clock.
                                videoPtsBiasUs = videoStartWallUs - epochUs - rawUs;
                            }
                        }
                        long pts = rawUs + videoPtsBiasUs;
                        if (pts <= 0L) pts = 1L;
                        if (pts <= lastVideoPtsUs) pts = lastVideoPtsUs + 1L;
                        ByteBuffer buffer = videoCodec.getOutputBuffer(index);
                        if (buffer != null) {
                            buffer.position(info.offset);
                            buffer.limit(info.offset + info.size);
                            MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
                            sample.set(0, info.size, pts, info.flags);
                            try {
                                sink.writeVideo(buffer, sample);
                            } catch (Throwable t) {
                                Log.e(TAG, "sink video write failed", t);
                                throw t;
                            }
                            lastVideoPtsUs = pts;
                            videoFramesWritten++;
                        }
                    }
                    eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    videoCodec.releaseOutputBuffer(index, false);
                } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    emptyReads++;
                    if (!running && emptyReads > 300L) break;
                }
            } catch (Throwable t) {
                Log.e(TAG, "video encoder failed", t);
                recordFailure(t);
                break;
            }
        }
    }

    // ------------------------------------------------------------------
    // Audio
    // ------------------------------------------------------------------

    private void prepareAudio() {
        boolean wantDevice = config.deviceAudio;
        boolean wantMic = config.micAudio;
        deviceAvailable = false;
        micAvailable = false;
        if (!wantDevice && !wantMic) return;

        if (wantDevice) {
            try {
                deviceRecord = buildPlaybackRecord();
                if (deviceRecord != null
                        && deviceRecord.getState() == AudioRecord.STATE_INITIALIZED) {
                    deviceAvailable = true;
                    deviceRing = new AudioRing(2, AUDIO_RING_FRAMES);
                } else {
                    releaseRecord(deviceRecord);
                    deviceRecord = null;
                    info("Device audio is unavailable for this capture.");
                }
            } catch (Throwable t) {
                Log.w(TAG, "device audio unavailable", t);
                releaseRecord(deviceRecord);
                deviceRecord = null;
                info("Device audio is unavailable for this capture.");
            }
        }
        if (wantMic) {
            try {
                micRecord = buildMicRecord();
                if (micRecord != null
                        && micRecord.getState() == AudioRecord.STATE_INITIALIZED) {
                    micAvailable = true;
                    micRing = new AudioRing(1, AUDIO_RING_FRAMES);
                } else {
                    releaseRecord(micRecord);
                    micRecord = null;
                    info("Microphone audio is unavailable.");
                }
            } catch (Throwable t) {
                Log.w(TAG, "microphone unavailable", t);
                releaseRecord(micRecord);
                micRecord = null;
                info("Microphone audio is unavailable.");
            }
        }
        if (!deviceAvailable && !micAvailable) {
            audioEnabled = false;
            return;
        }
        if (!config.isAvi()) {
            try {
                audioCodec = createAudioCodec();
            } catch (Throwable t) {
                releaseCodec(audioCodec);
                audioCodec = null;
                releaseRecord(deviceRecord);
                releaseRecord(micRecord);
                deviceRecord = null;
                micRecord = null;
                deviceAvailable = false;
                micAvailable = false;
                audioEnabled = false;
                info("Audio encoder unavailable; recording video only.");
                return;
            }
        }
        audioEnabled = true;
    }

    private MediaCodec createAudioCodec() throws IOException {
        // Prefer a high-quality bitrate, but fall back to commonly supported
        // values if a device's encoder rejects it.
        int[] bitrates = config.isWebm()
                ? new int[] { 160000, 128000, 96000 }
                : new int[] { 192000, 160000, 128000 };
        Throwable last = null;
        for (int bitrate : bitrates) {
            MediaCodec codec = null;
            try {
                MediaFormat format = MediaFormat.createAudioFormat(config.audioMime(),
                        SAMPLE_RATE, 2);
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768);
                if (!config.isWebm()) {
                    format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                            MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                }
                codec = MediaCodec.createEncoderByType(config.audioMime());
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return codec;
            } catch (Throwable t) {
                last = t;
                releaseCodec(codec);
            }
        }
        throw new IOException("No audio encoder available", last);
    }

    private AudioRecord buildPlaybackRecord() {
        AudioPlaybackCaptureConfiguration capture =
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int chunkBytes = AUDIO_READ_FRAMES * 4;
        int bufferBytes = Math.max(min > 0 ? min * 2 : 0, chunkBytes * 4);
        return new AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(capture)
                .build();
    }

    private AudioRecord buildMicRecord() {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int chunkBytes = AUDIO_READ_FRAMES * 2;
        int bufferBytes = Math.max(min > 0 ? min * 2 : 0, chunkBytes * 4);
        return new AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .build();
    }

    private void startAudio() {
        if (!audioEnabled) return;
        if (!deviceAvailable && !micAvailable) {
            audioEnabled = false;
            if (sink != null) sink.disableAudio();
            return;
        }
        try {
            if (audioCodec != null) audioCodec.start();
        } catch (Throwable t) {
            Log.w(TAG, "audio encoder start failed", t);
            releaseCodec(audioCodec);
            audioCodec = null;
            releaseRecord(deviceRecord);
            releaseRecord(micRecord);
            deviceRecord = null;
            micRecord = null;
            deviceAvailable = false;
            micAvailable = false;
            audioEnabled = false;
            if (sink != null) sink.disableAudio();
            info("Audio capture could not start; recording video only.");
            return;
        }
        audioThread = new Thread(new Runnable() {
            @Override public void run() {
                drainAudio();
            }
        }, "aurora-audio-encode");
        audioThread.start();
    }

    private static final class AudioRing {
        final int channels;
        final int capacityFrames;
        final short[] data;
        long writeCursor;
        long readCursor;
        long originNs = Long.MIN_VALUE;

        AudioRing(int channels, int capacityFrames) {
            this.channels = Math.max(1, channels);
            this.capacityFrames = Math.max(1, capacityFrames);
            this.data = new short[this.capacityFrames * this.channels];
        }

        void reset() {
            writeCursor = 0L;
            readCursor = 0L;
            originNs = Long.MIN_VALUE;
        }

        boolean hasOrigin() {
            return originNs != Long.MIN_VALUE;
        }

        void append(short[] src, int frames) {
            if (frames <= 0 || src == null) return;
            long startCursor = writeCursor;
            int skip = 0;
            if (frames > capacityFrames) {
                skip = frames - capacityFrames;
            }
            int idx = (int) (((startCursor + skip) % capacityFrames) * channels);
            for (int i = skip; i < frames; i++) {
                int srcPos = i * channels;
                for (int c = 0; c < channels; c++) {
                    data[idx + c] = src[srcPos + c];
                }
                idx += channels;
                if (idx >= data.length) idx = 0;
            }
            writeCursor = startCursor + frames;
            if (writeCursor - readCursor > capacityFrames) {
                readCursor = writeCursor - capacityFrames;
            }
        }

        void readChunk(long outFrame, long epochNs, int frames, short[] dest) {
            int ch = channels;
            int samples = Math.min(dest.length, frames * ch);
            Arrays.fill(dest, 0, Math.max(0, samples), (short) 0);
            long origin = originNs;
            if (origin == Long.MIN_VALUE) return;
            double offset = (epochNs - origin) * (SAMPLE_RATE / 1_000_000_000.0);
            long start = outFrame + Math.round(offset);
            long end = start + frames;
            if (readCursor < start && start < writeCursor) readCursor = start;
            for (int i = 0; i < frames; i++) {
                long c = start + i;
                if (c < readCursor || c >= writeCursor) continue;
                if (writeCursor - c > capacityFrames) continue;
                int idx = (int) ((c % capacityFrames) * ch);
                for (int k = 0; k < ch; k++) {
                    int dst = i * ch + k;
                    if (dst < samples) dest[dst] = data[idx + k];
                }
            }
            if (end > readCursor) {
                long target = Math.min(writeCursor, end);
                if (target > readCursor) readCursor = target;
            }
        }
    }

    private void startSource(boolean device) {
        AudioRecord record = device ? deviceRecord : micRecord;
        AudioRing ring = device ? deviceRing : micRing;
        if (record == null || ring == null) return;
        try {
            ring.reset();
            if (device) {
                if (deviceStartedOnce) deviceTimestampAllowed = false;
                deviceStartedOnce = true;
            } else {
                if (micStartedOnce) micTimestampAllowed = false;
                micStartedOnce = true;
            }
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("AudioRecord did not start");
            }
            if (device) deviceStarted = true;
            else micStarted = true;
        } catch (Throwable t) {
            Log.w(TAG, (device ? "device" : "mic") + " audio start failed", t);
            stopRecord(record);
            ring.reset();
            if (device) {
                deviceStarted = false;
                deviceAvailable = false;
            } else {
                micStarted = false;
                micAvailable = false;
            }
            info(device ? "Device audio stopped." : "Microphone audio stopped.");
        }
    }

    private void stopSource(boolean device) {
        AudioRecord record = device ? deviceRecord : micRecord;
        AudioRing ring = device ? deviceRing : micRing;
        if (record != null) stopRecord(record);
        if (ring != null) ring.reset();
        if (device) deviceStarted = false;
        else micStarted = false;
    }

    private void failSource(boolean device, String message) {
        if (device) {
            if (!deviceAvailable) return;
            deviceAvailable = false;
            deviceStarted = false;
            stopRecord(deviceRecord);
            if (deviceRing != null) deviceRing.reset();
        } else {
            if (!micAvailable) return;
            micAvailable = false;
            micStarted = false;
            stopRecord(micRecord);
            if (micRing != null) micRing.reset();
        }
        info(message);
    }

    private static void sleepMs(long ms) {
        if (ms <= 0L) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private long wallFrameNow() {
        long elapsed = System.nanoTime() - sessionEpochNs;
        if (elapsed <= 0L) return 0L;
        return (elapsed / 1_000_000_000L) * SAMPLE_RATE
                + (elapsed % 1_000_000_000L) * SAMPLE_RATE / 1_000_000_000L;
    }

    private void drainAudio() {
        final int chunkFrames = AUDIO_CHUNK_FRAMES;
        short[] readDevice = new short[AUDIO_READ_FRAMES * 2];
        short[] readMic = new short[AUDIO_READ_FRAMES];
        short[] deviceData = new short[chunkFrames * 2];
        short[] micData = new short[chunkFrames];
        short[] mixed = new short[chunkFrames * 2];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long outFrame = 0L;
        boolean wasPaused = false;
        boolean startedEmission = false;
        int deviceErrors = 0;
        int micErrors = 0;
        long loopStartNs = System.nanoTime();
        while (running) {
            if (paused) {
                wasPaused = true;
                if (deviceStarted) stopSource(true);
                if (micStarted) stopSource(false);
                sleepMs(10L);
                continue;
            }
            if (wasPaused) {
                wasPaused = false;
                outFrame = Math.max(outFrame, wallFrameNow());
                startedEmission = true;
                deviceErrors = 0;
                micErrors = 0;
            }

            boolean wantDevice = deviceAvailable && deviceRecord != null
                    && deviceRing != null && deviceAudioOn;
            boolean wantMic = micAvailable && micRecord != null
                    && micRing != null && micAudioOn;
            if (wantDevice && !deviceStarted) startSource(true);
            else if (!wantDevice && deviceStarted) stopSource(true);
            if (wantMic && !micStarted) startSource(false);
            else if (!wantMic && micStarted) stopSource(false);
            wantDevice = deviceAvailable && deviceRecord != null && deviceRing != null
                    && deviceAudioOn && deviceStarted;
            wantMic = micAvailable && micRecord != null && micRing != null
                    && micAudioOn && micStarted;

            if (deviceStarted && deviceRecord != null && deviceRing != null) {
                try {
                    int got = deviceRecord.read(readDevice, 0, readDevice.length,
                            AudioRecord.READ_NON_BLOCKING);
                    if (got >= 2) {
                        deviceErrors = 0;
                        deviceRing.append(readDevice, got / 2);
                        if (!deviceRing.hasOrigin()) {
                            deviceRing.originNs = resolveOrigin(deviceRecord, 0,
                                    deviceRing.writeCursor, deviceTimestampAllowed);
                        }
                    } else if (got < 0) {
                        deviceErrors++;
                        Log.w(TAG, "device audio read error " + got);
                        if (got == AudioRecord.ERROR_DEAD_OBJECT || deviceErrors >= 3) {
                            failSource(true, "Device audio stopped.");
                        } else {
                            sleepMs(10L);
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "device audio read failed", t);
                    failSource(true, "Device audio stopped.");
                }
            }
            if (micStarted && micRecord != null && micRing != null) {
                try {
                    int got = micRecord.read(readMic, 0, readMic.length,
                            AudioRecord.READ_NON_BLOCKING);
                    if (got > 0) {
                        micErrors = 0;
                        micRing.append(readMic, got);
                        if (!micRing.hasOrigin()) {
                            micRing.originNs = resolveOrigin(micRecord, 0,
                                    micRing.writeCursor, micTimestampAllowed);
                        }
                    } else if (got < 0) {
                        micErrors++;
                        Log.w(TAG, "mic audio read error " + got);
                        if (got == AudioRecord.ERROR_DEAD_OBJECT || micErrors >= 3) {
                            failSource(false, "Microphone audio stopped.");
                        } else {
                            sleepMs(10L);
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "mic audio read failed", t);
                    failSource(false, "Microphone audio stopped.");
                }
            }
            if (!running) break;
            wantDevice = deviceAvailable && deviceRecord != null && deviceRing != null
                    && deviceAudioOn && deviceStarted;
            wantMic = micAvailable && micRecord != null && micRing != null
                    && micAudioOn && micStarted;

            if (!startedEmission) {
                boolean anyStarted = deviceStarted || micStarted;
                boolean anyData = (deviceStarted && deviceRing != null && deviceRing.hasOrigin())
                        || (micStarted && micRing != null && micRing.hasOrigin());
                if (anyStarted && !anyData
                        && System.nanoTime() - loopStartNs < 150_000_000L) {
                    sleepMs(2L);
                    continue;
                }
                startedEmission = true;
            }

            long nowNs = System.nanoTime();
            long chunkStartNs = sessionEpochNs + framesToNs(outFrame);
            if (chunkStartNs > nowNs + 500_000L) {
                long waitMs = Math.min(5L, Math.max(1L,
                        (chunkStartNs - nowNs) / 1_000_000L));
                sleepMs(waitMs);
                continue;
            }
            if (nowNs - chunkStartNs > 750_000_000L) {
                long wallFrame = wallFrameNow();
                if (wallFrame > outFrame) outFrame = wallFrame;
            }

            Arrays.fill(deviceData, 0, deviceData.length, (short) 0);
            Arrays.fill(micData, 0, micData.length, (short) 0);
            boolean useDevice = wantDevice && deviceStarted && deviceRing != null
                    && deviceRing.hasOrigin();
            boolean useMic = wantMic && micStarted && micRing != null
                    && micRing.hasOrigin();
            if (useDevice) {
                deviceRing.readChunk(outFrame, sessionEpochNs, chunkFrames, deviceData);
            }
            if (useMic) {
                micRing.readChunk(outFrame, sessionEpochNs, chunkFrames, micData);
            }
            mixAudio(deviceData, micData, mixed, chunkFrames,
                    useDevice && deviceAudioOn, useMic && micAudioOn);

            long pts = Math.max(0L, outFrame * 1_000_000L / SAMPLE_RATE);
            if (audioPtsSet && pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1L;
            lastAudioPtsUs = pts;
            audioPtsSet = true;

            try {
                if (config.isAvi()) {
                    sink.writePcm(mixed, chunkFrames, pts);
                } else {
                    encodeAudio(mixed, chunkFrames, pts, info);
                    drainAudioEncoder(info, false);
                }
            } catch (Throwable t) {
                recordFailure(t);
                break;
            }
            outFrame += chunkFrames;
        }

        stopSource(true);
        stopSource(false);
        stopRecord(deviceRecord);
        stopRecord(micRecord);
        if (audioCodec != null) {
            try {
                feedAudioEos(lastAudioPtsUs + 1000L);
                drainAudioEncoder(info, true);
            } catch (Throwable t) {
                recordFailure(t);
            }
        }
    }

    /**
     * Maps a record's sample position onto the monotonic clock using the
     * hardware capture timestamp.  The returned value is the monotonic time of
     * the record's first sample; if timestamps are unavailable we fall back to
     * the caller's wall time minus the consumed duration.
     */
    private static long resolveOrigin(AudioRecord record, long startFrame,
            long frames, boolean allowTimestamp) {
        if (allowTimestamp) {
            AudioTimestamp ts = new AudioTimestamp();
            try {
                if (record.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC)
                        == AudioRecord.SUCCESS && ts.nanoTime > 0L
                        && ts.framePosition >= 0L
                        && ts.framePosition <= frames + SAMPLE_RATE) {
                    long origin = ts.nanoTime - framesToNs(ts.framePosition);
                    long now = System.nanoTime();
                    if (origin <= now && now - origin < 10_000_000_000L) {
                        return origin;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return System.nanoTime() - framesToNs(startFrame + frames);
    }

    private static long framesToNs(long frames) {
        return frames * 1_000_000_000L / SAMPLE_RATE;
    }

    private void mixAudio(short[] deviceData, short[] micData, short[] mixed,
            int frames, boolean useDevice, boolean useMic) {
        for (int i = 0; i < frames; i++) {
            int left = 0;
            int right = 0;
            if (useDevice) {
                left = deviceData[i * 2];
                right = deviceData[i * 2 + 1];
            }
            if (useMic) {
                int mic = micData[i];
                left += mic;
                right += mic;
            }
            mixed[i * 2] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, left));
            mixed[i * 2 + 1] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, right));
        }
    }

    private void encodeAudio(short[] pcm, int frames, long ptsUs,
            MediaCodec.BufferInfo info) throws IOException {
        if (audioCodec == null) return;
        int index = -1;
        long deadline = System.nanoTime() + 250_000_000L;
        while (running && index < 0) {
            index = audioCodec.dequeueInputBuffer(10_000L);
            if (index < 0) {
                // Keep output flowing so the encoder never blocks its input
                // queue; losing a chunk here is worse than a short wait.
                drainAudioEncoder(info, false);
                if (System.nanoTime() > deadline) {
                    Log.w(TAG, "audio encoder input stalled");
                    return;
                }
            }
        }
        if (index < 0) return;
        ByteBuffer input = audioCodec.getInputBuffer(index);
        if (input == null) {
            audioCodec.queueInputBuffer(index, 0, 0, ptsUs, 0);
            return;
        }
        input.clear();
        input.order(ByteOrder.LITTLE_ENDIAN);
        int samples = frames * 2;
        ShortBuffer shorts = input.asShortBuffer();
        shorts.put(pcm, 0, samples);
        int bytes = samples * 2;
        audioCodec.queueInputBuffer(index, 0, bytes, ptsUs, 0);
    }

    private void feedAudioEos(long ptsUs) {
        if (audioCodec == null) return;
        try {
            int index = audioCodec.dequeueInputBuffer(500000L);
            if (index >= 0) {
                audioCodec.queueInputBuffer(index, 0, 0, ptsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
        } catch (Throwable ignored) {}
    }

    private void drainAudioEncoder(MediaCodec.BufferInfo info, boolean untilEos) {
        if (audioCodec == null) return;
        long deadline = System.nanoTime() + (untilEos ? 1_500_000_000L : 0L);
        while (true) {
            try {
                int index = audioCodec.dequeueOutputBuffer(info, untilEos ? 10000L : 0L);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    sink.setAudioFormat(audioCodec.getOutputFormat());
                } else if (index >= 0) {
                    try {
                        if (info.size > 0) {
                            ByteBuffer buffer = audioCodec.getOutputBuffer(index);
                            if (buffer != null) {
                                buffer.position(info.offset);
                                buffer.limit(info.offset + info.size);
                                sink.writeAudio(buffer, info);
                            }
                        }
                    } finally {
                        audioCodec.releaseOutputBuffer(index, false);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                } else if (!untilEos) {
                    return;
                }
            } catch (Throwable t) {
                recordFailure(t);
                return;
            }
            if (untilEos && System.nanoTime() > deadline) return;
        }
    }

    // ------------------------------------------------------------------
    // Teardown
    // ------------------------------------------------------------------

    private void releasePartial() {
        if (videoSurface != null) {
            try { videoSurface.release(); } catch (Throwable ignored) {}
            videoSurface = null;
        }
        releaseCodec(videoCodec);
        videoCodec = null;
        releaseCodec(audioCodec);
        audioCodec = null;
        stopRecord(deviceRecord);
        stopRecord(micRecord);
        releaseRecord(deviceRecord);
        deviceRecord = null;
        releaseRecord(micRecord);
        micRecord = null;
        deviceRing = null;
        micRing = null;
        deviceStarted = false;
        micStarted = false;
        deviceAvailable = false;
        micAvailable = false;
        if (sink != null) {
            try { sink.release(); } catch (Throwable ignored) {}
        }
    }

    private static void releaseCodec(MediaCodec codec) {
        if (codec == null) return;
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
    }

    private static void releaseRecord(AudioRecord record) {
        if (record == null) return;
        try { record.release(); } catch (Throwable ignored) {}
    }

    private static void stopRecord(AudioRecord record) {
        if (record == null) return;
        try { record.stop(); } catch (Throwable ignored) {}
    }

    private void info(String message) {
        if (listener != null) listener.onInfo(message);
    }

    /** Store the first runtime failure and tell the service so it can stop/UI-fail promptly. */
    private void recordFailure(Throwable t) {
        if (t == null) return;
        if (failure == null) failure = t;
        running = false;
        if (failureReported) return;
        failureReported = true;
        String message = t.getMessage();
        if (message == null || message.trim().isEmpty()) message = "Recording failed";
        if (listener != null) listener.onError(message);
    }

    // ------------------------------------------------------------------
    // Sinks
    // ------------------------------------------------------------------

    private interface Sink {
        void setVideoFormat(MediaFormat format) throws IOException;
        void setAudioFormat(MediaFormat format) throws IOException;
        void writeVideo(ByteBuffer data, MediaCodec.BufferInfo info) throws IOException;
        void writeAudio(ByteBuffer data, MediaCodec.BufferInfo info) throws IOException;
        void writePcm(short[] samples, int frames, long ptsUs) throws IOException;
        void disableAudio();
        void finish() throws IOException;
        void release();
    }

    private static final class MuxerSink implements Sink {
        private final MediaMuxer muxer;
        private final boolean ownsAudio;
        private MediaFormat videoFormat;
        private MediaFormat audioFormat;
        private boolean audioExpected;
        private boolean started;
        private boolean released;
        private int videoTrack = -1;
        private int audioTrack = -1;

        MuxerSink(File file, ScreenRecorderConfig config, boolean audio) throws IOException {
            muxer = new MediaMuxer(file.getAbsolutePath(), config.muxerOutputFormat());
            ownsAudio = audio;
            audioExpected = audio;
        }

        @Override public synchronized void setVideoFormat(MediaFormat format) {
            videoFormat = format;
            startIfReady();
        }

        @Override public synchronized void setAudioFormat(MediaFormat format) {
            audioFormat = format;
            startIfReady();
        }

        private void startIfReady() {
            if (started || videoFormat == null) return;
            if (audioExpected && audioFormat == null) return;
            videoTrack = muxer.addTrack(videoFormat);
            if (audioExpected && audioFormat != null) {
                audioTrack = muxer.addTrack(audioFormat);
            }
            muxer.start();
            started = true;
            notifyAll();
        }

        @Override public synchronized void disableAudio() {
            audioExpected = false;
            audioFormat = null;
            startIfReady();
        }

        @Override public synchronized void writeVideo(ByteBuffer data,
                MediaCodec.BufferInfo info) throws IOException {
            awaitStarted();
            if (videoTrack < 0) return;
            muxer.writeSampleData(videoTrack, data, info);
        }

        @Override public synchronized void writeAudio(ByteBuffer data,
                MediaCodec.BufferInfo info) throws IOException {
            if (!ownsAudio) return;
            awaitStarted();
            if (audioTrack < 0) return;
            muxer.writeSampleData(audioTrack, data, info);
        }

        @Override public void writePcm(short[] samples, int frames, long ptsUs) {
            // PCM is only used by the AVI sink.
        }

        private void awaitStarted() throws IOException {
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!started) {
                if (!audioExpected || videoFormat == null) {
                    startIfReady();
                    if (started) return;
                } else if (audioFormat == null) {
                    // The video track is ready; give a slow audio encoder a
                    // little longer, then drop audio rather than stalling video.
                    if (System.nanoTime() > deadline) {
                        disableAudio();
                        startIfReady();
                        if (started) return;
                    }
                }
                if (System.nanoTime() > deadline) {
                    throw new IOException("Muxer did not start.");
                }
                try {
                    wait(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while starting muxer.", e);
                }
            }
        }

        @Override public synchronized void finish() throws IOException {
            if (started && !released) {
                try { muxer.stop(); } catch (Throwable t) {
                    throw new IOException("Could not finish recording.", t);
                }
            }
            release();
        }

        @Override public synchronized void release() {
            if (released) return;
            released = true;
            try { muxer.release(); } catch (Throwable ignored) {}
        }
    }

    private static final class AviSink implements Sink {
        private final AviWriter writer;

        AviSink(File file, int width, int height, int fps, boolean audio)
                throws IOException {
            writer = new AviWriter(file, width, height, fps,
                    audio, SAMPLE_RATE, 2);
        }

        @Override public void setVideoFormat(MediaFormat format) {
            writer.setCodecConfig(format);
        }

        @Override public void setAudioFormat(MediaFormat format) {
        }

        @Override public void writeVideo(ByteBuffer data, MediaCodec.BufferInfo info)
                throws IOException {
            writer.writeVideo(data, info.presentationTimeUs,
                    (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
        }

        @Override public void writeAudio(ByteBuffer data, MediaCodec.BufferInfo info) {
        }

        @Override public void writePcm(short[] samples, int frames, long ptsUs)
                throws IOException {
            writer.writePcm(samples, frames);
        }

        @Override public void disableAudio() {
        }

        @Override public void finish() throws IOException {
            writer.finish();
        }

        @Override public void release() {
            writer.release();
        }
    }
}
