package com.shilapi.xcertplay;

import java.util.Locale;

/**
 * Pure-Java state machine and window classifier for keeping CarPlay on screen
 * when Ford SYNC+ pops up its native Bluetooth Phone UI during calls, while
 * preserving car Bluetooth HFP audio/mic and never covering safety/user surfaces.
 */
public final class FordCallScreenGuardLogic {

    public static final long RECENT_CARPLAY_GRACE_MS = 2500L;
    public static final long PENDING_BT_PHONE_GRACE_MS = 3000L;
    public static final long SNAP_BACK_DEBOUNCE_MS = 180L;
    public static final long BURST_RESET_MS = 1800L;
    public static final int MAX_BURST_SNAPS = 4;

    public enum WindowKind {
        IGNORED_TRANSIENT,
        CARPLAY,
        DIPLAY_OTHER,
        SAFETY_EXCLUDED,
        BT_PHONE,
        OTHER_APP
    }

    public enum Decision {
        IGNORE,
        SNAP_BACK,
        YIELD
    }

    public static final class EvalResult {
        public final Decision decision;
        public final WindowKind windowKind;
        public final String reason;

        public EvalResult(Decision decision, WindowKind windowKind, String reason) {
            this.decision = decision;
            this.windowKind = windowKind;
            this.reason = reason;
        }
    }

    private static final String[] SAFETY_PKG_SUBSTRINGS = new String[]{
            "avm",
            "reverse",
            "rearview",
            "rear_view",
            "backcar",
            "panoram",
            "surround",
            "camera",
            "360",
            "park",
            "adas",
            "dvr",
            "hvac",
            "aircon",
            "aircond",
            "climate",
            "carsetting",
            "carcontrol",
            "vehicle",
            "cluster",
            "instrument",
            "systemui",
            "launcher",
            "homescreen",
            "com.android.settings",
            "com.baidu.car.radio",
            "codriver",
            "packageinstaller",
            "bodyguard",
            "inputmethod",
            "baidumap",
            "autonavi",
            "amap",
            "qqmusic",
            "cloudmusic",
            "iqiyi",
            "douyin"
    };

    private static final String[] SAFETY_PKG_TOKENS = new String[]{
            "rvc",
            "apa",
            "ac",
            "seat",
            "home",
            "ime"
    };

    private static final String[] SAFETY_CLS_SUBSTRINGS = new String[]{
            "avm",
            "reverse",
            "rearview",
            "backcar",
            "panoram",
            "surround",
            "camera",
            "360",
            "parking",
            "hvac",
            "aircon",
            "climate",
            "launcher",
            "homescreen",
            "statusbar",
            "navigationbar",
            "keyguard",
            "volumedialog",
            "systemui"
    };

    private static final String[] BT_PHONE_PKG_SUBSTRINGS = new String[]{
            "btphone",
            "bt_phone",
            "btcall",
            "bt_call",
            "carphone",
            "car_phone",
            "carcall",
            "car_call",
            "bluetoothphone",
            "bluetooth_phone",
            "bluetoothcall",
            "bluetooth_call",
            "incallui",
            "incall",
            "dialer",
            "telecom",
            "hfp",
            "callui",
            "callscreen",
            "com.android.phone",
            "com.baidu.car.phone",
            "com.baidu.xiaoduos.phone",
            "com.baidu.iov.phone",
            "com.baidu.che.phone",
            "com.ford.phone",
            "com.ford.sync.phone"
    };

    private static final String[] BT_PHONE_PKG_TOKENS = new String[]{
            "phone",
            "dial",
            "call",
            "hfp"
    };

    private static final String[] BT_PHONE_CLS_SUBSTRINGS = new String[]{
            "btphone",
            "bt_phone",
            "btcall",
            "bt_call",
            "incall",
            "dialer",
            "callactivity",
            "phoneactivity",
            "incomingcall",
            "outgoingcall",
            "callingactivity",
            "callscreen",
            "carcall",
            "hfpcall",
            "telecom"
    };

    private static final String[] BT_CONTEXT_CLS_HINTS = new String[]{
            "call",
            "phone",
            "dial",
            "ring",
            "talk",
            "hfp",
            "mainactivity"
    };

    private static final String[] TRANSIENT_CLS_SUBSTRINGS = new String[]{
            "toast",
            "popupwindow",
            "inputmethod",
            "softinput",
            "snackbar",
            "floatingdotview"
    };

    private boolean carPlayConnected = false;
    private boolean carPlayInForeground = false;
    private long lastCarPlayForegroundMs = 0L;

    private boolean iap2CallActive = false;
    private String iap2Phase = "ENDED";
    private boolean hfpCallActive = false;
    private boolean hfpAudioActive = false;
    private long lastCallSignalMs = 0L;

    private boolean guardArmed = false;
    private boolean userYielded = false;

    private long pendingBtPhoneAtMs = 0L;
    private String pendingBtPhoneDesc = null;

    private long lastSnapBackMs = 0L;
    private long burstWindowStartMs = 0L;
    private int burstSnapCount = 0;

    public static WindowKind classifyWindow(String packageName, String className, String selfPackage) {
        String pkg = packageName != null ? packageName.trim().toLowerCase(Locale.ROOT) : "";
        String cls = className != null ? className.trim().toLowerCase(Locale.ROOT) : "";
        String self = selfPackage != null ? selfPackage.trim().toLowerCase(Locale.ROOT) : "";

        if (pkg.length() == 0) {
            return WindowKind.IGNORED_TRANSIENT;
        }

        if (containsAny(cls, TRANSIENT_CLS_SUBSTRINGS)) {
            return WindowKind.IGNORED_TRANSIENT;
        }
        if ("android".equals(pkg) && (cls.contains("dialog") || cls.contains("toast") || cls.contains("popup"))) {
            return WindowKind.IGNORED_TRANSIENT;
        }

        // DiPlay itself
        if ((self.length() > 0 && self.equals(pkg)) || pkg.equals("com.shihab.diplay")) {
            if (cls.contains("carplayhostactivity")) {
                return WindowKind.CARPLAY;
            }
            return WindowKind.DIPLAY_OTHER;
        }
        if (cls.contains("com.shilapi.xcertplay.carplayhostactivity")
                || cls.contains("com.shilapi.xcertplay.sametaskcarplayhostactivity")) {
            return WindowKind.CARPLAY;
        }

        // Safety / vehicle / system surfaces ALWAYS take precedence over BT phone matching
        if (containsAny(pkg, SAFETY_PKG_SUBSTRINGS)
                || hasAnyToken(pkg, SAFETY_PKG_TOKENS)
                || containsAny(cls, SAFETY_CLS_SUBSTRINGS)) {
            return WindowKind.SAFETY_EXCLUDED;
        }

        // SYNC+ / AOSP native Bluetooth Phone / Dialer / InCall UI
        if (containsAny(pkg, BT_PHONE_PKG_SUBSTRINGS)
                || hasAnyToken(pkg, BT_PHONE_PKG_TOKENS)
                || containsAny(cls, BT_PHONE_CLS_SUBSTRINGS)) {
            return WindowKind.BT_PHONE;
        }
        if ((pkg.contains("bluetooth") || hasToken(pkg, "bt"))
                && (cls.length() == 0 || containsAny(cls, BT_CONTEXT_CLS_HINTS))) {
            return WindowKind.BT_PHONE;
        }

        return WindowKind.OTHER_APP;
    }

    public static String parseCarPlayCallLogPhase(String logLine) {
        if (logLine == null) {
            return "ENDED";
        }
        String upper = logLine.trim().toUpperCase(Locale.ROOT);
        if (upper.contains("RINGING")) {
            return "RINGING";
        }
        if (upper.contains("DIALING")) {
            return "DIALING";
        }
        if (upper.contains("ACTIVE")) {
            return "ACTIVE";
        }
        return "ENDED";
    }

    public static boolean isHfpCallStateActive(int hfpCallState) {
        // AOSP BluetoothHeadsetClientCall: 0=ACTIVE, 1=HELD, 2=DIALING, 3=ALERTING,
        // 4=INCOMING, 5=WAITING, 6=HELD_BY_RESPONSE_AND_HOLD, 7=TERMINATED
        return hfpCallState >= 0 && hfpCallState <= 6;
    }

    public static boolean isHfpAudioStateActive(int hfpAudioState) {
        // AOSP BluetoothHeadsetClient: 0=DISCONNECTED, 1=CONNECTING, 2=CONNECTED
        return hfpAudioState == 1 || hfpAudioState == 2;
    }

    public void setCarPlayConnected(boolean connected, long nowMs) {
        this.carPlayConnected = connected;
        if (!connected) {
            this.guardArmed = false;
            this.userYielded = false;
            this.pendingBtPhoneAtMs = 0L;
            this.pendingBtPhoneDesc = null;
            this.burstSnapCount = 0;
        }
    }

    public void onCarPlayForeground(boolean foreground, long nowMs) {
        this.carPlayInForeground = foreground;
        if (foreground) {
            this.lastCarPlayForegroundMs = nowMs;
            this.userYielded = false;
            this.pendingBtPhoneAtMs = 0L;
            this.pendingBtPhoneDesc = null;
            this.burstSnapCount = 0;
            if (carPlayConnected && isCallActive()) {
                this.guardArmed = true;
            }
        } else {
            this.lastCarPlayForegroundMs = nowMs;
        }
    }

    public EvalResult onIap2CallPhase(String phase, long nowMs) {
        String normalized = parseCarPlayCallLogPhase(phase);
        boolean active = !"ENDED".equals(normalized);
        this.iap2Phase = normalized;
        this.iap2CallActive = active;
        this.lastCallSignalMs = nowMs;
        return evaluateAfterCallSignal("iap2:" + normalized, nowMs);
    }

    public EvalResult onHfpCallActive(boolean active, String detail, long nowMs) {
        this.hfpCallActive = active;
        this.lastCallSignalMs = nowMs;
        return evaluateAfterCallSignal("hfpCall:" + (active ? "active" : "ended")
                + (detail != null ? ("(" + detail + ")") : ""), nowMs);
    }

    public EvalResult onHfpAudioActive(boolean active, String detail, long nowMs) {
        this.hfpAudioActive = active;
        this.lastCallSignalMs = nowMs;
        return evaluateAfterCallSignal("hfpAudio:" + (active ? "on" : "off")
                + (detail != null ? ("(" + detail + ")") : ""), nowMs);
    }

    public void onHfpDisconnected(long nowMs) {
        this.hfpCallActive = false;
        this.hfpAudioActive = false;
        this.lastCallSignalMs = nowMs;
        if (!isCallActive()) {
            resetCallGuardState();
        }
    }

    public EvalResult onWindowChanged(
            String packageName,
            String className,
            String selfPackage,
            boolean carPlayConnectedNow,
            long nowMs) {
        setCarPlayConnected(carPlayConnectedNow, nowMs);
        WindowKind kind = classifyWindow(packageName, className, selfPackage);

        if (kind == WindowKind.IGNORED_TRANSIENT) {
            return new EvalResult(Decision.IGNORE, kind, "transient");
        }

        if (kind == WindowKind.CARPLAY) {
            onCarPlayForeground(true, nowMs);
            return new EvalResult(Decision.IGNORE, kind, "carplay_fg");
        }

        boolean wasRecentlyOnCarPlay = carPlayInForeground || isRecentlyOnCarPlay(nowMs);
        if (carPlayInForeground) {
            carPlayInForeground = false;
            lastCarPlayForegroundMs = nowMs;
        }

        if (kind == WindowKind.SAFETY_EXCLUDED || kind == WindowKind.OTHER_APP || kind == WindowKind.DIPLAY_OTHER) {
            this.pendingBtPhoneAtMs = 0L;
            this.pendingBtPhoneDesc = null;
            if (isCallActive() && guardArmed) {
                this.userYielded = true;
                return new EvalResult(Decision.YIELD, kind, "yield_to_" + kind.name().toLowerCase(Locale.ROOT));
            }
            return new EvalResult(Decision.IGNORE, kind, "non_phone_" + kind.name().toLowerCase(Locale.ROOT));
        }

        // kind == WindowKind.BT_PHONE
        if (!carPlayConnected) {
            return new EvalResult(Decision.IGNORE, kind, "carplay_disconnected");
        }
        if (userYielded) {
            return new EvalResult(Decision.IGNORE, kind, "user_yielded");
        }
        if (!isCallActive()) {
            if (wasRecentlyOnCarPlay) {
                // BT Phone may appear slightly before 0x4155 / HFP broadcast arrives
                this.pendingBtPhoneAtMs = nowMs;
                this.pendingBtPhoneDesc = packageName + "/" + className;
                return new EvalResult(Decision.IGNORE, kind, "bt_phone_pending_call_signal");
            }
            return new EvalResult(Decision.IGNORE, kind, "no_active_call");
        }
        if (!guardArmed) {
            if (wasRecentlyOnCarPlay) {
                guardArmed = true;
            } else {
                return new EvalResult(Decision.IGNORE, kind, "carplay_not_fg_before_call");
            }
        }
        return tryTriggerSnapBack(kind, "bt_phone_over_carplay", nowMs);
    }

    private EvalResult evaluateAfterCallSignal(String source, long nowMs) {
        if (!isCallActive()) {
            resetCallGuardState();
            return new EvalResult(Decision.IGNORE, WindowKind.IGNORED_TRANSIENT, source + ":call_ended");
        }
        if (!carPlayConnected) {
            return new EvalResult(Decision.IGNORE, WindowKind.IGNORED_TRANSIENT, source + ":carplay_disconnected");
        }
        if (userYielded) {
            return new EvalResult(Decision.IGNORE, WindowKind.IGNORED_TRANSIENT, source + ":user_yielded");
        }
        if (carPlayInForeground || isRecentlyOnCarPlay(nowMs)) {
            guardArmed = true;
        }
        if (guardArmed
                && pendingBtPhoneAtMs > 0L
                && (nowMs - pendingBtPhoneAtMs) >= 0L
                && (nowMs - pendingBtPhoneAtMs) <= PENDING_BT_PHONE_GRACE_MS) {
            String desc = pendingBtPhoneDesc;
            pendingBtPhoneAtMs = 0L;
            pendingBtPhoneDesc = null;
            return tryTriggerSnapBack(WindowKind.BT_PHONE, source + "+pending_bt_phone(" + desc + ")", nowMs);
        }
        return new EvalResult(Decision.IGNORE, WindowKind.IGNORED_TRANSIENT,
                source + (guardArmed ? ":armed" : ":unarmed"));
    }

    private EvalResult tryTriggerSnapBack(WindowKind kind, String reason, long nowMs) {
        if (lastSnapBackMs > 0L && (nowMs - lastSnapBackMs) >= 0L && (nowMs - lastSnapBackMs) < SNAP_BACK_DEBOUNCE_MS) {
            return new EvalResult(Decision.IGNORE, kind, "debounced:" + reason);
        }
        if (burstWindowStartMs == 0L || (nowMs - burstWindowStartMs) > BURST_RESET_MS) {
            burstWindowStartMs = nowMs;
            burstSnapCount = 0;
        }
        if (burstSnapCount >= MAX_BURST_SNAPS) {
            return new EvalResult(Decision.IGNORE, kind, "burst_cap:" + reason);
        }
        lastSnapBackMs = nowMs;
        burstSnapCount++;
        return new EvalResult(Decision.SNAP_BACK, kind, reason + "#b" + burstSnapCount);
    }

    private void resetCallGuardState() {
        this.guardArmed = false;
        this.userYielded = false;
        this.pendingBtPhoneAtMs = 0L;
        this.pendingBtPhoneDesc = null;
        this.burstSnapCount = 0;
        this.burstWindowStartMs = 0L;
    }

    private boolean isRecentlyOnCarPlay(long nowMs) {
        if (lastCarPlayForegroundMs <= 0L) {
            return false;
        }
        long age = nowMs - lastCarPlayForegroundMs;
        return age >= 0L && age <= RECENT_CARPLAY_GRACE_MS;
    }

    public boolean isCallActive() {
        return iap2CallActive || hfpCallActive || hfpAudioActive;
    }

    public boolean isGuardArmed() {
        return guardArmed;
    }

    public boolean isUserYielded() {
        return userYielded;
    }

    public boolean isCarPlayInForeground() {
        return carPlayInForeground;
    }

    public boolean isCarPlayConnected() {
        return carPlayConnected;
    }

    public boolean isIap2CallActive() {
        return iap2CallActive;
    }

    public boolean isHfpCallActive() {
        return hfpCallActive;
    }

    public boolean isHfpAudioActive() {
        return hfpAudioActive;
    }

    public String getIap2Phase() {
        return iap2Phase;
    }

    public boolean isWithinDiagWindow(long nowMs) {
        if (isCallActive() || pendingBtPhoneAtMs > 0L) {
            return true;
        }
        if (lastCallSignalMs > 0L && (nowMs - lastCallSignalMs) >= 0L && (nowMs - lastCallSignalMs) <= 8000L) {
            return true;
        }
        return false;
    }

    public String summary() {
        return "cpConn=" + carPlayConnected
                + " cpFg=" + carPlayInForeground
                + " iap2=" + iap2Phase
                + " hfpCall=" + hfpCallActive
                + " hfpAudio=" + hfpAudioActive
                + " armed=" + guardArmed
                + " yielded=" + userYielded;
    }

    private static boolean containsAny(String haystack, String[] needles) {
        if (haystack == null || haystack.length() == 0) {
            return false;
        }
        for (int i = 0; i < needles.length; i++) {
            if (haystack.contains(needles[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyToken(String value, String[] tokens) {
        if (value == null || value.length() == 0) {
            return false;
        }
        for (int i = 0; i < tokens.length; i++) {
            if (hasToken(value, tokens[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasToken(String value, String token) {
        if (value == null || token == null || token.length() == 0) {
            return false;
        }
        int len = value.length();
        int tLen = token.length();
        int idx = 0;
        while ((idx = value.indexOf(token, idx)) >= 0) {
            boolean leftOk = (idx == 0) || !isWordChar(value.charAt(idx - 1));
            int end = idx + tLen;
            boolean rightOk = (end == len) || !isWordChar(value.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx += 1;
        }
        return false;
    }

    private static boolean isWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }
}
