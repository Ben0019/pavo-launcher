package com.ben.pavo;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Temperature-to-duty curve shared by the fan app and its background service. */
final class FanCurve {
    static final String DEFAULT = "30:0,35:0,40:0,45:0,50:12,55:20,60:30,"
            + "65:42,70:55,75:68,80:82,85:93,90:100,95:100,100:100";

    /**
     * Default Odin stock fan curve from the vendor settings app (0:20, 25:20,
     * 45:20, 65:45, 85:70, 105:100), sampled onto the 30-100 C editor range.
     * Replaced at runtime by the curve stored in the user's Odin settings when
     * it can be read through PServer.
     */
    static final String STOCK_DEFAULT = "30:20,35:20,40:20,45:20,50:26,55:33,"
            + "60:39,65:45,70:51,75:58,80:64,85:70,90:78,95:85,100:93";

    /** Kept for older call sites; the representative SMART curve is the stock curve. */
    static final String SMART = STOCK_DEFAULT;

    private static final String VENDOR_STOCK_DEFAULT =
            "0:20,25:20,45:20,65:45,85:70,105:100";
    private static volatile String systemStockCurveCache = STOCK_DEFAULT;
    private static volatile long systemStockCheckedAt;
    private static volatile boolean systemStockLoaded;

    /**
     * Low-noise curves for the three Performance Tuner underclocks. The
     * eight-thread probe held roughly 60 °C on all three at 10-18 % duty, so
     * each preset stays quiet through its own sustained peak and only ramps
     * above it. The deeper the underclock, the longer it stays quiet.
     */
    static final String SMALL = "30:0,35:0,40:0,45:0,50:8,55:11,60:14,"
            + "65:20,70:30,75:40,80:46,85:56,88:66,90:76,92:88,94:100,"
            + "95:100,100:100";
    static final String MEDIUM = "30:0,35:0,40:0,45:0,50:5,55:8,60:11,"
            + "65:16,70:23,75:33,80:45,85:58,88:68,90:78,92:90,94:100,"
            + "95:100,100:100";
    static final String LARGE = "30:0,35:0,40:0,45:0,50:5,55:7,57:10,"
            + "60:15,65:17,67:19,70:21,75:30,77:36,80:44,85:56,87:66,"
            + "90:78,92:90,94:100,95:100,100:100";

    /** The factory curves were tuned against the Odin 3's 95 C passive trip. */
    private static final float REFERENCE_TRIP_C = 95f;
    private static volatile float tripC = -1f;
    private static final String[] AUTO = new String[3];
    private static float autoTrip = -1f;

    /** Fixed low-noise curve for a performance-preset fan mode, or null. */
    static String factoryPreset(int mode) {
        if (mode == FanProfile.MODE_SMALL) return SMALL;
        if (mode == FanProfile.MODE_MEDIUM) return MEDIUM;
        if (mode == FanProfile.MODE_LARGE) return LARGE;
        return null;
    }

    static boolean isPresetMode(int mode) {
        return factoryPreset(mode) != null;
    }

    /** Saved preset curve, falling back to the device-calibrated default. */
    static String presetCurve(Prefs prefs, int mode) {
        if (factoryPreset(mode) == null) return null;
        String saved = prefs == null ? null : prefs.fanPresetCurve(mode);
        if (saved != null && !saved.isEmpty()) return saved;
        return calibratedPreset(mode);
    }

    /** The user's editable CUSTOM preset curve. */
    static String customCurve(Prefs prefs) {
        String saved = prefs == null ? null : prefs.fanCurve();
        if (saved == null || saved.trim().isEmpty()) return DEFAULT;
        return ensureTerminal(saved);
    }

    /** Curves driven by Pavo's duty controller; null means firmware-owned STOCK. */
    static String managedCurve(Prefs prefs, int mode) {
        if (mode == PerfTuner.FAN_HIGH) return flat(100);
        if (mode == FanProfile.MODE_HOLD) {
            int target = prefs == null ? 65 : prefs.fanHoldTargetC();
            int duty = prefs == null ? 100 : prefs.fanHoldDuty();
            return holdServiceCurve(prefs, target, duty);
        }
        if (mode == FanProfile.MODE_CUSTOM) return customCurve(prefs);
        if (mode == PerfTuner.FAN_SMART) {
            return prefs != null && prefs.hasFanStockCurve() ? stockCurve(prefs) : null;
        }
        return presetCurve(prefs, mode);
    }

    /**
     * STOCK preset curve: a saved Pavo STOCK edit wins, otherwise the curve
     * read from the Odin settings app or its factory default.
     */
    static String stockCurve(Prefs prefs) {
        String override = prefs == null ? null : prefs.fanStockCurve();
        if (override != null && !override.isEmpty()) return ensureTerminal(override);
        return systemStockCurveCache;
    }

    static String systemStockCurve() {
        return systemStockCurveCache;
    }

    /**
     * Reads Odin Settings > Fan speed control curve through PServer. Returns
     * true when the curve changed. Runs on a worker thread; throttled so the
     * fan screen can call it from its poll loop.
     */
    static boolean refreshSystemStockCurve(Context context) {
        long now = SystemClock.uptimeMillis();
        if (systemStockLoaded && now - systemStockCheckedAt < 30_000L) return false;
        systemStockCheckedAt = now;
        if (!PServer.available()) return false;
        String xml = PServer.exec(
                "cat /data/user/0/com.odin.settings/shared_prefs/config.xml"
                        + " 2>/dev/null", 1500L);
        String parsed = vendorStockCurveFromXml(xml);
        systemStockLoaded = true;
        if (parsed == null) return false;
        boolean changed = !parsed.equals(systemStockCurveCache);
        if (changed) systemStockCurveCache = parsed;
        return changed;
    }

    /** Parses the Gson curve JSON stored in Odin Settings' config.xml. */
    static String vendorStockCurveFromXml(String xml) {
        if (xml == null || xml.isEmpty()) return null;
        Matcher m = Pattern.compile(
                "<string[^>]*name=[\"']fan_temp_control_curve_point_key[\"'][^>]*>(.*?)</string>",
                Pattern.DOTALL).matcher(xml);
        if (!m.find()) return null;
        String json = unescapeXml(m.group(1));
        Matcher obj = Pattern.compile("\\{[^{}]*\\}").matcher(json);
        List<int[]> points = new ArrayList<>();
        Pattern a = Pattern.compile("\"a\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
        Pattern b = Pattern.compile("\"b\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
        while (obj.find()) {
            String one = obj.group();
            Matcher ma = a.matcher(one);
            Matcher mb = b.matcher(one);
            if (!ma.find() || !mb.find()) continue;
            try {
                float t = Float.parseFloat(ma.group(1));
                int d = clamp(Math.round(Float.parseFloat(mb.group(1))), 0, 100);
                points.add(new int[]{Math.round(t), d});
            } catch (Throwable ignored) {
            }
        }
        return sampleVendorPoints(points);
    }

    /** Samples Odin's multi-point stock curve into the 30-100 C editor grid. */
    static String sampleVendorPoints(List<int[]> raw) {
        if (raw == null || raw.size() < 2) return null;
        int maxTemp = Integer.MIN_VALUE;
        for (int[] p : raw) maxTemp = Math.max(maxTemp, p[0]);
        boolean fahrenheit = maxTemp > 140;
        TreeMap<Integer, Integer> byTemp = new TreeMap<>();
        for (int[] p : raw) {
            int t = p[0];
            if (fahrenheit) t = Math.round((t - 32) * 5f / 9f);
            int d = clamp(p[1], 0, 100);
            Integer old = byTemp.get(t);
            if (old == null || d > old) byTemp.put(t, d);
        }
        if (byTemp.size() < 2) return null;
        List<int[]> points = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : byTemp.entrySet()) {
            points.add(new int[]{e.getKey(), e.getValue()});
        }
        StringBuilder out = new StringBuilder();
        for (int t = 30; t <= 100; t += 5) {
            if (out.length() > 0) out.append(',');
            out.append(t).append(':').append(rawDutyAt(points, t));
        }
        return out.toString();
    }

    private static int rawDutyAt(List<int[]> points, float temp) {
        if (temp <= points.get(0)[0]) return points.get(0)[1];
        for (int i = 1; i < points.size(); i++) {
            int[] a = points.get(i - 1);
            int[] b = points.get(i);
            if (temp <= b[0]) {
                if (b[0] <= a[0]) return b[1];
                float f = (temp - a[0]) / (float) (b[0] - a[0]);
                return clamp(Math.round(a[1] + (b[1] - a[1]) * f), 0, 100);
            }
        }
        return points.get(points.size() - 1)[1];
    }

    private static String unescapeXml(String value) {
        if (value == null) return "";
        return value.replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    /** Shift the factory curve so its 95 C anchor follows this device's trip. */
    private static synchronized String calibratedPreset(int mode) {
        int index = mode == FanProfile.MODE_SMALL ? 0
                : mode == FanProfile.MODE_MEDIUM ? 1 : 2;
        float trip = deviceTripC();
        if (trip != autoTrip) {
            float delta = trip - REFERENCE_TRIP_C;
            AUTO[0] = adapt(SMALL, delta);
            AUTO[1] = adapt(MEDIUM, delta);
            AUTO[2] = adapt(LARGE, delta);
            autoTrip = trip;
        }
        String curve = AUTO[index];
        return curve == null ? factoryPreset(mode) : curve;
    }

    private static String adapt(String curve, float deltaC) {
        if (Math.abs(deltaC) < 1f) return curve;
        TreeMap<Integer, Integer> shifted = new TreeMap<>();
        for (int[] point : points(curve)) {
            int t = clamp(Math.round(point[0] + deltaC), 30, 100);
            Integer old = shifted.get(t);
            if (old == null || point[1] > old) shifted.put(t, point[1]);
        }
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : shifted.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue());
        }
        return ensureTerminal(b.toString());
    }

    /**
     * Lowest CPU/GPU passive throttle trip exposed by the kernel, or the Odin
     * default. Mainline thermal drivers also bind pwm-fan cooling steps at
     * 50-85 C to these zones; those are fan speeds, not the throttle anchor,
     * so they must not shift the preset curves.
     */
    static float deviceTripC() {
        float cached = tripC;
        if (cached > 0f) return cached;
        float best = 0f;
        File[] zones = new File("/sys/class/thermal").listFiles();
        if (zones != null) {
            for (File zone : zones) {
                String type = readWord(new File(zone, "type"));
                if (type == null) continue;
                String t = type.toLowerCase(Locale.US);
                if (!(t.startsWith("cpu-") || t.startsWith("cpuss-")
                        || t.contains("gpu"))) {
                    continue;
                }
                java.util.Set<Integer> fanTrips = fanTripPoints(zone);
                File[] files = zone.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    String name = f.getName();
                    if (!name.startsWith("trip_point_") || !name.endsWith("_temp")) {
                        continue;
                    }
                    int idx;
                    try {
                        idx = Integer.parseInt(name.substring(
                                "trip_point_".length(),
                                name.length() - "_temp".length()));
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (fanTrips.contains(idx)) continue;
                    String tripType = readWord(new File(zone,
                            "trip_point_" + idx + "_type"));
                    if (tripType != null
                            && !tripType.toLowerCase(Locale.US).contains("passive")) {
                        continue;
                    }
                    float value = readTempC(f);
                    if (value >= 60f && value <= 120f
                            && (best <= 0f || value < best)) {
                        best = value;
                    }
                }
            }
        }
        if (best <= 0f) best = REFERENCE_TRIP_C;
        tripC = best;
        return best;
    }

    /** Trip indices bound to a pwm-fan cooling device in this thermal zone. */
    private static java.util.Set<Integer> fanTripPoints(File zone) {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        for (int i = 0; i < 32; i++) {
            File trip = new File(zone, "cdev" + i + "_trip_point");
            if (!trip.isFile()) continue;
            String ctype = readWord(new File(zone, "cdev" + i + "/type"));
            if (ctype == null || !ctype.toLowerCase(Locale.US).contains("fan")) {
                continue;
            }
            String idx = readWord(trip);
            if (idx == null) continue;
            try {
                out.add(Integer.parseInt(idx.trim()));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String readWord(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] data = new byte[96];
            int n = in.read(data);
            return n <= 0 ? null : new String(data, 0, n).trim();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static float readTempC(File file) {
        String text = readWord(file);
        if (text == null || text.isEmpty()) return 0f;
        try {
            return Float.parseFloat(text.trim()) / 1000f;
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private FanCurve() {}

    /** Pick the temperature that drives the curve: CPU, GPU, or the hotter one. */
    static float sourceTemp(float cpu, float gpu, int source) {
        if (source == 0) return cpu > 0f ? cpu : gpu;
        if (source == 1) return gpu > 0f ? gpu : cpu;
        return Math.max(cpu, gpu);
    }

    /** One-sided target curve: the chosen duty at the target, guard above. */
    static String holdCurve(float targetC) {
        return holdCurve(targetC, 100);
    }

    static String holdCurve(float targetC, int dutyPct) {
        int t = clamp(Math.round(targetC), 45, 85);
        int d = clamp(dutyPct, 10, 100);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        // Nine points from target-15 to the hold point, so the approach to the
        // hold point can be edited in fine steps rather than four coarse ones.
        int[] offsets = {15, 12, 9, 7, 5, 3, 2, 1, 0};
        for (int offset : offsets) {
            map.put(t - offset, holdDutyAt(offset, d));
        }
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue());
        }
        return b.toString();
    }

    /** Piecewise shape from no fan at target-15 to the chosen duty at target. */
    private static int holdDutyAt(int offset, int duty) {
        if (offset >= 15) return 0;
        if (offset >= 10) {
            return Math.round(duty * 0.10f * (15 - offset) / 5f);
        }
        if (offset >= 5) {
            return Math.round(duty * (0.10f + 0.25f * (10 - offset) / 5f));
        }
        if (offset >= 2) {
            return Math.round(duty * (0.35f + 0.40f * (5 - offset) / 3f));
        }
        if (offset == 1) return Math.round(duty * 0.875f);
        return duty;
    }

    /** Saved custom HOLD curve, or the generated curve ending at the target. */
    static String holdCurve(Prefs prefs, float targetC, int dutyPct) {
        String saved = prefs == null ? null : prefs.fanHoldCurve();
        if (saved != null && !saved.isEmpty()) return saved;
        return holdCurve(targetC, dutyPct);
    }

    /**
     * Flat HOLD curve: the fan simply runs at the chosen hold speed, and only
     * climbs above the target (5 points per °C) as a guard. The old approach
     * ramp meant low temperatures kept the fan well under the set speed.
     */
    /** Graph-only HOLD shape: a flat line ending at the hold point, no guard. */
    static String holdDisplayCurve(float targetC, int dutyPct) {
        int t = clamp(Math.round(targetC), 30, 95);
        int d = clamp(dutyPct, 0, 100);
        int start = Math.max(30, t - 15);
        if (start >= t) return t + ":" + d;
        return start + ":" + d + "," + t + ":" + d;
    }

    static String holdFlatCurve(float targetC, int dutyPct) {
        int t = clamp(Math.round(targetC), 30, 95);
        int d = clamp(dutyPct, 0, 100);
        java.util.TreeMap<Integer, Integer> map = new java.util.TreeMap<>();
        map.put(Math.max(30, t - 15), d);
        for (int dt = 0; dt <= 25; dt++) {
            int temp = t + dt;
            if (temp > 100) break;
            int duty = dt == 0 ? d : Math.min(100, d + dt * 5);
            map.put(temp, duty);
        }
        StringBuilder b = new StringBuilder();
        for (java.util.Map.Entry<Integer, Integer> e : map.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue());
        }
        return ensureTerminal(b.toString());
    }

    /**
     * Hidden service curve for HOLD: flat at the set speed, with the guard
     * above the target.
     */
    static String holdServiceCurve(Prefs prefs, float targetC, int dutyPct) {
        return holdFlatCurve(targetC, dutyPct);
    }

    /** @deprecated kept for older callers that still build the ramp. */
    static String holdRampCurve(Prefs prefs, float targetC, int dutyPct) {
        String base = holdCurve(prefs, targetC, dutyPct);
        int t = clamp(Math.round(targetC), 45, 85);
        int d = clamp(dutyPct, 10, 100);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        for (int[] p : points(base)) {
            map.put(p[0], p[1]);
        }
        for (int dt = 1; dt <= 25; dt++) {
            int temp = t + dt;
            if (temp > 100) break;
            int guard = Math.min(100, d + Math.round(dt * 5f));
            Integer old = map.get(temp);
            if (old == null || guard > old) map.put(temp, guard);
        }
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue());
        }
        return ensureTerminal(b.toString());
    }

    /** Stretch the curve horizontally so its hold point lands on newTarget. */
    static String stretchCurve(String curve, int newTarget) {
        List<int[]> pts = points(curve);
        if (pts.isEmpty()) return curve;
        int anchor = 30;
        int oldTarget = pts.get(pts.size() - 1)[0];
        int target = clamp(newTarget, 45, 85);
        if (oldTarget <= anchor) return curve;
        float factor = (target - anchor) / (float) (oldTarget - anchor);
        TreeMap<Integer, Integer> map = new TreeMap<>();
        for (int[] p : pts) {
            int t = clamp(anchor + Math.round((p[0] - anchor) * factor), 30, 100);
            Integer old = map.get(t);
            if (old == null || p[1] > old) map.put(t, p[1]);
        }
        // Make sure the hold point itself lands exactly on the new target.
        map.put(target, pts.get(pts.size() - 1)[1]);
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue());
        }
        return b.toString();
    }

    /** Move every point by deltaC, keeping the edited shape around the hold. */
    static String shiftCurve(String curve, int deltaC) {
        TreeMap<Integer, Integer> map = new TreeMap<>();
        for (int[] p : points(curve)) {
            int t = clamp(p[0] + deltaC, 30, 100);
            Integer old = map.get(t);
            if (old == null || p[1] > old) map.put(t, p[1]);
        }
        StringBuilder b = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue());
        }
        return b.toString();
    }

    /** Change only the final (hold) point's duty. */
    static String setLastDuty(String curve, int duty) {
        List<int[]> pts = points(curve);
        if (pts.isEmpty()) return curve;
        int[] last = pts.get(pts.size() - 1);
        last[1] = clamp(duty, 0, 100);
        return serialize(pts);
    }

    /** Scale every point's duty, keeping the curve's shape. */
    static String scaleDuties(String curve, float factor) {
        List<int[]> pts = points(curve);
        for (int[] p : pts) {
            p[1] = clamp(Math.round(p[1] * factor), 0, 100);
        }
        return serialize(pts);
    }

    /** 15 control points at 5 °C intervals at one duty level. */
    static String flat(int duty) {        int d = clamp(duty, 0, 100);
        StringBuilder b = new StringBuilder();
        for (int t = 30; t <= 100; t += 5) {
            if (b.length() > 0) b.append(',');
            b.append(t).append(':').append(d);
        }
        return b.toString();
    }

    static List<int[]> points(String curve) {
        List<int[]> out = new ArrayList<>();
        if (curve == null) curve = DEFAULT;
        String[] parts = curve.split(",");
        for (String part : parts) {
            String[] pair = part.trim().split(":");
            if (pair.length != 2) continue;
            try {
                int t = clamp(Math.round(Float.parseFloat(pair[0])), 30, 100);
                int d = clamp(Math.round(Float.parseFloat(pair[1])), 0, 100);
                out.add(new int[]{t, d});
            } catch (Throwable ignored) {
            }
        }
        if (out.isEmpty()) {
            parts = DEFAULT.split(",");
            for (String part : parts) {
                String[] pair = part.split(":");
                out.add(new int[]{Integer.parseInt(pair[0]), Integer.parseInt(pair[1])});
            }
        }
        out.sort(Comparator.comparingInt(a -> a[0]));
        return out;
    }

    /** Re-sample a curve at 5 °C intervals, preserving its approximate shape. */
    static String densify(String curve) {
        StringBuilder b = new StringBuilder();
        for (int t = 30; t <= 100; t += 5) {
            int d = clamp(Math.round(dutyAt(curve, t) / 5f) * 5, 0, 100);
            if (b.length() > 0) b.append(',');
            b.append(t).append(':').append(d);
        }
        return b.toString();
    }

    /** Ensure the graph always has a handle on the 100 °C end stop. */
    static String ensureTerminal(String curve) {
        List<int[]> pts = points(curve);
        if (pts.isEmpty()) return DEFAULT;
        int last = pts.get(pts.size() - 1)[0];
        if (last < 100) {
            pts.add(new int[]{100, pts.get(pts.size() - 1)[1]});
        }
        return serialize(pts);
    }

    static String serialize(List<int[]> points) {
        StringBuilder b = new StringBuilder();
        for (int[] p : points) {
            if (b.length() > 0) b.append(',');
            b.append(clamp(p[0], 30, 100)).append(':')
                    .append(clamp(p[1], 0, 100));
        }
        return b.toString();
    }

    static int dutyAt(String curve, float temperature) {
        List<int[]> points = points(curve);
        if (points.isEmpty()) return 50;
        if (temperature <= points.get(0)[0]) return points.get(0)[1];
        for (int i = 1; i < points.size(); i++) {
            int t0 = points.get(i - 1)[0], d0 = points.get(i - 1)[1];
            int t1 = points.get(i)[0], d1 = points.get(i)[1];
            if (temperature <= t1) {
                if (t1 <= t0) return d1;
                float f = (temperature - t0) / (float) (t1 - t0);
                return Math.round(d0 + (d1 - d0) * f);
            }
        }
        return points.get(points.size() - 1)[1];
    }

    static String formatTempDuty(int t, int d) {
        return String.format(Locale.US, "%d°:%d%%", t, d);
    }

    static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
