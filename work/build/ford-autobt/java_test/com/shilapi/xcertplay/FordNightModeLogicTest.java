package com.shilapi.xcertplay;

import java.net.InetAddress;

public final class FordNightModeLogicTest {

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void assertRange(int actual, int min, int max, String msg) {
        if (actual < min || actual > max) {
            throw new AssertionError(msg + " — expected [" + min + ".." + max + "] but was " + actual);
        }
    }

    private static void testBeijingWinterAndSummerSun() {
        // Beijing (39.9 N, 116.4 E, UTC+8 = +480 min)
        FordNightModeLogic.SunDay winter = FordNightModeLogic.computeSunDay(2026, 12, 20, 39.9, 116.4, 480);
        assertTrue(winter != null && winter.kind == FordNightModeLogic.SunDay.KIND_NORMAL, "Beijing winter normal day");
        // Expected ~07:32 (452) sunrise and ~16:52 (1012) sunset
        assertRange(winter.sunriseMinute, 445, 460, "Beijing winter sunrise");
        assertRange(winter.sunsetMinute, 1005, 1020, "Beijing winter sunset");
        assertTrue(winter.isNight(6 * 60), "06:00 is night in Beijing winter");
        assertTrue(!winter.isNight(12 * 60), "12:00 is day in Beijing winter");
        assertTrue(winter.isNight(17 * 60 + 30), "17:30 is night in Beijing winter");

        FordNightModeLogic.SunDay summer = FordNightModeLogic.computeSunDay(2026, 6, 21, 39.9, 116.4, 480);
        assertTrue(summer != null && summer.kind == FordNightModeLogic.SunDay.KIND_NORMAL, "Beijing summer normal day");
        // Expected ~04:45 (285) sunrise and ~19:47 (1187) sunset
        assertRange(summer.sunriseMinute, 278, 293, "Beijing summer sunrise");
        assertRange(summer.sunsetMinute, 1180, 1195, "Beijing summer sunset");
        assertTrue(!summer.isNight(19 * 60), "19:00 is still day in Beijing summer");
        assertTrue(summer.isNight(20 * 60 + 30), "20:30 is night in Beijing summer");

        // Polar day (Tromso 69.6 N, 18.9 E, UTC+2 = +120 min, Jun 21)
        FordNightModeLogic.SunDay polarDay = FordNightModeLogic.computeSunDay(2026, 6, 21, 69.6, 18.9, 120);
        assertTrue(polarDay != null && polarDay.kind == FordNightModeLogic.SunDay.KIND_POLAR_DAY, "Tromso summer polar day");
        assertTrue(!polarDay.isNight(0), "polar day never night");

        // Polar night (Tromso 69.6 N, 18.9 E, UTC+1 = +60 min, Dec 21)
        FordNightModeLogic.SunDay polarNight = FordNightModeLogic.computeSunDay(2026, 12, 21, 69.6, 18.9, 60);
        assertTrue(polarNight != null && polarNight.kind == FordNightModeLogic.SunDay.KIND_POLAR_NIGHT, "Tromso winter polar night");
        assertTrue(polarNight.isNight(12 * 60), "polar night always night");
    }

    private static void testPriorityChain() {
        FordNightModeLogic.SunDay sun = new FordNightModeLogic.SunDay(
                FordNightModeLogic.SunDay.KIND_NORMAL, 7 * 60, 17 * 60);

        // SYNC+ Android 8.1 typical state: UI_MODE_NIGHT_NO (0x10) + MODE_NIGHT_NO (1)
        // Must NOT lock to Light at 19:00; must fall through to SUN -> dark!
        FordNightModeLogic.Decision d1 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.NONE,
                false,
                FordNightModeLogic.UI_MODE_NIGHT_NO,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_NO),
                19 * 60,
                sun);
        assertEquals(Boolean.TRUE, Boolean.valueOf(d1.dark), "SYNC+ 19:00 falls through to SUN dark");
        assertEquals(FordNightModeLogic.Source.SUN, d1.source, "source=SUN");

        // Same SYNC+ at 14:00 -> SUN light
        FordNightModeLogic.Decision d2 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.NONE,
                false,
                FordNightModeLogic.UI_MODE_NIGHT_NO,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_NO),
                14 * 60,
                sun);
        assertEquals(Boolean.FALSE, Boolean.valueOf(d2.dark), "SYNC+ 14:00 falls through to SUN light");
        assertEquals(FordNightModeLogic.Source.SUN, d2.source, "source=SUN");

        // Phone override DARK at 14:00 beats SUN light and CAR light
        FordNightModeLogic.Decision d3 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.DARK,
                false,
                FordNightModeLogic.UI_MODE_NIGHT_NO,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_AUTO),
                14 * 60,
                sun);
        assertEquals(Boolean.TRUE, Boolean.valueOf(d3.dark), "PHONE DARK overrides daytime");
        assertEquals(FordNightModeLogic.Source.PHONE, d3.source, "source=PHONE");

        // Phone override LIGHT at 22:00 beats CAR dark and SUN dark
        FordNightModeLogic.Decision d4 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.LIGHT,
                true,
                FordNightModeLogic.UI_MODE_NIGHT_YES,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_YES),
                22 * 60,
                sun);
        assertEquals(Boolean.FALSE, Boolean.valueOf(d4.dark), "PHONE LIGHT overrides nighttime");
        assertEquals(FordNightModeLogic.Source.PHONE, d4.source, "source=PHONE");

        // SYNC+ Android 8.1 locked UI_MODE_NIGHT_YES at 15:00 MUST NOT force dark — must follow SUN -> light!
        FordNightModeLogic.Decision d5 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.NONE,
                true,
                FordNightModeLogic.UI_MODE_NIGHT_YES,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_YES),
                15 * 60,
                sun);
        assertEquals(Boolean.FALSE, Boolean.valueOf(d5.dark), "SYNC+ locked UI_MODE_NIGHT_YES at 15:00 -> SUN light");
        assertEquals(FordNightModeLogic.Source.SUN, d5.source, "source=SUN");

        // SYNC+ locked UI_MODE_NIGHT_YES at 15:00 without GPS -> CLOCK light!
        FordNightModeLogic.Decision d6 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.NONE,
                true,
                FordNightModeLogic.UI_MODE_NIGHT_YES,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_YES),
                15 * 60,
                null);
        assertEquals(Boolean.FALSE, Boolean.valueOf(d6.dark), "SYNC+ locked UI_MODE_NIGHT_YES at 15:00 -> CLOCK light");
        assertEquals(FordNightModeLogic.Source.CLOCK, d6.source, "source=CLOCK");

        // No GPS -> CLOCK fallback (18:30 - 06:30)
        FordNightModeLogic.Decision d7 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.NONE,
                false,
                FordNightModeLogic.UI_MODE_NIGHT_NO,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_NO),
                18 * 60 + 29,
                null);
        assertEquals(Boolean.FALSE, Boolean.valueOf(d7.dark), "18:29 clock day");
        assertEquals(FordNightModeLogic.Source.CLOCK, d7.source, "source=CLOCK");

        FordNightModeLogic.Decision d8 = FordNightModeLogic.decide(
                FordNightModeLogic.PhoneOverride.NONE,
                false,
                FordNightModeLogic.UI_MODE_NIGHT_NO,
                Integer.valueOf(FordNightModeLogic.MODE_NIGHT_NO),
                18 * 60 + 30,
                null);
        assertEquals(Boolean.TRUE, Boolean.valueOf(d8.dark), "18:30 clock night");
        assertEquals(FordNightModeLogic.Source.CLOCK, d8.source, "source=CLOCK");
    }

    private static void testHttpParsing() {
        // English & numeric
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/night?appearance=Dark", ""), "Dark");
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/night?appearance=Dark%20Mode", ""), "Dark Mode");
        assertEquals(FordNightModeLogic.HttpAction.SET_LIGHT,
                FordNightModeLogic.parseHttpRequest("/night?appearance=Light", ""), "Light");
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/night?dark=1", ""), "dark=1");
        assertEquals(FordNightModeLogic.HttpAction.SET_LIGHT,
                FordNightModeLogic.parseHttpRequest("/night?dark=0", ""), "dark=0");
        assertEquals(FordNightModeLogic.HttpAction.CLEAR_OVERRIDE,
                FordNightModeLogic.parseHttpRequest("/night?mode=auto", ""), "mode=auto");

        // Chinese UTF-8 & URL-encoded (exact iOS Chinese Shortcuts output: "深色" / "浅色")
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/night?appearance=%E6%B7%B1%E8%89%B2", ""), "URL-encoded 深色");
        assertEquals(FordNightModeLogic.HttpAction.SET_LIGHT,
                FordNightModeLogic.parseHttpRequest("/night?appearance=%E6%B5%85%E8%89%B2", ""), "URL-encoded 浅色");
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/night?appearance=深色模式", ""), "raw 深色模式");
        assertEquals(FordNightModeLogic.HttpAction.SET_LIGHT,
                FordNightModeLogic.parseHttpRequest("/night?appearance=浅色外观", ""), "raw 浅色外观");

        // Direct path shortcuts
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/dark", ""), "/dark");
        assertEquals(FordNightModeLogic.HttpAction.SET_LIGHT,
                FordNightModeLogic.parseHttpRequest("/light", ""), "/light");
        assertEquals(FordNightModeLogic.HttpAction.CLEAR_OVERRIDE,
                FordNightModeLogic.parseHttpRequest("/auto", ""), "/auto");
        assertEquals(FordNightModeLogic.HttpAction.STATUS,
                FordNightModeLogic.parseHttpRequest("/status", ""), "/status");
        assertEquals(FordNightModeLogic.HttpAction.STATUS,
                FordNightModeLogic.parseHttpRequest("/", ""), "/");

        // POST body
        assertEquals(FordNightModeLogic.HttpAction.SET_DARK,
                FordNightModeLogic.parseHttpRequest("/night", "{\"appearance\":\"深色\"}"), "JSON body 深色");
        assertEquals(FordNightModeLogic.HttpAction.SET_LIGHT,
                FordNightModeLogic.parseHttpRequest("/night", "Light"), "plain body Light");

        // Errors
        assertEquals(FordNightModeLogic.HttpAction.BAD_REQUEST,
                FordNightModeLogic.parseHttpRequest("/night", ""), "missing param");
        assertEquals(FordNightModeLogic.HttpAction.NOT_FOUND,
                FordNightModeLogic.parseHttpRequest("/unknown", ""), "404");
    }

    private static void testAddressAndDisconnectGuards() throws Exception {
        assertTrue(FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("127.0.0.1")), "loopback");
        assertTrue(FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("192.168.43.12")), "hotspot client");
        assertTrue(FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("10.0.0.5")), "10/8");
        assertTrue(FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("172.20.10.2")), "172.16/12");
        assertTrue(FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("169.254.1.5")), "link-local");
        assertTrue(!FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("8.8.8.8")), "public IP rejected");
        assertTrue(!FordNightModeLogic.isLocalOrPrivateAddress(InetAddress.getByName("1.1.1.1")), "public IP rejected");

        // Disconnect grace window
        assertTrue(!FordNightModeLogic.shouldClearPhoneOverrideOnDisconnect(10_000L, 15_000L), "keep recent 5s override");
        assertTrue(FordNightModeLogic.shouldClearPhoneOverrideOnDisconnect(10_000L, 30_000L), "clear stale 20s override");
    }

    public static void main(String[] args) throws Exception {
        testBeijingWinterAndSummerSun();
        testPriorityChain();
        testHttpParsing();
        testAddressAndDisconnectGuards();
        System.out.println("FordNightModeLogicTest: ALL PASSED");
    }
}
