package com.shilapi.xcertplay;

public final class FloatingDotTapRouterTest {

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    private static void testMenuOpenAndAppReturnRouting() {
        assertEquals(
                FloatingDotTapRouter.Action.CLOSE_MENU,
                FloatingDotTapRouter.decide(
                        true,
                        FloatingDotTapRouter.ForegroundScreen.CARPLAY,
                        true,
                        FloatingDotTapRouter.CachedBtState.OTHER),
                "tapping dot while menu is open must close menu first");

        assertEquals(
                FloatingDotTapRouter.Action.LAUNCH_CARPLAY,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.EXTERNAL_APP,
                        true,
                        FloatingDotTapRouter.CachedBtState.BLUETOOTH),
                "external app + active CarPlay -> return directly to CarPlay");

        assertEquals(
                FloatingDotTapRouter.Action.LAUNCH_DIPLAY,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.EXTERNAL_APP,
                        false,
                        FloatingDotTapRouter.CachedBtState.OTHER),
                "external app + no CarPlay -> return to DiPlay home");

        assertEquals(
                FloatingDotTapRouter.Action.LAUNCH_CARPLAY,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.DIPLAY_HOME,
                        true,
                        FloatingDotTapRouter.CachedBtState.BLUETOOTH),
                "DiPlay home + active CarPlay -> jump to CarPlay");

        assertEquals(
                FloatingDotTapRouter.Action.NO_OP,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.DIPLAY_HOME,
                        false,
                        FloatingDotTapRouter.CachedBtState.OTHER),
                "DiPlay home + no CarPlay -> silent no-op");
    }

    private static void testCarPlayForegroundChecksCachedBluetoothStateImmediately() {
        assertEquals(
                FloatingDotTapRouter.Action.BT_ALREADY_READY,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.CARPLAY,
                        true,
                        FloatingDotTapRouter.CachedBtState.BLUETOOTH),
                "CarPlay foreground + cached BT -> ready immediately without waiting");

        assertEquals(
                FloatingDotTapRouter.Action.SWITCH_BT_NOW,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.CARPLAY,
                        true,
                        FloatingDotTapRouter.CachedBtState.OTHER),
                "CarPlay foreground + cached non-BT -> switch immediately");

        assertEquals(
                FloatingDotTapRouter.Action.QUERY_THEN_SWITCH_BT,
                FloatingDotTapRouter.decide(
                        false,
                        FloatingDotTapRouter.ForegroundScreen.CARPLAY,
                        true,
                        FloatingDotTapRouter.CachedBtState.UNKNOWN),
                "CarPlay foreground + unknown BT cache -> query then switch if needed");

        assertEquals(
                FloatingDotTapRouter.CachedBtState.BLUETOOTH,
                FloatingDotTapRouter.fromSwitcherState(1),
                "state 1 maps to BLUETOOTH");
        assertEquals(
                FloatingDotTapRouter.CachedBtState.OTHER,
                FloatingDotTapRouter.fromSwitcherState(2),
                "state 2 maps to OTHER");
        assertEquals(
                FloatingDotTapRouter.CachedBtState.UNKNOWN,
                FloatingDotTapRouter.fromSwitcherState(0),
                "state 0 maps to UNKNOWN");
    }

    private static void testClassifyForegroundRequiresResumedAndWindowFocus() {
        assertEquals(
                FloatingDotTapRouter.ForegroundScreen.EXTERNAL_APP,
                FloatingDotTapRouter.classifyForeground(false, true, true),
                "paused/stopped CarPlay must classify as EXTERNAL_APP");
        assertEquals(
                FloatingDotTapRouter.ForegroundScreen.EXTERNAL_APP,
                FloatingDotTapRouter.classifyForeground(true, false, true),
                "resumed CarPlay without window focus (covered by SYNC+ overlay) must classify as EXTERNAL_APP");
        assertEquals(
                FloatingDotTapRouter.ForegroundScreen.EXTERNAL_APP,
                FloatingDotTapRouter.classifyForeground(true, false, false),
                "resumed DiPlay home without window focus must classify as EXTERNAL_APP");
        assertEquals(
                FloatingDotTapRouter.ForegroundScreen.CARPLAY,
                FloatingDotTapRouter.classifyForeground(true, true, true),
                "resumed + focused CarPlay classifies as CARPLAY");
        assertEquals(
                FloatingDotTapRouter.ForegroundScreen.DIPLAY_HOME,
                FloatingDotTapRouter.classifyForeground(true, true, false),
                "resumed + focused DiPlay home classifies as DIPLAY_HOME");
    }

    public static void main(String[] args) {
        testMenuOpenAndAppReturnRouting();
        testCarPlayForegroundChecksCachedBluetoothStateImmediately();
        testClassifyForegroundRequiresResumedAndWindowFocus();
        System.out.println("FloatingDotTapRouterTest: ALL PASSED");
    }
}
