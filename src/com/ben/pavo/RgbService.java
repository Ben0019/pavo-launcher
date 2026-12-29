package com.ben.pavo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.graphics.Color;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

/** Keeps animated joystick LED modes running after the RGB app is closed. */
public final class RgbService extends Service {

    static final String ACTION_APPLY = "com.ben.pavo.RGB_APPLY";
    static final String ACTION_STOP = "com.ben.pavo.RGB_STOP";
    static final String EXTRA_LEFT_MODE = "left_mode";
    static final String EXTRA_LEFT_COLOR = "left_color";
    static final String EXTRA_RIGHT_MODE = "right_mode";
    static final String EXTRA_RIGHT_COLOR = "right_color";
    static final String EXTRA_BRIGHTNESS = "brightness";
    static final String EXTRA_SPEED = "speed";
    static final String EXTRA_LINKED = "linked";

    private static final String CHANNEL = "aurora_rgb";
    private static final int NOTIFICATION_ID = 101;
    private static volatile boolean running;
    private static volatile RgbService instance;
    private static volatile int previewColor;
    private static volatile int previewColorRight;
    private static volatile boolean previewActive;
    private static final Handler wakeHandler = new Handler(Looper.getMainLooper());
    private static Runnable pendingWakeReapply;
    private static volatile long wakeHoldUntil;
    private static volatile long lastWakeReapplyAt;
    private static volatile long wakeReapplyAt;
    private static volatile long ambientSettleUntil;

    private HandlerThread thread;
    private Handler handler;
    private android.content.BroadcastReceiver screenReceiver;
    private int leftMode = RgbControl.MODE_OFF;
    private int rightMode = RgbControl.MODE_OFF;
    private int leftColor = 0xFF2BE0D8;
    private int rightColor = 0xFF2BE0D8;
    private float leftHue;
    private float rightHue;
    private int ambientLeft;
    private int ambientRight;
    private volatile int ambientTargetLeft;
    private volatile int ambientTargetRight;
    private long lastAmbientSample;
    private long lastAmbientTick;
    private long lastStreamAttempt;
    private int panelBrightness = 255;
    private long lastPanelBrightnessAt;
    private int lastOutLeft;
    private int lastOutRight;
    private final AmbientSpring leftSpring = new AmbientSpring();
    private final AmbientSpring rightSpring = new AmbientSpring();
    private final ScreenStream.Listener streamListener =
            new ScreenStream.Listener() {
                @Override public void onColors(int left, int right) {
                    // Skip the black panel/lock-screen frame during wake, but
                    // accept the first real colour immediately so the ring
                    // lights with the screen instead of holding a stale one.
                    if (SystemClock.uptimeMillis() < ambientSettleUntil
                            && isDark(left) && isDark(right)) return;
                    if (leftMode == RgbControl.MODE_SCREEN && left != 0) {
                        ambientTargetLeft = left;
                    }
                    if (rightMode == RgbControl.MODE_SCREEN && right != 0) {
                        ambientTargetRight = right;
                    }
                }
            };
    private volatile boolean ambientSampling;
    private volatile boolean streamStarting;
    private int brightness = 50;
    private int speed = 100;
    private long leftStart;
    private long rightStart;
    private boolean foreground;
    private boolean started;

    static boolean isRunning() {
        return running;
    }

    /** Drop the row when accessibility starts hosting the process. */
    static void dropForegroundRow() {
        RgbService service = instance;
        if (service == null) return;
        try {
            service.stopForeground(STOP_FOREGROUND_REMOVE);
            service.foreground = false;
        } catch (Throwable ignored) {
        }
    }

    static int previewColor() {
        return previewColor;
    }

    static int previewColorRight() {
        return previewColorRight;
    }

    static boolean previewActive() {
        return previewActive;
    }

    static void apply(Context c, int leftMode, int leftColor,
                      int rightMode, int rightColor, int brightness, int speed,
                      boolean linked) {
        if (c == null) return;
        Intent intent = new Intent(c, RgbService.class);
        intent.setAction(ACTION_APPLY);
        intent.putExtra(EXTRA_LEFT_MODE, leftMode);
        intent.putExtra(EXTRA_LEFT_COLOR, leftColor);
        intent.putExtra(EXTRA_RIGHT_MODE, rightMode);
        intent.putExtra(EXTRA_RIGHT_COLOR, rightColor);
        intent.putExtra(EXTRA_BRIGHTNESS, brightness);
        intent.putExtra(EXTRA_SPEED, speed);
        intent.putExtra(EXTRA_LINKED, linked);
        c.startService(intent);
    }

    static boolean isAnimated(int mode) {
        return mode == RgbControl.MODE_BREATH
                || mode == RgbControl.MODE_RAINBOW
                || mode == RgbControl.MODE_STROBE
                || mode == RgbControl.MODE_MULTI
                || mode == RgbControl.MODE_SCREEN;
    }

    /** Re-apply the saved RGB modes after the display comes back on. */
    static void reapply(Context c) {
        if (c == null) return;
        Prefs prefs = new Prefs(c);
        if (prefs.rgbLeftMode() == RgbControl.MODE_OFF
                && prefs.rgbRightMode() == RgbControl.MODE_OFF) return;
        // SCREEN_ON, USER_PRESENT and the accessibility watcher can all fire
        // for one wake. A single restore is enough; extra enable writes make
        // the ring blink, so fold them into one sequence.
        long now = SystemClock.uptimeMillis();
        if (now - lastWakeReapplyAt < 3000L) {
            return;
        }
        if (pendingWakeReapply != null) {
            if (now - wakeReapplyAt < 4000L) {
                return;
            }
            wakeHandler.removeCallbacks(pendingWakeReapply);
            pendingWakeReapply = null;
        }
        lastWakeReapplyAt = now;
        // Hold the last screen colour through the panel wake. The first
        // frames can be the black lock screen or a black panel frame; letting
        // them through made the ring flash off before recovering.
        ambientSettleUntil = now + 1200L;
        // The panel's wake sequence writes a black LED frame ~0.5 s after the
        // screen becomes interactive and can drop the enable with it. Every
        // mode waits for the panel to settle, then restores itself: static
        // paints the colours, animated modes re-enable and restart their loop.
        scheduleWakeReapply(c.getApplicationContext());
    }

    private static void scheduleWakeReapply(final Context app) {
        // The wake watcher and the screen-on broadcast can both call this;
        // keep the first deadline so duplicate triggers cannot push the
        // restore later.
        if (pendingWakeReapply != null) return;
        wakeReapplyAt = SystemClock.uptimeMillis();
        // The first pass paints, the second enables. Keeping the pair inside
        // ~650 ms matches the old visible startup while still enabling only
        // once, after the panel's ~500 ms wake write.
        wakeHoldUntil = wakeReapplyAt + 300L;
        pendingWakeReapply = new Runnable() {
            private boolean repeated;

            @Override
            public void run() {
                boolean secondPass = repeated;
                if (!repeated) {
                    // A second pass covers a late panel write; repainting the
                    // same colour is invisible when the first one survived.
                    repeated = true;
                    wakeHandler.postDelayed(this, 350L);
                } else {
                    pendingWakeReapply = null;
                }
                try {
                    PowerManager pm = (PowerManager) app.getSystemService(
                            Context.POWER_SERVICE);
                    if (pm != null && !pm.isInteractive()) return;
                    Prefs prefs = new Prefs(app);
                    int lm = prefs.rgbLeftMode();
                    int rm = prefs.rgbRightMode();
                    if (lm == RgbControl.MODE_OFF && rm == RgbControl.MODE_OFF) return;
                    int lc = prefs.rgbLeftColor();
                    int rc = prefs.rgbRightColor();
                    int b = prefs.rgbBrightness();
                    int sp = prefs.rgbSpeed();
                    boolean l = lm != RgbControl.MODE_OFF;
                    boolean r = rm != RgbControl.MODE_OFF;
                    wakeHoldUntil = 0L;
                    if (!isAnimated(lm) && !isAnimated(rm)) {
                        RgbControl.wakeApply(lc, rc, b, l, r);
                    } else {
                        // Enable once at ~650 ms: after the panel's wake write,
                        // but at the old visible startup time.
                        if (secondPass) RgbControl.wakeEnable(l, r);
                        apply(app, lm, lc, rm, rc, b, sp, prefs.rgbLinked());
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        wakeHandler.postDelayed(pendingWakeReapply, 300L);
    }

    /** Pause painting while the panel is blank; the wake path resumes it. */
    static void onScreenOff() {
        wakeHoldUntil = Long.MAX_VALUE;
        ScreenStream.stop();
    }

    static void stop(Context c) {
        if (c == null) return;
        Intent intent = new Intent(c, RgbService.class);
        intent.setAction(ACTION_STOP);
        c.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        instance = this;
        thread = new HandlerThread("AuroraRgb", android.os.Process.THREAD_PRIORITY_DISPLAY);
        thread.start();
        handler = new Handler(thread.getLooper());
        screenReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    onScreenOff();
                } else if (Intent.ACTION_SCREEN_ON.equals(action)
                        || Intent.ACTION_USER_PRESENT.equals(action)) {
                    reapply(getApplicationContext());
                }
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, filter);
            }
        } catch (Throwable ignored) {
        }
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, Loc.s(this, "RGB lighting"),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Joystick RGB animation");
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_APPLY;
        if (ACTION_STOP.equals(action)) {
            ScreenStream.stop();
            RgbControl.off();
            Prefs stopPrefs = new Prefs(this);
            stopPrefs.setRgbLeftMode(RgbControl.MODE_OFF);
            stopPrefs.setRgbRightMode(RgbControl.MODE_OFF);
            previewActive = false;
            previewColor = 0;
            previewColorRight = 0;
            stopForeground(true);
            foreground = false;
            stopSelf();
            return START_NOT_STICKY;
        }

        // A null intent is a START_STICKY restart after process reclaim: restore
        // the saved configuration instead of treating the LEDs as OFF.
        Prefs saved = intent == null ? new Prefs(this) : null;
        int nextLM = intent != null ? intent.getIntExtra(EXTRA_LEFT_MODE, leftMode)
                : saved.rgbLeftMode();
        int nextRM = intent != null ? intent.getIntExtra(EXTRA_RIGHT_MODE, rightMode)
                : saved.rgbRightMode();
        int nextLC = intent != null ? intent.getIntExtra(EXTRA_LEFT_COLOR, leftColor)
                : saved.rgbLeftColor();
        int nextRC = intent != null
                ? intent.getIntExtra(EXTRA_RIGHT_COLOR, rightColor) : saved.rgbRightColor();
        int nextBrightness = intent != null
                ? intent.getIntExtra(EXTRA_BRIGHTNESS, brightness) : saved.rgbBrightness();
        int nextSpeed = intent != null ? intent.getIntExtra(EXTRA_SPEED, speed)
                : saved.rgbSpeed();
        boolean linked = intent != null ? intent.getBooleanExtra(EXTRA_LINKED, false)
                : saved.rgbLinked();
        boolean leftChanged = nextLM != leftMode;
        boolean rightChanged = nextRM != rightMode;
        boolean anyChanged = leftChanged || rightChanged;
        leftMode = nextLM;
        rightMode = nextRM;
        leftColor = nextLC;
        rightColor = nextRC;
        float[] hsv = new float[3];
        Color.colorToHSV(leftColor, hsv);
        leftHue = hsv[0];
        Color.colorToHSV(rightColor, hsv);
        rightHue = hsv[0];
        brightness = Math.max(1, Math.min(100, nextBrightness));
        speed = Math.max(10, Math.min(300, nextSpeed));
        boolean leftOn = leftMode != RgbControl.MODE_OFF;
        boolean rightOn = rightMode != RgbControl.MODE_OFF;

        if (!leftOn && !rightOn) {
            ScreenStream.stop();
            lastOutLeft = 0;
            lastOutRight = 0;
            RgbControl.off();
            previewActive = false;
            previewColor = 0;
            previewColorRight = 0;
            stopForeground(true);
            foreground = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!isAnimated(leftMode) && !isAnimated(rightMode)) {
            ScreenStream.stop();
            lastOutLeft = leftOn ? leftColor : 0;
            lastOutRight = rightOn ? rightColor : 0;
            RgbControl.applyStaticLR(leftColor, rightColor, brightness, leftOn, rightOn);
            previewActive = false;
            previewColor = RgbControl.scaledColor(leftColor, 1f, brightness);
            previewColorRight = RgbControl.scaledColor(rightColor, 1f, brightness);
            stopForeground(true);
            foreground = false;
            // Stay alive without a row so the screen-on receiver can restore
            // the static colour after the panel wake sequence clears it.
            return START_STICKY;
        }

        // An explicit mode apply means the user is looking at the LEDs now;
        // do not leave a stale screen-off hold blocking the animation.
        if (intent != null && ACTION_APPLY.equals(intent.getAction())) {
            wakeHoldUntil = 0L;
        }
        if ((leftMode == RgbControl.MODE_SCREEN || rightMode == RgbControl.MODE_SCREEN)
                && (anyChanged || !started)) {
            if (leftMode == RgbControl.MODE_SCREEN) {
                // Start from the colour already on the ring instead of
                // black. The first screen sample takes ~130 ms, and blanking
                // the LEDs while waiting made SCREEN start with a blink.
                int seed = lastOutLeft;
                ambientLeft = seed != 0 ? (0xFF000000 | seed) : 0xFF000000;
                ambientTargetLeft = 0;
                leftSpring.snap(ambientLeft);
            }
            if (rightMode == RgbControl.MODE_SCREEN) {
                int seed = lastOutRight;
                ambientRight = seed != 0 ? (0xFF000000 | seed) : 0xFF000000;
                ambientTargetRight = 0;
                rightSpring.snap(ambientRight);
            }
            lastAmbientSample = 0L;
            lastAmbientTick = 0L;
        }
        previewActive = true;
        long now = SystemClock.uptimeMillis();
        boolean screenMode = leftMode == RgbControl.MODE_SCREEN
                || rightMode == RgbControl.MODE_SCREEN;
        if (!screenMode) {
            ScreenStream.stop();
        } else if (anyChanged || !started
                || (intent != null && ACTION_APPLY.equals(action))) {
            // A fresh SCREEN session (or a wake) gets one new chance at the
            // fast raw-frame stream even if an earlier attempt failed.
            ScreenStream.resetFailures();
            lastStreamAttempt = 0L;
        }
        if (linked && anyChanged) {
            // Linked sticks must animate in step; reset both phases when
            // either side adopts a new mode.
            leftStart = now;
            rightStart = now;
        } else {
            if (leftChanged || !started) leftStart = now;
            if (rightChanged || !started) rightStart = now;
        }
        if (anyChanged || !started) {
            // Only touch the enable when the service or a mode actually
            // changes. A redundant enable write during wake made the LEDs blink.
            RgbControl.setEnabled(leftOn, rightOn);
            started = true;
        }
        if (!foreground) {
            if (!ServiceNotifications.hosted()) {
                startForeground(NOTIFICATION_ID, notification());
            }
            foreground = true;
        } else {
            ServiceNotifications.update(this, NOTIFICATION_ID, notification());
        }
        if (handler != null) {
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
        return START_NOT_STICKY;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running || handler == null) return;
            long now = SystemClock.uptimeMillis();
            if (wakeHoldUntil == Long.MAX_VALUE) {
                // Screen-off pause. Keep a slow poll so a missed wake event
                // cannot leave the animation stopped forever.
                PowerManager pm = (PowerManager) getSystemService(
                        Context.POWER_SERVICE);
                if (pm == null || !pm.isInteractive()) {
                    handler.postDelayed(this, 1000L);
                    return;
                }
                wakeHoldUntil = 0L;
                reapply(getApplicationContext());
            }
            if (now < wakeHoldUntil) {
                // Let the panel finish its wake write, then resume even if the
                // scheduled wake callback was lost.
                handler.postDelayed(this, Math.min(100L, wakeHoldUntil - now));
                return;
            }
            long leftElapsed = now - leftStart;
            long rightElapsed = now - rightStart;
            long strobeInterval = Math.max(35L, 140L * 100L / speed);
            int effectiveLeft = brightness;
            int effectiveRight = brightness;
            int outLeft = leftColor;
            int outRight = rightColor;

            if (leftMode == RgbControl.MODE_SCREEN
                    || rightMode == RgbControl.MODE_SCREEN) {
                if (!ScreenStream.isActive() && !streamStarting
                        && now - lastStreamAttempt >= 5000L) {
                    lastStreamAttempt = now;
                    streamStarting = true;
                    // PServer.exec() can block for a moment while the
                    // screenrecord helper starts. Never do that on the control
                    // loop: it delayed the first duty write and left the LEDs
                    // showing the previous colour for about a second.
                    final Context app = getApplicationContext();
                    new Thread(new Runnable() {
                        @Override public void run() {
                            ScreenStream.start(app, streamListener);
                            if (handler != null) {
                                handler.post(new Runnable() {
                                    @Override public void run() {
                                        streamStarting = false;
                                        if (!running || (leftMode != RgbControl.MODE_SCREEN
                                                && rightMode != RgbControl.MODE_SCREEN)) {
                                            ScreenStream.stop();
                                        }
                                    }
                                });
                            }
                        }
                    }, "rgb-stream-start").start();
                }
                sampleAmbient(now);
                blendAmbient();
            }

            if (leftMode == RgbControl.MODE_BREATH) {
                effectiveLeft = Math.max(1, Math.round(brightness
                        * RgbControl.breathFactor(leftElapsed * speed / 100L) / 100f));
            } else if (leftMode == RgbControl.MODE_RAINBOW) {
                outLeft = RgbControl.rainbowColor(leftElapsed * speed / 100L);
            } else if (leftMode == RgbControl.MODE_STROBE) {
                if ((leftElapsed / strobeInterval) % 2L != 0L) outLeft = 0;
            } else if (leftMode == RgbControl.MODE_MULTI) {
                outLeft = RgbControl.multiColor(
                        leftElapsed * speed / 100L, leftHue, 0);
            } else if (leftMode == RgbControl.MODE_SCREEN) {
                outLeft = ambientLeft;
            }

            if (rightMode == RgbControl.MODE_BREATH) {
                effectiveRight = Math.max(1, Math.round(brightness
                        * RgbControl.breathFactor(rightElapsed * speed / 100L) / 100f));
            } else if (rightMode == RgbControl.MODE_RAINBOW) {
                outRight = RgbControl.rainbowColor(rightElapsed * speed / 100L);
            } else if (rightMode == RgbControl.MODE_STROBE) {
                if ((rightElapsed / strobeInterval) % 2L != 0L) outRight = 0;
            } else if (rightMode == RgbControl.MODE_MULTI) {
                // The ring is a single RGB zone; the two sticks act as two
                // simultaneous colours when both run Multicolour.
                outRight = RgbControl.multiColor(rightElapsed * speed / 100L, rightHue,
                        leftMode == RgbControl.MODE_MULTI ? 120 : 0);
            } else if (rightMode == RgbControl.MODE_SCREEN) {
                outRight = ambientRight;
            }

            // Bake each stick's brightness into its colour so one pass can
            // paint different modes (a dim breathing left, a bright static
            // right) at the same time.
            if (leftMode == RgbControl.MODE_SCREEN
                    || rightMode == RgbControl.MODE_SCREEN) {
                if (now - lastPanelBrightnessAt >= 1000L) {
                    lastPanelBrightnessAt = now;
                    try {
                        panelBrightness = Math.max(1, Math.min(255,
                                Settings.System.getInt(getContentResolver(),
                                        Settings.System.SCREEN_BRIGHTNESS, 255)));
                    } catch (Throwable ignored) {
                    }
                }
            }
            float panel = panelBrightness / 255f;
            int screenBrightness = Math.max(1, Math.round(
                    brightness * panel * panel));
            int leftBrightness = leftMode == RgbControl.MODE_SCREEN
                    ? screenBrightness : effectiveLeft;
            int rightBrightness = rightMode == RgbControl.MODE_SCREEN
                    ? screenBrightness : effectiveRight;
            int litLeft = RgbControl.scaledColor(outLeft, 1f, leftBrightness);
            int litRight = RgbControl.scaledColor(outRight, 1f, rightBrightness);
            previewColor = litLeft;
            previewColorRight = litRight;
            previewActive = true;
            lastOutLeft = leftMode == RgbControl.MODE_OFF ? 0 : outLeft;
            lastOutRight = rightMode == RgbControl.MODE_OFF ? 0 : outRight;
            boolean leftOn = leftMode != RgbControl.MODE_OFF;
            boolean rightOn = rightMode != RgbControl.MODE_OFF;
            // Re-assert the enable with every frame: the panel/vendor wake
            // sequence can clear it after the first frame, which left the
            // animated modes dark.
            RgbControl.applyColorsLR(litLeft, litRight, 100, leftOn, rightOn);
            long frameMs;
            if (leftMode == RgbControl.MODE_STROBE
                    || rightMode == RgbControl.MODE_STROBE) {
                frameMs = strobeInterval;
            } else if (leftMode == RgbControl.MODE_BREATH
                    || rightMode == RgbControl.MODE_BREATH) {
                frameMs = 12L;
            } else if (leftMode == RgbControl.MODE_SCREEN
                    || rightMode == RgbControl.MODE_SCREEN
                    || leftMode == RgbControl.MODE_RAINBOW
                    || rightMode == RgbControl.MODE_RAINBOW
                    || leftMode == RgbControl.MODE_MULTI
                    || rightMode == RgbControl.MODE_MULTI) {
                // 60 fps keeps fast hue cycles and screen-follow gliding
                // instead of stepping between large colour jumps.
                frameMs = 16L;
            } else {
                frameMs = 70L;
            }
            long work = SystemClock.uptimeMillis() - now;
            handler.postDelayed(this, Math.max(1L, frameMs - work));
        }
    };

    private static boolean isDark(int color) {
        return Math.max(Color.red(color),
                Math.max(Color.green(color), Color.blue(color))) < 12;
    }

    private static float luminance(int color) {
        return 0.2126f * linear(Color.red(color))
                + 0.7152f * linear(Color.green(color))
                + 0.0722f * linear(Color.blue(color));
    }

    private static float linear(int channel) {
        float c = channel / 255f;
        return c <= 0.04045f ? c / 12.92f
                : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
    }

    private void blendAmbient() {
        // A critically damped spring keeps colour in motion between the 5 Hz
        // screen samples. Unlike a fixed per-frame mix it has no hard snap,
        // so even the fastest setting glides instead of stepping.
        long now = SystemClock.uptimeMillis();
        long elapsed = lastAmbientTick == 0L ? 16L : now - lastAmbientTick;
        lastAmbientTick = now;
        float dt = Math.max(0.008f, Math.min(0.080f, elapsed / 1000f));
        float t = Math.max(0f, Math.min(1f, (speed - 10f) / 290f));
        // ~1.1 s settle at the slow end, ~0.22 s at maximum.
        float omega = 3.5f + 14.5f * t;
        if (ambientTargetLeft != 0) {
            float target = luminance(ambientTargetLeft);
            float current = leftSpring.luminance();
            float sideOmega = target - current > 0.06f
                    ? Math.max(omega, 32f) : omega;
            leftSpring.update(ambientTargetLeft, sideOmega, dt);
            ambientLeft = leftSpring.color();
        }
        if (ambientTargetRight != 0) {
            float target = luminance(ambientTargetRight);
            float current = rightSpring.luminance();
            float sideOmega = target - current > 0.06f
                    ? Math.max(omega, 32f) : omega;
            rightSpring.update(ambientTargetRight, sideOmega, dt);
            ambientRight = rightSpring.color();
        }
    }

    /** Exact critically damped spring per colour channel, no overshoot. */
    private static final class AmbientSpring {
        private float r, g, b;
        private float vr, vg, vb;

        void snap(int color) {
            r = Color.red(color);
            g = Color.green(color);
            b = Color.blue(color);
            vr = vg = vb = 0f;
        }

        void update(int target, float omega, float dt) {
            float tr = Color.red(target);
            float tg = Color.green(target);
            float tb = Color.blue(target);
            float e = (float) Math.exp(-omega * dt);
            float d = r - tr;
            float c = vr + omega * d;
            r = tr + (d + c * dt) * e;
            vr = (c - omega * (d + c * dt)) * e;
            d = g - tg;
            c = vg + omega * d;
            g = tg + (d + c * dt) * e;
            vg = (c - omega * (d + c * dt)) * e;
            d = b - tb;
            c = vb + omega * d;
            b = tb + (d + c * dt) * e;
            vb = (c - omega * (d + c * dt)) * e;
        }

        float luminance() {
            return 0.2126f * linear(r) + 0.7152f * linear(g)
                    + 0.0722f * linear(b);
        }

        private static float linear(float value) {
            float c = Math.max(0f, Math.min(255f, value)) / 255f;
            return c <= 0.04045f ? c / 12.92f
                    : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
        }

        int color() {
            return Color.rgb(channel(r), channel(g), channel(b));
        }

        private static int channel(float value) {
            return Math.max(0, Math.min(255, Math.round(value)));
        }
    }

    private void sampleAmbient(long now) {
        if (ScreenStream.isActive()
                || ambientSampling || now < ambientSettleUntil
                || now - lastAmbientSample < 200L) return;
        lastAmbientSample = now;
        ambientSampling = true;
        new Thread(new Runnable() {
            @Override public void run() {
                final int[] sampled = ScreenAmbient.sampleLR(
                        getApplicationContext());
                if (handler != null) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            ambientSampling = false;
                            if (!running || sampled == null) return;
                            if (leftMode == RgbControl.MODE_SCREEN
                                    && sampled[0] != 0) {
                                ambientTargetLeft = sampled[0];
                            }
                            if (rightMode == RgbControl.MODE_SCREEN
                                    && sampled[1] != 0) {
                                ambientTargetRight = sampled[1];
                            }
                        }
                    });
                } else {
                    ambientSampling = false;
                }
            }
        }, "rgb-ambient").start();
    }


    private static int blend(int from, int to, float amount) {
        float f = Math.max(0f, Math.min(1f, amount));
        int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * f);
        int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * f);
        int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f);
        return Color.rgb(r, g, b);
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, RgbActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, RgbService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_apps)
                .setContentTitle(Loc.s(this, "Pavo RGB"))
                .setContentText(modeSummary() + " · " + Loc.s(this, "joystick lighting"))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_apps),
                        "STOP", stop).build());
        return b.build();
    }

    private String modeSummary() {
        String l = Loc.s(this, modeName(leftMode));
        String r = Loc.s(this, modeName(rightMode));
        return l.equals(r) ? l : l + " + " + r;
    }


    static String modeName(int mode) {
        switch (mode) {
            case RgbControl.MODE_BREATH: return "Breathing";
            case RgbControl.MODE_RAINBOW: return "Rainbow";
            case RgbControl.MODE_STROBE: return "Strobe";
            case RgbControl.MODE_MULTI: return "Multicolor";
            case RgbControl.MODE_SCREEN: return "Screen";
            case RgbControl.MODE_STATIC: return "Static";
            default: return "Off";
        }
    }


    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        ScreenStream.stop();
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (Throwable ignored) {
            }
            screenReceiver = null;
        }
        previewActive = false;
        previewColor = 0;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        foreground = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
