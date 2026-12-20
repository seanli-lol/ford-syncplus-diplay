package com.shilapi.xcertplay;

public final class FordCallScreenGuardLogicTest {

    private static final String SELF_PKG = "com.shihab.diplay";

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    private static void testWindowClassification() {
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.CARPLAY,
                FordCallScreenGuardLogic.classifyWindow(SELF_PKG, "com.shilapi.xcertplay.CarPlayHostActivity", SELF_PKG),
                "CarPlayHostActivity must classify as CARPLAY");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.CARPLAY,
                FordCallScreenGuardLogic.classifyWindow(SELF_PKG, "com.shilapi.xcertplay.SameTaskCarPlayHostActivity", SELF_PKG),
                "SameTaskCarPlayHostActivity must classify as CARPLAY");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.DIPLAY_OTHER,
                FordCallScreenGuardLogic.classifyWindow(SELF_PKG, "com.shilapi.xcertplay.DiPlayActivity", SELF_PKG),
                "DiPlayActivity must classify as DIPLAY_OTHER");

        // SYNC+ / AOSP BT Phone variants
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.BT_PHONE,
                FordCallScreenGuardLogic.classifyWindow("com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG),
                "com.baidu.car.phone -> BT_PHONE");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.BT_PHONE,
                FordCallScreenGuardLogic.classifyWindow("com.ford.btphone", "com.ford.btphone.MainActivity", SELF_PKG),
                "com.ford.btphone -> BT_PHONE");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.BT_PHONE,
                FordCallScreenGuardLogic.classifyWindow("com.android.dialer", "com.android.incallui.InCallActivity", SELF_PKG),
                "AOSP dialer/incallui -> BT_PHONE");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.BT_PHONE,
                FordCallScreenGuardLogic.classifyWindow("com.baidu.iov.bt", "com.baidu.iov.bt.CallActivity", SELF_PKG),
                "bt package with CallActivity -> BT_PHONE");

        // Safety & vehicle surfaces MUST be excluded even if name contains ambiguous fragments
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.ford.avm", "com.ford.avm.CameraActivity", SELF_PKG),
                "AVM 360 camera -> SAFETY_EXCLUDED");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.baidu.car.reverse", "com.baidu.car.reverse.RearViewActivity", SELF_PKG),
                "Reverse camera -> SAFETY_EXCLUDED");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.ford.hvac", "com.ford.hvac.AirConActivity", SELF_PKG),
                "HVAC -> SAFETY_EXCLUDED");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.baidu.car.launcher", "com.baidu.car.launcher.HomeActivity", SELF_PKG),
                "Launcher -> SAFETY_EXCLUDED");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.baidu.car.radio", "com.baidu.car.radio.MainActivity", SELF_PKG),
                "Radio -> SAFETY_EXCLUDED");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.baidu.che.codriver", "com.baidu.che.codriver.VoiceActivity", SELF_PKG),
                "Codriver voice assistant -> SAFETY_EXCLUDED");
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.SAFETY_EXCLUDED,
                FordCallScreenGuardLogic.classifyWindow("com.android.systemui", "com.android.systemui.VolumeDialog", SELF_PKG),
                "SystemUI -> SAFETY_EXCLUDED");

        // Transient overlays
        assertEquals(
                FordCallScreenGuardLogic.WindowKind.IGNORED_TRANSIENT,
                FordCallScreenGuardLogic.classifyWindow("android", "android.widget.Toast", SELF_PKG),
                "Toast -> IGNORED_TRANSIENT");
    }

    private static void testIap2CallSnapBackAndRepeatedPopup() {
        FordCallScreenGuardLogic logic = new FordCallScreenGuardLogic();
        logic.setCarPlayConnected(true, 1000L);
        logic.onCarPlayForeground(true, 1000L);

        // Ringing starts via iAP2 0x4155
        FordCallScreenGuardLogic.EvalResult r1 = logic.onIap2CallPhase("CarPlay call RINGING", 2000L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, r1.decision, "arming alone does not snap back");
        assertEquals(Boolean.TRUE, Boolean.valueOf(logic.isGuardArmed()), "guard must be armed when on CarPlay");

        // 400ms later SYNC+ native BT Phone covers CarPlay
        FordCallScreenGuardLogic.EvalResult r2 = logic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, 2400L);
        assertEquals(FordCallScreenGuardLogic.Decision.SNAP_BACK, r2.decision, "must snap back when BT phone covers CarPlay");

        // Rapid duplicate window event 50ms later is debounced
        FordCallScreenGuardLogic.EvalResult rDup = logic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, 2450L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, rDup.decision, "rapid duplicate must be debounced");

        // CarPlay returns to foreground in 50ms
        logic.onCarPlayForeground(true, 2500L);

        // User answers call -> phase changes to ACTIVE -> SYNC+ BT Phone pops up AGAIN
        logic.onIap2CallPhase("CarPlay call ACTIVE", 5000L);
        FordCallScreenGuardLogic.EvalResult r3 = logic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, 5200L);
        assertEquals(FordCallScreenGuardLogic.Decision.SNAP_BACK, r3.decision, "must snap back again on second popup during same call");

        // Call ends -> guard resets cleanly
        logic.onCarPlayForeground(true, 5260L);
        logic.onIap2CallPhase("CarPlay call ended", 20000L);
        assertEquals(Boolean.FALSE, Boolean.valueOf(logic.isCallActive()), "call ended");
        assertEquals(Boolean.FALSE, Boolean.valueOf(logic.isGuardArmed()), "guard disarmed after call end");
    }

    private static void testNonCallKitWeChatVoiceViaHfpAudioOnly() {
        FordCallScreenGuardLogic logic = new FordCallScreenGuardLogic();
        logic.setCarPlayConnected(true, 1000L);
        logic.onCarPlayForeground(true, 1000L);

        // No iAP2 0x4155; only HFP SCO audio connects
        FordCallScreenGuardLogic.EvalResult r1 = logic.onHfpAudioActive(true, "state=2", 3000L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, r1.decision, "armed on HFP SCO audio");
        assertEquals(Boolean.TRUE, Boolean.valueOf(logic.isGuardArmed()), "guard armed for HFP audio call");

        // SYNC+ BT Phone pops up
        FordCallScreenGuardLogic.EvalResult r2 = logic.onWindowChanged(
                "com.ford.btphone", "com.ford.btphone.CallingActivity", SELF_PKG, true, 3300L);
        assertEquals(FordCallScreenGuardLogic.Decision.SNAP_BACK, r2.decision, "must snap back for HFP-only WeChat voice");

        // HFP audio disconnects when voice call ends
        logic.onHfpAudioActive(false, "state=0", 15000L);
        assertEquals(Boolean.FALSE, Boolean.valueOf(logic.isCallActive()), "HFP audio ended -> call inactive");
    }

    private static void testBtPhoneWindowArrivesSlightlyBeforeCallSignal() {
        FordCallScreenGuardLogic logic = new FordCallScreenGuardLogic();
        logic.setCarPlayConnected(true, 1000L);
        logic.onCarPlayForeground(true, 1000L);

        // BT Phone pops up 300ms BEFORE 0x4155 or HFP broadcast arrives
        FordCallScreenGuardLogic.EvalResult r1 = logic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, 2000L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, r1.decision,
                "opening BT phone without call signal yet must wait");

        // 300ms later HFP call signal arrives -> immediately snaps back!
        FordCallScreenGuardLogic.EvalResult r2 = logic.onHfpCallActive(true, "state=4", 2300L);
        assertEquals(FordCallScreenGuardLogic.Decision.SNAP_BACK, r2.decision,
                "call signal arriving within grace after BT phone popup must snap back");
    }

    private static void testDoesNotTriggerWhenInBackgroundOrDisconnected() {
        // Case 1: CarPlay connected, but user switched away to Home 10s BEFORE call
        FordCallScreenGuardLogic bgLogic = new FordCallScreenGuardLogic();
        bgLogic.setCarPlayConnected(true, 1000L);
        bgLogic.onCarPlayForeground(true, 1000L);
        bgLogic.onCarPlayForeground(false, 2000L);
        bgLogic.onIap2CallPhase("CarPlay call RINGING", 12000L);
        FordCallScreenGuardLogic.EvalResult rBg = bgLogic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, 12400L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, rBg.decision,
                "must NOT hijack screen if user was not on CarPlay before call");

        // Case 2: CarPlay disconnected
        FordCallScreenGuardLogic dcLogic = new FordCallScreenGuardLogic();
        dcLogic.setCarPlayConnected(false, 1000L);
        dcLogic.onHfpCallActive(true, "state=4", 2000L);
        FordCallScreenGuardLogic.EvalResult rDc = dcLogic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, false, 2300L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, rDc.decision,
                "must NOT trigger when CarPlay is disconnected");
    }

    private static void testYieldsToReverseCameraHvacAndUserAppSwitch() {
        FordCallScreenGuardLogic logic = new FordCallScreenGuardLogic();
        logic.setCarPlayConnected(true, 1000L);
        logic.onCarPlayForeground(true, 1000L);
        logic.onIap2CallPhase("CarPlay call ACTIVE", 2000L);

        // User shifts into Reverse -> 360 camera appears
        FordCallScreenGuardLogic.EvalResult rCam = logic.onWindowChanged(
                "com.ford.avm", "com.ford.avm.ReverseCameraActivity", SELF_PKG, true, 4000L);
        assertEquals(FordCallScreenGuardLogic.Decision.YIELD, rCam.decision, "must YIELD immediately to reverse camera");
        assertEquals(Boolean.TRUE, Boolean.valueOf(logic.isUserYielded()), "userYielded set");

        // Even if BT Phone pops up while yielded, do NOT snap back
        FordCallScreenGuardLogic.EvalResult rBtWhileYielded = logic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, 5000L);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, rBtWhileYielded.decision,
                "must stay yielded until user returns to CarPlay or call ends");

        // User manually returns to CarPlay -> clears yield
        logic.onCarPlayForeground(true, 8000L);
        assertEquals(Boolean.FALSE, Boolean.valueOf(logic.isUserYielded()), "returning to CarPlay clears yield");

        // User switches to Settings -> yields again
        FordCallScreenGuardLogic.EvalResult rSettings = logic.onWindowChanged(
                "com.android.settings", "com.android.settings.Settings", SELF_PKG, true, 9000L);
        assertEquals(FordCallScreenGuardLogic.Decision.YIELD, rSettings.decision, "must yield to Settings");
    }

    private static void testBurstCapPreventsFlickerLoop() {
        FordCallScreenGuardLogic logic = new FordCallScreenGuardLogic();
        logic.setCarPlayConnected(true, 1000L);
        logic.onCarPlayForeground(true, 1000L);
        logic.onIap2CallPhase("CarPlay call RINGING", 2000L);

        long t = 2500L;
        for (int i = 0; i < FordCallScreenGuardLogic.MAX_BURST_SNAPS; i++) {
            FordCallScreenGuardLogic.EvalResult r = logic.onWindowChanged(
                    "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, t);
            assertEquals(FordCallScreenGuardLogic.Decision.SNAP_BACK, r.decision, "snap #" + (i + 1) + " allowed");
            t += 250L;
        }
        // Next one within burst window must be capped
        FordCallScreenGuardLogic.EvalResult capped = logic.onWindowChanged(
                "com.baidu.car.phone", "com.baidu.car.phone.InCallActivity", SELF_PKG, true, t);
        assertEquals(FordCallScreenGuardLogic.Decision.IGNORE, capped.decision, "burst cap must prevent infinite flicker loop");
    }

    public static void main(String[] args) {
        testWindowClassification();
        testIap2CallSnapBackAndRepeatedPopup();
        testNonCallKitWeChatVoiceViaHfpAudioOnly();
        testBtPhoneWindowArrivesSlightlyBeforeCallSignal();
        testDoesNotTriggerWhenInBackgroundOrDisconnected();
        testYieldsToReverseCameraHvacAndUserAppSwitch();
        testBurstCapPreventsFlickerLoop();
        System.out.println("FordCallScreenGuardLogicTest: ALL PASSED");
    }
}
