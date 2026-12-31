package com.ben.pavo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.Choreographer;
import android.view.View;

import java.util.Locale;
import java.util.Random;

/** Stylised rear chassis with the live blower fan and top exhaust airflow. */
final class FanBackView extends View {
    private static final int ACCENT = 0xFF8BE9FF;
    private static final float W = 400f;
    private static final float H = 170f;
    private static final float FAN_CX = 272f;
    private static final float FAN_CY = 98f;
    private static final float FAN_R = 36f;
    private static final int MAX_PARTICLES = 48;
    private static final float[][] SCREWS = {{68, 39}, {202, 39}, {332, 39}, {68, 138},
            {120, 138}, {202, 138}, {332, 138}};

    private final Paint shell = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shellFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint detail = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blade = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint air = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint skyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wirePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final PorterDuffXfermode maskMode =
            new PorterDuffXfermode(PorterDuff.Mode.DST_IN);
    private final Path body = new Path();
    private final Path airPath = new Path();
    private final Path skyPath = new Path();
    private final Path clipPath = new Path();
    private final Path bladePath = new Path();
    private final RectF rect = new RectF();
    private final RectF clipRect = new RectF(
            FAN_CX - FAN_R, FAN_CY - FAN_R, FAN_CX + FAN_R, FAN_CY + FAN_R);
    private final RectF arc1 = new RectF(11, 58, 55, 134);
    private final RectF arc2 = new RectF(345, 58, 389, 134);
    private final RectF arc3 = new RectF(13, 72, 45, 124);
    private final RectF arc4 = new RectF(355, 72, 387, 124);
    private final RectF bodyRect = new RectF(-2.4f, -3.3f, 2.4f, 2.5f);
    private final Matrix glowMatrix = new Matrix();
    private final Particle[] particles = new Particle[MAX_PARTICLES];
    private final Random random = new Random(17);
    private RadialGradient glowGradient;
    private int glowGradientColor = -1;

    private int duty;
    private int rpm;
    private float cpuTemp;
    private float gpuTemp;
    private float angle;
    private float targetRpm;
    private float visualRpm;
    private int heatColor = ACCENT;
    private long lastFrame;
    private boolean attached;
    private boolean windowVisible = true;
    private boolean framePosted;
    private float emitAccumulator;
    private float gyroRoll;
    private float gyroPitch;
    private float gyroRollVelocity;
    private float lastGyroRoll;
    private float skydiverY = 92f;
    private float skydiverVelocity;
    private float skydiverTime;
    private float airflowLift;
    private final GyroTiltController gyro;
    private final String exhaustLabel;
    private final String fanLabel;
    private final String deviceName;
    private final String batteryLabel;
    private final float deviceNameSize;
    private final float baseTextSize;

    private final Runnable resumeFrame = new Runnable() {
        @Override
        public void run() {
            if (!attached || !windowVisible) return;
            if (!shouldAnimate()) {
                framePosted = false;
                return;
            }
            if (!Ui.onScreen(FanBackView.this)) {
                postDelayed(this, 500L);
                return;
            }
            if (!framePosted) {
                framePosted = true;
                Choreographer.getInstance().postFrameCallback(frame);
            }
        }
    };

    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            framePosted = false;
            if (!attached || !windowVisible) return;
            if (!Ui.onScreen(FanBackView.this)) {
                // Off-screen pages must not keep the launcher at 120 fps.
                lastFrame = 0L;
                removeCallbacks(resumeFrame);
                if (shouldAnimate()) postDelayed(resumeFrame, 500L);
                return;
            }
            if (lastFrame == 0L) {
                lastFrame = frameTimeNanos;
            } else {
                float dt = Math.min(0.05f, (frameTimeNanos - lastFrame) / 1_000_000_000f);
                lastFrame = frameTimeNanos;
                if (dt > 0f) advance(dt);
            }
            invalidate();
            if (attached && windowVisible && shouldAnimate() && !framePosted) {
                framePosted = true;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    private static final class Particle {
        boolean active;
        float x, y, vx, vy, life, size;
    }

    FanBackView(Context c) {
        this(c, true);
    }

    FanBackView(Context c, boolean allowTilt) {
        super(c);
        shell.setStyle(Paint.Style.STROKE);
        shell.setStrokeWidth(1.5f);
        shell.setColor(0xAAE6EDF5);
        shellFill.setStyle(Paint.Style.FILL);
        shellFill.setColor(0xFF0B0F14);
        inner.setStyle(Paint.Style.STROKE);
        inner.setStrokeWidth(1f);
        inner.setColor(0x557A8797);
        innerFill.setStyle(Paint.Style.FILL);
        innerFill.setColor(0xFF11161C);
        detail.setStyle(Paint.Style.STROKE);
        detail.setStrokeWidth(1f);
        detail.setColor(0x446C7785);
        text.setColor(0x88FFFFFF);
        baseTextSize = 6.5f;
        text.setTextSize(baseTextSize);
        blade.setStyle(Paint.Style.FILL);
        blade.setColor(0xFF2A323C);
        hub.setStyle(Paint.Style.FILL);
        hub.setColor(0xFFDDE4EA);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(2.2f);
        glow.setColor(ACCENT);
        glowFill.setStyle(Paint.Style.FILL);
        air.setStyle(Paint.Style.STROKE);
        air.setStrokeCap(Paint.Cap.ROUND);
        skyPaint.setStyle(Paint.Style.FILL);
        wirePaint.setStyle(Paint.Style.STROKE);
        wirePaint.setStrokeWidth(1.2f);
        maskPaint.setXfermode(maskMode);
        clipPath.addCircle(FAN_CX, FAN_CY, FAN_R - 1, Path.Direction.CW);
        float hubR = FAN_R * 0.34f;
        float r = FAN_R;
        bladePath.moveTo(hubR + 1f, 0f);
        bladePath.cubicTo(hubR + 5f, -1.8f, r - 9f, -5.4f, r - 1.5f, -2.4f);
        bladePath.cubicTo(r - 9f, 0.2f, hubR + 6f, 2.2f, hubR + 1f, 1.2f);
        bladePath.close();
        for (int i = 0; i < MAX_PARTICLES; i++) particles[i] = new Particle();
        exhaustLabel = Loc.s(c, "EXHAUST");
        fanLabel = Loc.s(c, "FAN");
        String name = DeviceProfile.get(c).name;
        deviceName = name == null ? "" : name.toUpperCase(Locale.US);
        float width = text.measureText(deviceName);
        deviceNameSize = width > 96f ? baseTextSize * 96f / width : baseTextSize;
        batteryLabel = preloadBatteryLabel(c);
        gyro = allowTilt ? new GyroTiltController(c, this) : null;
    }

    private static String preloadBatteryLabel(Context c) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(
                "/sys/class/power_supply/battery/charge_full_design")) {
            byte[] data = new byte[32];
            int n = in.read(data);
            if (n > 0) {
                long uah = Long.parseLong(new String(data, 0, n).trim());
                int mah = (int) Math.round(uah / 1000.0);
                if (mah > 0) return Loc.number(c, mah + "mAh");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == VISIBLE;
        if (gyro != null) {
            if (windowVisible) gyro.start();
            else gyro.stop();
        }
        if (!windowVisible) {
            stopFrames();
        } else {
            if (attached && shouldAnimate()) ensureAnimating();
            if (attached) invalidate();
        }
    }

    void setTelemetry(int rpm, int duty, float cpuTemp, float gpuTemp) {
        int nextRpm = Math.max(0, rpm);
        int nextDuty = Math.max(0, Math.min(100, duty));
        float nextCpu = Float.isFinite(cpuTemp) ? cpuTemp : 0f;
        float nextGpu = Float.isFinite(gpuTemp) ? gpuTemp : 0f;
        if (nextRpm == this.rpm && nextDuty == this.duty
                && nextCpu == this.cpuTemp && nextGpu == this.gpuTemp) {
            return;
        }
        this.rpm = nextRpm;
        this.duty = nextDuty;
        this.cpuTemp = nextCpu;
        this.gpuTemp = nextGpu;
        float measured = this.rpm > 0 ? this.rpm
                : (this.duty > 0 ? PerfTuner.estimatedRpm(this.duty) : 0f);
        targetRpm = measured;
        heatColor = HeatColor.ramp(HeatColor.fanSeverity(this.duty, this.rpm,
                Math.max(nextCpu, nextGpu)));
        if (attached && windowVisible && shouldAnimate()) {
            ensureAnimating();
        } else if (attached && windowVisible) {
            invalidate();
        }
    }

    private boolean shouldAnimate() {
        if (!attached || !windowVisible) return false;
        if (targetRpm > 0.5f || visualRpm > 0.5f) return true;
        if (duty > 0) return true;
        for (Particle p : particles) {
            if (p.active) return true;
        }
        if (Math.abs(airflowLift) > 0.01f) return true;
        if (Math.abs(skydiverVelocity) > 0.05f) return true;
        return skydiverY < 91.95f;
    }

    private void ensureAnimating() {
        if (!attached || !windowVisible || framePosted) return;
        if (!shouldAnimate()) return;
        if (!Ui.onScreen(this)) {
            removeCallbacks(resumeFrame);
            postDelayed(resumeFrame, 500L);
            return;
        }
        framePosted = true;
        lastFrame = 0L;
        Choreographer.getInstance().postFrameCallback(frame);
    }

    private void stopFrames() {
        if (framePosted) {
            framePosted = false;
            Choreographer.getInstance().removeFrameCallback(frame);
        }
        removeCallbacks(resumeFrame);
        lastFrame = 0L;
    }

    /** Responsive spin-up, inertial spin-down. */
    private void updateVisualRpm(float dt) {
        if (targetRpm > 0f && visualRpm <= 0.1f) {
            visualRpm = targetRpm;
            return;
        }
        float tau = targetRpm > visualRpm ? 0.10f : 1.0f;
        float alpha = 1f - (float) Math.exp(-dt / tau);
        visualRpm += (targetRpm - visualRpm) * alpha;
        if (targetRpm <= 0f && visualRpm < 30f) visualRpm = 0f;
    }

    /** Real revolutions per second, scaled down 20x for a readable animation. */
    private float visualRps() {
        return Math.max(0f, visualRpm / 1200f);
    }

    private static float clamp(float value, float limit) {
        return Math.max(-limit, Math.min(limit, value));
    }

    private float speedNorm() {
        float byRpm = visualRpm / 10000f;
        float byDuty = duty / 100f;
        return Math.max(0f, Math.min(1f, Math.max(byRpm, byDuty)));
    }

    private void advance(float dt) {
        updateVisualRpm(dt);
        if (gyro != null) {
            float roll = gyro.getRoll();
            float pitch = gyro.getPitch();
            float velocity = dt > 0f ? (roll - lastGyroRoll) / dt : 0f;
            velocity = clamp(velocity, 260f);
            gyroRollVelocity += (velocity - gyroRollVelocity)
                    * Math.min(1f, dt * 8f);
            gyroRoll = roll;
            gyroPitch = pitch;
            lastGyroRoll = roll;
        }
        float speed = speedNorm();
        skydiverTime += dt;
        boolean fanOff = isFanOff();
        float liftTarget = fanOff ? 0f : 1f;
        airflowLift += (liftTarget - airflowLift) * Math.min(1f, dt * 1.25f);
        if (Math.abs(airflowLift - liftTarget) < 0.002f) airflowLift = liftTarget;
        if (fanOff) {
            skydiverVelocity += 165f * dt;
            skydiverY += skydiverVelocity * dt;
            if (skydiverY >= 92f) {
                skydiverY = 92f;
                skydiverVelocity = 0f;
            }
        } else {
            // Low airflow rests on the fan face; only meaningful airflow
            // lifts the canopy back toward the exhaust vent.
            float flow = Math.max(0f, Math.min(1f, duty / 100f));
            float hoverY = 92f - 68f * flow * flow;
            float open = airflowLift * airflowLift * (3f - 2f * airflowLift);
            float targetY = 92f + (hoverY - 92f) * open;
            float liftAccel = (targetY - skydiverY) * 18f - skydiverVelocity * 6.5f;
            skydiverVelocity += liftAccel * dt;
            if (skydiverVelocity < -30f) skydiverVelocity = -30f;
            skydiverY = Math.max(15f, Math.min(92f,
                    skydiverY + skydiverVelocity * dt));
        }
        angle = (angle + dt * 360f * visualRps()) % 360f;
        boolean anyParticle = false;
        for (Particle p : particles) {
            if (p.active) {
                anyParticle = true;
                break;
            }
        }
        if (duty > 0 || visualRpm >= 40f || anyParticle) {
            emitAccumulator += dt * (2f + 40f * speed);
            int guard = 0;
            while (emitAccumulator >= 1f && guard++ < 8) {
                emitAccumulator -= 1f;
                emitParticle();
            }
            if (emitAccumulator > 8f) emitAccumulator = 0f;
        } else {
            emitAccumulator = 0f;
        }
        float sideForce = gyroRoll * 2.8f + gyroRollVelocity * 0.055f;
        float verticalForce = -gyroPitch * 0.90f;
        for (int i = 0; i < MAX_PARTICLES; i++) {
            Particle p = particles[i];
            if (!p.active) continue;
            p.vx += sideForce * dt;
            p.vy += verticalForce * dt;
            p.vx *= 0.997f;
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.life -= dt;
            if (p.life <= 0f || p.y < 15f || p.x < -10f || p.x > W + 10f) {
                p.active = false;
            }
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        windowVisible = getWindowVisibility() == VISIBLE;
        lastFrame = 0L;
        if (gyro != null && windowVisible) gyro.start();
        if (windowVisible && shouldAnimate()) ensureAnimating();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        stopFrames();
        if (gyro != null) gyro.stop();
        super.onDetachedFromWindow();
    }

    private void emitParticle() {
        if (duty <= 0 && visualRpm < 40f) return;
        Particle free = null;
        for (Particle p : particles) {
            if (!p.active) {
                free = p;
                break;
            }
        }
        if (free == null) return;
        free.active = true;
        float dx = (random.nextFloat() * 2f - 1f) * FAN_R * 0.88f;
        float dy = (float) Math.sqrt(Math.max(0f, FAN_R * FAN_R - dx * dx));
        free.x = FAN_CX + dx;
        free.y = FAN_CY - dy + 2f;
        float speed = 28f + 92f * speedNorm();
        free.vx = (random.nextFloat() - 0.5f) * 18f
                + gyroRoll * 0.75f + gyroRollVelocity * 0.025f;
        free.vy = -speed * (0.85f + random.nextFloat() * 0.3f);
        free.life = 1.2f + random.nextFloat() * 1.2f;
        free.size = 0.7f + random.nextFloat() * 1.1f;
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (getWidth() <= 0 || getHeight() <= 0) return;
        float s = Math.min(getWidth() / W, getHeight() / H);
        c.save();
        c.translate((getWidth() - W * s) / 2f,
                (getHeight() - H * s) / 2f);
        c.scale(s, s);
        text.setTextSize(baseTextSize);
        text.setColor(0x88FFFFFF);

        drawShell(c);
        drawBattery(c);
        drawVents(c);
        drawFan(c);
        drawAirflow(c);
        drawSkydiver(c);
        c.restore();
    }

    private boolean isFanOff() {
        return duty <= 0 && visualRpm < 50f;
    }

    private void drawSkydiver(Canvas c) {
        float speed = speedNorm();
        boolean fanOff = isFanOff();
        float x = FAN_CX + (float) Math.sin(skydiverTime * 1.7f) * 2.2f
                + gyroRoll * 0.9f;
        float y = skydiverY + (float) Math.sin(skydiverTime * 2.6f) * 0.55f;
        float canopyOpen = fanOff ? 0f : airflowLift;
        float canopyScale = 0.52f + 0.48f * canopyOpen
                * (0.70f + 0.30f * Math.min(1f, speed * 1.35f));
        float lean = gyroRoll * 0.35f + gyroRollVelocity * 0.008f
                + (float) Math.sin(skydiverTime * 0.7f) * 1.8f
                + (fanOff ? 14f : 0f);
        float kick = (float) Math.sin(skydiverTime * 6.2f) * (1f - speed * 0.45f);

        c.save();
        c.translate(x, y);
        c.rotate(lean);
        c.scale(1.25f, 1.25f);

        // Canopy.
        float cw = 12f * canopyScale;
        float ch = 9f * canopyScale;
        skyPaint.setStyle(Paint.Style.FILL);
        skyPaint.setColor(0xCC8BE9FF);
        skyPath.reset();
        skyPath.moveTo(-cw, -8f);
        skyPath.cubicTo(-cw * 0.72f, -8f - ch, cw * 0.72f, -8f - ch, cw, -8f);
        skyPath.cubicTo(cw * 0.48f, -6.6f, -cw * 0.48f, -6.6f, -cw, -8f);
        skyPath.close();
        c.drawPath(skyPath, skyPaint);
        skyPaint.setStyle(Paint.Style.STROKE);
        skyPaint.setStrokeWidth(0.7f);
        skyPaint.setColor(0xAAE8FBFF);
        c.drawPath(skyPath, skyPaint);

        // Suspension lines.
        skyPaint.setStrokeWidth(0.45f);
        skyPaint.setColor(0x774F9AB5);
        c.drawLine(-cw, -8f, -2.2f, -2.8f, skyPaint);
        c.drawLine(cw, -8f, 2.2f, -2.8f, skyPaint);
        c.drawLine(-cw * 0.42f, -8f - ch * 0.35f, -2.2f, -2.8f, skyPaint);
        c.drawLine(cw * 0.42f, -8f - ch * 0.35f, 2.2f, -2.8f, skyPaint);

        // Body, helmet, arms and legs.
        skyPaint.setStyle(Paint.Style.FILL);
        skyPaint.setColor(0xFFE8B88E);
        c.drawCircle(0f, -4.4f, 2.1f, skyPaint);
        skyPaint.setColor(0xE6F2F6F8);
        c.drawCircle(0f, -5.4f, 1.7f, skyPaint);
        skyPaint.setColor(0xEEF0A35E);
        c.drawRoundRect(bodyRect, 1.4f, 1.4f, skyPaint);
        skyPaint.setStyle(Paint.Style.STROKE);
        skyPaint.setStrokeWidth(0.9f);
        c.drawLine(-1.4f, -1.8f, -3.2f, -3.8f + kick, skyPaint);
        c.drawLine(1.4f, -1.8f, 3.2f, -3.8f - kick, skyPaint);
        c.drawLine(-0.9f, 1.5f, -2.0f, 5.0f + kick, skyPaint);
        c.drawLine(0.9f, 1.5f, 2.0f, 5.0f - kick, skyPaint);

        // Wind streaks around the canopy at high fan speed.
        if (speed > 0.35f && !fanOff && airflowLift > 0.55f) {
            skyPaint.setStrokeWidth(0.55f);
            skyPaint.setColor(HeatColor.withAlpha(0xC8EFFF, (int) (45 + speed * 80)));
            float streak = 5f + speed * 7f;
            c.drawLine(-cw - 3f, -9f, -cw - 1f, -9f - streak, skyPaint);
            c.drawLine(cw + 2f, -10f, cw + 4f, -10f - streak * 0.7f, skyPaint);
        }
        c.restore();
    }

    private void drawShell(Canvas c) {
        body.reset();
        body.moveTo(52, 18);
        body.lineTo(348, 18);
        body.quadTo(384, 18, 388, 52);
        body.lineTo(394, 112);
        body.quadTo(396, 158, 354, 160);
        body.lineTo(46, 160);
        body.quadTo(4, 158, 6, 112);
        body.lineTo(12, 52);
        body.quadTo(16, 18, 52, 18);
        body.close();
        c.drawPath(body, shellFill);
        c.drawPath(body, shell);

        rect.set(58, 30, 342, 148);
        c.drawRoundRect(rect, 10, 10, innerFill);
        c.drawRoundRect(rect, 10, 10, inner);

        c.drawArc(arc1, 100, 150, false, detail);
        c.drawArc(arc2, -70, 150, false, detail);
        c.drawArc(arc3, 90, 120, false, detail);
        c.drawArc(arc4, -30, 120, false, detail);

        for (float[] p : SCREWS) {
            c.drawCircle(p[0], p[1], 2.4f, detail);
            c.drawLine(p[0] - 1.2f, p[1] - 1.2f, p[0] + 1.2f, p[1] + 1.2f, detail);
        }
    }

    private void drawBattery(Canvas c) {
        rect.set(82, 52, 190, 136);
        c.drawRoundRect(rect, 4, 4, innerFill);
        c.drawRoundRect(rect, 4, 4, detail);
        c.drawLine(91, 77, 176, 77, detail);
        c.drawLine(91, 89, 146, 89, detail);
        c.drawLine(91, 101, 164, 101, detail);
        c.drawLine(91, 113, 130, 113, detail);
        text.setColor(0x88FFFFFF);
        if (batteryLabel != null) c.drawText(batteryLabel, 94, 66, text);
        text.setTextSize(deviceNameSize);
        c.drawText(deviceName, 94, 126, text);
        text.setTextSize(baseTextSize);
        wirePaint.setColor(0xFF9A3232);
        c.drawLine(190, 122, 222, 122, wirePaint);
        wirePaint.setColor(0xFF2B3A55);
        c.drawLine(190, 118, 222, 118, wirePaint);
    }

    private void drawVents(Canvas c) {
        rect.set(226, 31, 320, 46);
        c.drawRoundRect(rect, 3, 3, innerFill);
        for (int x = 231; x < 317; x += 4) {
            c.drawLine(x, 33, x, 44, detail);
        }
        text.setColor(0x88FFFFFF);
        c.drawText(exhaustLabel, 226, 25, text);
    }

    private void drawFan(Canvas c) {
        float cx = FAN_CX, cy = FAN_CY, r = FAN_R;
        float rotorX = clamp(gyroRoll * 0.20f + gyroRollVelocity * 0.012f, 2.4f);
        float rotorY = clamp(-gyroPitch * 0.14f, 1.8f);
        c.drawCircle(cx, cy, r + 7, innerFill);
        c.drawCircle(cx, cy, r + 7, inner);
        c.drawCircle(cx, cy, r, inner);

        // Mask the rotor with an antialiased circle. A hardware clipPath is not
        // antialiased, so clipping the blades directly left a stepped rim.
        int bladeLayer = c.saveLayer(clipRect, null);
        c.save();
        c.translate(cx + rotorX, cy + rotorY);
        c.rotate(angle);
        blade.setColor(HeatColor.mixColor(0xFF3B4653, heatColor, 0.16f));
        float hubR = r * 0.34f;
        int blades = 13;
        for (int i = 0; i < blades; i++) {
            c.save();
            c.rotate(i * 360f / blades);
            c.drawPath(bladePath, blade);
            c.restore();
        }
        c.restore();
        c.drawPath(clipPath, maskPaint);
        c.restoreToCount(bladeLayer);

        float hubX = cx + rotorX;
        float hubY = cy + rotorY;
        hub.setColor(HeatColor.mixColor(0xFF1B222B, heatColor, 0.10f));
        c.drawCircle(hubX, hubY, hubR, hub);
        hub.setColor(HeatColor.mixColor(0xFF39434F, heatColor, 0.12f));
        c.drawCircle(hubX, hubY, hubR * 0.74f, hub);
        c.drawCircle(hubX, hubY, hubR * 0.26f, inner);

        float speed = speedNorm();
        if (speed > 0.05f) {
            glow.setColor(HeatColor.withAlpha(heatColor, (int) (50 + 110 * speed)));
            glow.setStyle(Paint.Style.STROKE);
            glow.setStrokeWidth(1.8f);
            c.drawCircle(cx, cy, r + 3f, glow);
        }
        text.setColor(HeatColor.withAlpha(heatColor, 0xB0));
        c.drawText(fanLabel, cx - 8, cy + r + 14, text);
    }

    private void updateGlowGradient() {
        glowGradientColor = heatColor;
        glowGradient = new RadialGradient(0f, 0f, 52f,
                HeatColor.withAlpha(heatColor, 0x2A),
                HeatColor.withAlpha(heatColor, 0x00), Shader.TileMode.CLAMP);
    }

    private void drawAirflow(Canvas c) {
        float speed = speedNorm();
        air.setStyle(Paint.Style.STROKE);
        air.setStrokeCap(Paint.Cap.ROUND);
        air.setColor(heatColor);
        for (Particle p : particles) {
            if (!p.active) continue;
            float alpha = Math.max(0f, Math.min(1f, p.life));
            air.setAlpha((int) (20 + 110 * alpha * (0.25f + 0.75f * speed)));
            air.setStrokeWidth(p.size);
            airPath.reset();
            airPath.moveTo(p.x, p.y + 8f);
            airPath.cubicTo(p.x + 2.2f, p.y + 3.5f, p.x - 2.2f, p.y - 3.5f, p.x, p.y);
            c.drawPath(airPath, air);
        }
        if (speed > 0.02f || airflowLift > 0.02f) {
            float bend = gyroRoll * 1.5f + gyroRollVelocity * 0.04f;
            float glowX = FAN_CX + bend;
            float glowY = FAN_CY - FAN_R - 18f - gyroPitch * 1.2f;
            air.setStyle(Paint.Style.STROKE);
            air.setStrokeCap(Paint.Cap.ROUND);
            air.setStrokeWidth(11f);
            air.setColor(HeatColor.withAlpha(heatColor, 0x20));
            airPath.reset();
            airPath.moveTo(FAN_CX - 9f, FAN_CY - FAN_R + 1f);
            airPath.cubicTo(FAN_CX - 7f, FAN_CY - FAN_R - 20f + bend * 0.4f,
                    FAN_CX + bend * 0.8f, glowY + 12f,
                    FAN_CX + bend * 1.4f, 22f);
            c.drawPath(airPath, air);
            air.setStrokeWidth(2.5f);
            air.setColor(HeatColor.withAlpha(heatColor, 0x38));
            c.drawPath(airPath, air);

            if (glowGradient == null || glowGradientColor != heatColor) {
                updateGlowGradient();
            }
            glowMatrix.setTranslate(glowX, glowY);
            glowGradient.setLocalMatrix(glowMatrix);
            glowFill.setShader(glowGradient);
            glowFill.setAlpha((int) (60 + 140 * speed));
            c.drawCircle(glowX, glowY, 52f, glowFill);
        }
    }
}
