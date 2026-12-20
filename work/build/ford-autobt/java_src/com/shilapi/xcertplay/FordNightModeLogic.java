package com.shilapi.xcertplay;

import java.io.UnsupportedEncodingException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URLDecoder;
import java.util.Locale;

/**
 * Pure decision & protocol logic for SYNC+ CarPlay automatic day/night switching:
 * 1. Connected iPhone appearance override pushed over local HTTP (iOS Shortcuts).
 * 2. Real Android head-unit night mode (only when UI_MODE_NIGHT_YES, or UI_MODE_NIGHT_NO
 *    with UiModeManager in AUTO/CUSTOM mode).
 * 3. Astronomical NOAA sunrise/sunset computed from cached/live head-unit GPS location.
 * 4. Fallback clock schedule (18:30 - 06:30).
 */
public final class FordNightModeLogic {
    public static final int UI_MODE_NIGHT_MASK = 0x30;
    public static final int UI_MODE_NIGHT_NO = 0x10;
    public static final int UI_MODE_NIGHT_YES = 0x20;

    public static final int MODE_NIGHT_AUTO = 0;
    public static final int MODE_NIGHT_NO = 1;
    public static final int MODE_NIGHT_YES = 2;
    public static final int MODE_NIGHT_CUSTOM = 3;

    public static final int FALLBACK_SUNRISE_MINUTE = 6 * 60 + 30; // 06:30
    public static final int FALLBACK_SUNSET_MINUTE = 18 * 60 + 30; // 18:30
    public static final long DISCONNECT_KEEP_RECENT_OVERRIDE_MS = 15_000L;

    private FordNightModeLogic() {
    }

    public enum Source {
        PHONE,
        CAR,
        SUN,
        CLOCK
    }

    public enum PhoneOverride {
        NONE,
        LIGHT,
        DARK
    }

    public enum HttpAction {
        STATUS,
        SET_DARK,
        SET_LIGHT,
        CLEAR_OVERRIDE,
        BAD_REQUEST,
        NOT_FOUND
    }

    public static final class SunDay {
        public static final int KIND_NORMAL = 0;
        public static final int KIND_POLAR_DAY = 1;
        public static final int KIND_POLAR_NIGHT = 2;

        public final int kind;
        public final int sunriseMinute;
        public final int sunsetMinute;

        public SunDay(int kind, int sunriseMinute, int sunsetMinute) {
            this.kind = kind;
            this.sunriseMinute = sunriseMinute;
            this.sunsetMinute = sunsetMinute;
        }

        public boolean isNight(int minuteOfDay) {
            if (kind == KIND_POLAR_DAY) {
                return false;
            }
            if (kind == KIND_POLAR_NIGHT) {
                return true;
            }
            int m = normalizeMinute(minuteOfDay);
            int rise = normalizeMinute(sunriseMinute);
            int set = normalizeMinute(sunsetMinute);
            if (rise == set) {
                return false;
            }
            if (rise < set) {
                return m < rise || m >= set;
            }
            return m >= set && m < rise;
        }

        public String describe() {
            if (kind == KIND_POLAR_DAY) {
                return "polar-day";
            }
            if (kind == KIND_POLAR_NIGHT) {
                return "polar-night";
            }
            return formatMinute(sunriseMinute) + "-" + formatMinute(sunsetMinute);
        }
    }

    public static final class Decision {
        public final boolean dark;
        public final Source source;
        public final SunDay sun;

        public Decision(boolean dark, Source source, SunDay sun) {
            this.dark = dark;
            this.source = source;
            this.sun = sun;
        }
    }

    public static Decision decide(
            PhoneOverride phoneOverride,
            boolean rawSystemNight,
            int configUiMode,
            Integer uiModeManagerNightMode,
            int minuteOfDay,
            SunDay sunDay) {
        if (phoneOverride == PhoneOverride.DARK) {
            return new Decision(true, Source.PHONE, sunDay);
        }
        if (phoneOverride == PhoneOverride.LIGHT) {
            return new Decision(false, Source.PHONE, sunDay);
        }

        // Ford SYNC+ (Android 8.1) keeps Configuration.uiMode permanently locked to
        // UI_MODE_NIGHT_YES (dark automotive theme) even in broad daylight, so do not let
        // static Android uiMode hijack automatic switching; fall directly to SUN / CLOCK.
        if (sunDay != null) {
            return new Decision(sunDay.isNight(minuteOfDay), Source.SUN, sunDay);
        }

        int m = normalizeMinute(minuteOfDay);
        boolean clockNight = m < FALLBACK_SUNRISE_MINUTE || m >= FALLBACK_SUNSET_MINUTE;
        return new Decision(clockNight, Source.CLOCK, null);
    }

    public static boolean shouldClearPhoneOverrideOnDisconnect(
            long overrideSetElapsedMs,
            long nowElapsedMs) {
        if (overrideSetElapsedMs <= 0L) {
            return false;
        }
        long age = nowElapsedMs - overrideSetElapsedMs;
        return age < 0L || age >= DISCONNECT_KEEP_RECENT_OVERRIDE_MS;
    }

    public static SunDay computeSunDay(
            int year,
            int month1To12,
            int dayOfMonth,
            double latitudeDeg,
            double longitudeDeg,
            int tzOffsetMinutes) {
        if (Double.isNaN(latitudeDeg) || Double.isNaN(longitudeDeg)
                || latitudeDeg < -90.0d || latitudeDeg > 90.0d
                || longitudeDeg < -180.0d || longitudeDeg > 180.0d) {
            return null;
        }
        int y = year;
        int m = month1To12;
        if (m <= 2) {
            y--;
            m += 12;
        }
        int century = y / 100;
        int greg = 2 - century + (century / 4);
        double jd0 = Math.floor(365.25d * (y + 4716))
                + Math.floor(30.6001d * (m + 1))
                + dayOfMonth + greg - 1524.5d;

        Double rise = computeSolarEventLocalMinute(latitudeDeg, longitudeDeg, jd0, tzOffsetMinutes, true);
        Double set = computeSolarEventLocalMinute(latitudeDeg, longitudeDeg, jd0, tzOffsetMinutes, false);
        if (rise == null || set == null) {
            double noonJd = jd0 + ((720.0d - tzOffsetMinutes) / 1440.0d);
            double[] pos = solarPosition(noonJd);
            double decl = pos[0];
            double cosH = hourAngleCos(latitudeDeg, decl);
            boolean polarDay = cosH < -1.0d || (cosH <= 1.0d && latitudeDeg * decl > 0.0d);
            return new SunDay(polarDay ? SunDay.KIND_POLAR_DAY : SunDay.KIND_POLAR_NIGHT, 0, 0);
        }
        int riseMin = normalizeMinute((int) Math.round(rise.doubleValue()));
        int setMin = normalizeMinute((int) Math.round(set.doubleValue()));
        return new SunDay(SunDay.KIND_NORMAL, riseMin, setMin);
    }

    private static Double computeSolarEventLocalMinute(
            double latDeg,
            double lonDeg,
            double jd0,
            int tzOffsetMinutes,
            boolean sunrise) {
        double minutesUtc = 720.0d - tzOffsetMinutes;
        for (int i = 0; i < 3; i++) {
            double[] pos = solarPosition(jd0 + (minutesUtc / 1440.0d));
            double declDeg = pos[0];
            double eqTimeMin = pos[1];
            double cosH = hourAngleCos(latDeg, declDeg);
            if (cosH < -1.0d || cosH > 1.0d) {
                return null;
            }
            double haDeg = Math.toDegrees(Math.acos(cosH));
            if (!sunrise) {
                haDeg = -haDeg;
            }
            minutesUtc = 720.0d - 4.0d * (lonDeg + haDeg) - eqTimeMin;
        }
        return Double.valueOf(minutesUtc + tzOffsetMinutes);
    }

    private static double hourAngleCos(double latDeg, double declDeg) {
        double latRad = Math.toRadians(latDeg);
        double declRad = Math.toRadians(declDeg);
        return (Math.cos(Math.toRadians(90.833d)) / (Math.cos(latRad) * Math.cos(declRad)))
                - (Math.tan(latRad) * Math.tan(declRad));
    }

    /** Returns {declinationDeg, equationOfTimeMinutes}. */
    private static double[] solarPosition(double jd) {
        double t = (jd - 2451545.0d) / 36525.0d;
        double l0 = 280.46646d + t * (36000.76983d + 0.0003032d * t);
        l0 = l0 - Math.floor(l0 / 360.0d) * 360.0d;
        double ecc = 0.016708634d - t * (0.000042037d + 0.0000001267d * t);
        double mRad = Math.toRadians(357.52911d + t * (35999.05029d - 0.0001537d * t));
        double eqCenter = Math.sin(mRad) * (1.914602d - t * (0.004817d + 0.000014d * t))
                + Math.sin(2.0d * mRad) * (0.019993d - 0.000101d * t)
                + Math.sin(3.0d * mRad) * 0.000289d;
        double omegaRad = Math.toRadians(125.04d - 1934.136d * t);
        double lambdaRad = Math.toRadians(l0 + eqCenter - 0.00569d - 0.00478d * Math.sin(omegaRad));

        double sec = 21.448d - t * (46.815d + t * (0.00059d - 0.001813d * t));
        double obliq0 = 23.0d + (26.0d + (sec / 60.0d)) / 60.0d;
        double obliqRad = Math.toRadians(obliq0 + 0.00256d * Math.cos(omegaRad));

        double declDeg = Math.toDegrees(Math.asin(Math.sin(obliqRad) * Math.sin(lambdaRad)));
        double yTan = Math.tan(obliqRad / 2.0d);
        double y = yTan * yTan;
        double l0Rad = Math.toRadians(l0);
        double eqTimeRad = y * Math.sin(2.0d * l0Rad)
                - 2.0d * ecc * Math.sin(mRad)
                + 4.0d * ecc * y * Math.sin(mRad) * Math.cos(2.0d * l0Rad)
                - 0.5d * y * y * Math.sin(4.0d * l0Rad)
                - 1.25d * ecc * ecc * Math.sin(2.0d * mRad);
        double eqTimeMin = 4.0d * Math.toDegrees(eqTimeRad);
        return new double[]{declDeg, eqTimeMin};
    }

    public static HttpAction parseHttpRequest(String rawTarget, String body) {
        if (rawTarget == null || rawTarget.length() == 0) {
            return HttpAction.BAD_REQUEST;
        }
        String path = rawTarget;
        String query = "";
        int qIdx = rawTarget.indexOf('?');
        if (qIdx >= 0) {
            path = rawTarget.substring(0, qIdx);
            query = rawTarget.substring(qIdx + 1);
        }
        String normPath = path.trim().toLowerCase(Locale.ROOT);
        while (normPath.length() > 1 && normPath.endsWith("/")) {
            normPath = normPath.substring(0, normPath.length() - 1);
        }

        if ("/".equals(normPath) || "/status".equals(normPath) || "/night/status".equals(normPath)) {
            if (query.length() == 0 && (body == null || body.trim().length() == 0)) {
                return HttpAction.STATUS;
            }
            HttpAction fromParams = parseAppearanceFromQueryOrBody(query, body);
            return fromParams != null ? fromParams : HttpAction.STATUS;
        }
        if ("/dark".equals(normPath) || "/night/dark".equals(normPath)) {
            return HttpAction.SET_DARK;
        }
        if ("/light".equals(normPath) || "/day".equals(normPath) || "/night/light".equals(normPath) || "/night/day".equals(normPath)) {
            return HttpAction.SET_LIGHT;
        }
        if ("/auto".equals(normPath) || "/night/auto".equals(normPath) || "/night/clear".equals(normPath)) {
            return HttpAction.CLEAR_OVERRIDE;
        }
        if ("/night".equals(normPath) || "/appearance".equals(normPath) || "/theme".equals(normPath)) {
            HttpAction action = parseAppearanceFromQueryOrBody(query, body);
            return action != null ? action : HttpAction.BAD_REQUEST;
        }
        return HttpAction.NOT_FOUND;
    }

    private static HttpAction parseAppearanceFromQueryOrBody(String query, String body) {
        if (query != null && query.length() > 0) {
            String[] pairs = query.split("&");
            for (int i = 0; i < pairs.length; i++) {
                String pair = pairs[i];
                if (pair == null || pair.length() == 0) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String key;
                String val;
                if (eq >= 0) {
                    key = urlDecode(pair.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
                    val = urlDecode(pair.substring(eq + 1)).trim();
                } else {
                    key = "";
                    val = urlDecode(pair).trim();
                }
                if (key.length() == 0 || isAppearanceKey(key)) {
                    HttpAction parsed = parseAppearanceValue(val);
                    if (parsed != null) {
                        return parsed;
                    }
                }
            }
        }
        if (body != null && body.trim().length() > 0) {
            String trimmed = body.trim();
            HttpAction direct = parseAppearanceValue(trimmed);
            if (direct != null) {
                return direct;
            }
            // Handle form-encoded or simple JSON body such as {"appearance":"Dark"}
            if (trimmed.indexOf('=') >= 0 && trimmed.indexOf('{') < 0) {
                HttpAction fromForm = parseAppearanceFromQueryOrBody(trimmed, null);
                if (fromForm != null) {
                    return fromForm;
                }
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (containsAny(lower, "auto", "clear", "reset", "自动", "清除")) {
                return HttpAction.CLEAR_OVERRIDE;
            }
            if (containsAny(lower, "dark", "night", "true", "深色", "暗色", "夜间")) {
                return HttpAction.SET_DARK;
            }
            if (containsAny(lower, "light", "day", "false", "浅色", "亮色", "日间", "白天")) {
                return HttpAction.SET_LIGHT;
            }
        }
        return null;
    }

    private static boolean isAppearanceKey(String key) {
        return "appearance".equals(key)
                || "mode".equals(key)
                || "theme".equals(key)
                || "state".equals(key)
                || "dark".equals(key)
                || "night".equals(key)
                || "value".equals(key)
                || "a".equals(key)
                || "m".equals(key);
    }

    public static HttpAction parseAppearanceValue(String rawValue) {
        if (rawValue == null) {
            return null;
        }
        String v = rawValue.trim().toLowerCase(Locale.ROOT);
        if (v.length() == 0) {
            return null;
        }
        if ("auto".equals(v) || "clear".equals(v) || "reset".equals(v) || "sun".equals(v)
                || "default".equals(v) || "自动".equals(v) || "清除".equals(v)) {
            return HttpAction.CLEAR_OVERRIDE;
        }
        if ("1".equals(v) || "true".equals(v) || "yes".equals(v) || "on".equals(v)
                || "dark".equals(v) || "dark mode".equals(v) || "night".equals(v)
                || "深色".equals(v) || "深色模式".equals(v) || "深色外观".equals(v)
                || "暗色".equals(v) || "夜间".equals(v)) {
            return HttpAction.SET_DARK;
        }
        if ("0".equals(v) || "false".equals(v) || "no".equals(v) || "off".equals(v)
                || "light".equals(v) || "light mode".equals(v) || "day".equals(v)
                || "浅色".equals(v) || "浅色模式".equals(v) || "浅色外观".equals(v)
                || "亮色".equals(v) || "日间".equals(v) || "白天".equals(v)) {
            return HttpAction.SET_LIGHT;
        }
        if (containsAny(v, "dark", "night", "深色", "暗", "夜")) {
            return HttpAction.SET_DARK;
        }
        if (containsAny(v, "light", "day", "浅色", "亮", "白", "日间")) {
            return HttpAction.SET_LIGHT;
        }
        if (containsAny(v, "auto", "clear", "reset", "自动")) {
            return HttpAction.CLEAR_OVERRIDE;
        }
        return null;
    }

    private static boolean containsAny(String s, String... needles) {
        for (int i = 0; i < needles.length; i++) {
            if (s.indexOf(needles[i]) >= 0) {
                return true;
            }
        }
        return false;
    }

    public static String urlDecode(String s) {
        if (s == null || s.length() == 0) {
            return "";
        }
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    public static boolean isLocalOrPrivateAddress(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (addr instanceof Inet4Address && b != null && b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // 100.64.0.0/10 CGNAT sometimes used by hotspot/tethering stacks
            if (b0 == 100 && (b1 & 0xC0) == 64) {
                return true;
            }
        }
        if (addr instanceof Inet6Address && b != null && b.length == 16) {
            int b0 = b[0] & 0xFF;
            // fc00::/7 Unique Local Address
            if ((b0 & 0xFE) == 0xFC) {
                return true;
            }
        }
        return false;
    }

    public static int normalizeMinute(int minute) {
        return ((minute % 1440) + 1440) % 1440;
    }

    public static String formatMinute(int minute) {
        int m = normalizeMinute(minute);
        int hh = m / 60;
        int mm = m % 60;
        return String.format(Locale.US, "%02d:%02d", Integer.valueOf(hh), Integer.valueOf(mm));
    }
}
