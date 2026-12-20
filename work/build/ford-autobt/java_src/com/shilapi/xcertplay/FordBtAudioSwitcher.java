package com.shilapi.xcertplay;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

public final class FordBtAudioSwitcher {
    private static final String TAG = "DiPlay-AutoBt";
    private static final String RADIO_PKG = "com.baidu.car.radio";
    private static final String ACTION_PLAY_INFO = "com.baidu.car.radio.notify.PLAY_INFO";
    private static final String ACTION_PLAY_STATE = "com.baidu.car.radio.notify.PLAY_STATE";
    private static final String ACTION_COMMON_OPERATE_CMD = "com.baidu.car.radio.COMMON_OPERATE_CMD";
    private static final String ACTION_QUERY_INFO = "com.baidu.car.radio.QUERY_INFO";

    private static final int STATE_UNKNOWN = 0;
    private static final int STATE_BLUETOOTH = 1;
    private static final int STATE_OTHER = 2;

    private static final long SWITCH_COOLDOWN_MS = 3000L;
    private static final long QUERY_WAIT_MS = 350L;
    private static final long RETURN_WINDOW_MS = 2500L;
    private static final long RETURN_ON_STOP_DELAY_MS = 80L;
    private static final long RETURN_ON_PAUSE_DELAY_MS = 300L;
    private static final long RETURN_FALLBACK_DELAY_MS = 650L;
    private static final long RETURN_RETRY_DELAY_MS = 350L;
    private static final int MAX_RETURN_ATTEMPTS = 2;
    private static final int MAX_HISTORY = 40;

    // Auto-heal window when Bluetooth music starts playing and immediately auto-pauses
    private static final long INSTANT_PAUSE_WINDOW_MS = 1600L;
    private static final long AUTO_HEAL_COOLDOWN_MS = 12000L;
    private static final long AUTO_HEAL_AFTER_SWITCH_GRACE_MS = 4000L;

    private static final Object LOCK = new Object();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static final ArrayDeque<String> HISTORY = new ArrayDeque<String>(48);

    private static Context appContext = null;
    private static boolean callbacksRegistered = false;
    private static int sourceState = STATE_UNKNOWN;
    private static String lastSourceDesc = "unknown";
    private static long lastPlayInfoElapsedMs = 0L;
    private static long lastSwitchSentElapsedMs = 0L;
    private static Runnable pendingQueryRunnable = null;

    // BT instant-pause bounce tracking
    private static boolean btCurrentlyPlaying = false;
    private static long btPlayAttemptStartedMs = 0L;
    private static long lastAutoHealElapsedMs = 0L;
    private static int lastPlayState = -1;

    private static Class<?> activeActivityClass = null;
    private static int activeActivityHash = 0;
    private static boolean isActivityStarted = false;
    private static boolean isActivityResumed = false;

    private static Class<?> targetReturnClass = null;
    private static long awaitingReturnWindowUntilMs = 0L;
    private static int returnSentCount = 0;
    private static Runnable pendingReturnRunnable = null;

    private FordBtAudioSwitcher() {
    }

    public static void init(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        synchronized (LOCK) {
            appContext = app;
        }
        try {
            FordConnectionPolicy.syncUsbAttachComponent(app);
        } catch (Throwable t) {
            Log.w(TAG, "syncUsbAttachComponent failed", t);
        }
        try {
            BroadcastSniffer.INSTANCE.attach(app);
        } catch (Throwable t) {
            Log.w(TAG, "attach BroadcastSniffer failed", t);
        }
        try {
            FordCallScreenGuard.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "init FordCallScreenGuard failed", t);
        }
        try {
            FordNightMode.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "init FordNightMode failed", t);
        }
        registerLifecycleCallbacks(app);
        sendQueryInfo(app);
    }

    private static void registerLifecycleCallbacks(Context app) {
        if (!(app instanceof Application)) {
            return;
        }
        synchronized (LOCK) {
            if (callbacksRegistered) {
                return;
            }
            callbacksRegistered = true;
        }
        final Context appCtx = app;
        ((Application) app).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
                if (!isTargetActivity(activity)) {
                    return;
                }
                synchronized (LOCK) {
                    activeActivityClass = activity.getClass();
                    activeActivityHash = System.identityHashCode(activity);
                    isActivityStarted = true;
                    if (awaitingReturnWindowUntilMs > 0L && returnSentCount == 0) {
                        targetReturnClass = activity.getClass();
                    }
                }
            }

            @Override
            public void onActivityResumed(Activity activity) {
                if (!isTargetActivity(activity)) {
                    return;
                }
                synchronized (LOCK) {
                    activeActivityClass = activity.getClass();
                    activeActivityHash = System.identityHashCode(activity);
                    isActivityStarted = true;
                    isActivityResumed = true;
                    if (returnSentCount > 0) {
                        logLocked("returned to foreground (" + activity.getClass().getSimpleName() + ")");
                        clearReturnLocked();
                    }
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                if (!isTargetActivity(activity)) {
                    return;
                }
                int hash = System.identityHashCode(activity);
                synchronized (LOCK) {
                    if (hash != activeActivityHash) {
                        return;
                    }
                    isActivityResumed = false;
                    long now = SystemClock.elapsedRealtime();
                    if (now <= awaitingReturnWindowUntilMs && returnSentCount == 0) {
                        scheduleReturnLocked(appCtx, RETURN_ON_PAUSE_DELAY_MS, "onPause+" + RETURN_ON_PAUSE_DELAY_MS + "ms");
                    }
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                if (!isTargetActivity(activity)) {
                    return;
                }
                int hash = System.identityHashCode(activity);
                synchronized (LOCK) {
                    if (hash != activeActivityHash) {
                        return;
                    }
                    isActivityStarted = false;
                    isActivityResumed = false;
                    long now = SystemClock.elapsedRealtime();
                    if (now <= awaitingReturnWindowUntilMs && returnSentCount == 0) {
                        scheduleReturnLocked(appCtx, RETURN_ON_STOP_DELAY_MS, "onStop+" + RETURN_ON_STOP_DELAY_MS + "ms");
                    }
                }
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
            }
        });
    }

    private static boolean isTargetActivity(Activity activity) {
        if (activity == null) {
            return false;
        }
        String name = activity.getClass().getName();
        return "com.shilapi.xcertplay.DiPlayActivity".equals(name)
                || "com.shilapi.xcertplay.CarPlayHostActivity".equals(name)
                || "com.shilapi.xcertplay.SameTaskCarPlayHostActivity".equals(name);
    }

    public static void onBroadcast(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (ACTION_PLAY_INFO.equals(action)) {
            handlePlayInfoBroadcast(intent);
        } else if (ACTION_PLAY_STATE.equals(action)) {
            handlePlayStateBroadcast(intent);
        }
    }

    private static void handlePlayInfoBroadcast(Intent intent) {
        int sourceType = -1;
        int playType = -1;
        String id = null;
        String title = null;
        String sourceName = null;
        boolean hasIsPlaying = false;
        boolean isPlaying = false;
        try {
            sourceType = intent.getIntExtra("source_type", -1);
            playType = intent.getIntExtra("play_type", -1);
            id = intent.getStringExtra("id");
            title = intent.getStringExtra("title");
            sourceName = intent.getStringExtra("source_name");
            if (intent.hasExtra("is_playing")) {
                hasIsPlaying = true;
                isPlaying = intent.getBooleanExtra("is_playing", false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "parse PLAY_INFO extras failed", t);
            return;
        }

        // Ignore DiPlay's own BaiduClusterBroadcast dashboard echo
        if ("diplay-dashboard".equals(id) || "CarPlay".equals(sourceName)) {
            return;
        }

        boolean isBt = (sourceType == 2)
                || (playType == 4)
                || "蓝牙音乐".equals(title)
                || (title != null && title.contains("蓝牙"))
                || (sourceName != null && sourceName.contains("蓝牙"));

        boolean hasSignal = isBt
                || (sourceType >= 0)
                || (playType >= 0)
                || (title != null && title.length() > 0)
                || (sourceName != null && sourceName.length() > 0);

        if (!hasSignal) {
            return;
        }

        int newState = isBt ? STATE_BLUETOOTH : STATE_OTHER;
        String desc = (isBt ? "bt" : "other")
                + "(src=" + sourceType
                + ",play=" + playType
                + ",name=" + safeShort(sourceName)
                + ",title=" + safeShort(title) + ")";

        long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            int prevState = sourceState;
            sourceState = newState;
            lastSourceDesc = desc;
            lastPlayInfoElapsedMs = now;
            if (prevState != newState) {
                btCurrentlyPlaying = false;
                btPlayAttemptStartedMs = 0L;
                logLocked("source " + stateName(prevState) + " -> " + desc);
            }
            if (newState == STATE_BLUETOOTH && hasIsPlaying) {
                onBtPlaySampleLocked(now, isPlaying, "PLAY_INFO");
            }
        }
    }

    private static void handlePlayStateBroadcast(Intent intent) {
        int state = -1;
        try {
            state = intent.getIntExtra("play_state", -1);
        } catch (Throwable t) {
            Log.w(TAG, "parse PLAY_STATE extras failed", t);
            return;
        }
        if (state < 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            lastPlayState = state;
            if (sourceState != STATE_BLUETOOTH) {
                return;
            }
            if (state == 1 || state == 2) {
                onBtPlaySampleLocked(now, true, "PLAY_STATE=" + state);
            } else if (state == 3 || state == 4) {
                onBtPlaySampleLocked(now, false, "PLAY_STATE=" + state);
            }
        }
    }

    private static void onBtPlaySampleLocked(long now, boolean playing, String via) {
        if (playing) {
            if (!btCurrentlyPlaying) {
                btCurrentlyPlaying = true;
                btPlayAttemptStartedMs = now;
            }
            return;
        }
        if (!btCurrentlyPlaying) {
            return;
        }
        btCurrentlyPlaying = false;
        long startedAt = btPlayAttemptStartedMs;
        btPlayAttemptStartedMs = 0L;
        if (startedAt <= 0L) {
            return;
        }
        long elapsedPlayingMs = now - startedAt;
        if (elapsedPlayingMs < 0L || elapsedPlayingMs > INSTANT_PAUSE_WINDOW_MS) {
            return;
        }
        // Only auto-heal when CarPlay is connected or DiPlay is foreground
        boolean sessionOrFg = isActivityStarted || isActivityResumed;
        if (!sessionOrFg) {
            try {
                sessionOrFg = CarPlayBackgroundSession.INSTANCE.hasSession();
            } catch (Throwable ignored) {
            }
        }
        if (!sessionOrFg || appContext == null) {
            return;
        }
        if (lastSwitchSentElapsedMs != 0L && (now - lastSwitchSentElapsedMs) < AUTO_HEAL_AFTER_SWITCH_GRACE_MS) {
            return;
        }
        if (lastAutoHealElapsedMs != 0L && (now - lastAutoHealElapsedMs) < AUTO_HEAL_COOLDOWN_MS) {
            return;
        }
        lastAutoHealElapsedMs = now;
        boolean shouldSnapBack = isActivityStarted || isActivityResumed;
        logLocked("detected BT instant-pause (" + elapsedPlayingMs + "ms, " + via + ") -> auto-healing via VR BT cmd (snapBack=" + shouldSnapBack + ")");
        sendSwitchToBluetoothLocked(appContext, "auto-heal", "instant-pause-" + elapsedPlayingMs + "ms", shouldSnapBack);
    }

    public static void onForeground(Context context, String trigger) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final String tag = (trigger != null && trigger.length() > 0) ? trigger : "unknown";

        synchronized (LOCK) {
            appContext = app;
        }
        try {
            BroadcastSniffer.INSTANCE.attach(app);
        } catch (Throwable t) {
            Log.w(TAG, "attach BroadcastSniffer failed", t);
        }
        try {
            FordCallScreenGuard.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "init FordCallScreenGuard failed", t);
        }
        try {
            FordNightMode.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "init FordNightMode failed", t);
        }
        registerLifecycleCallbacks(app);

        synchronized (LOCK) {
            if (context instanceof Activity) {
                Activity act = (Activity) context;
                if (isTargetActivity(act)) {
                    activeActivityClass = act.getClass();
                    activeActivityHash = System.identityHashCode(act);
                    isActivityStarted = true;
                    if (awaitingReturnWindowUntilMs > 0L && returnSentCount == 0) {
                        targetReturnClass = act.getClass();
                    }
                }
            }
            if (returnSentCount > 0) {
                logLocked("[" + tag + "] returned to foreground; clearing return window");
                clearReturnLocked();
                return;
            }

            if (sourceState == STATE_BLUETOOTH) {
                cancelPendingQueryLocked();
                logLocked("[" + tag + "] skip: already-bt (" + lastSourceDesc + ")");
                return;
            }
            if (sourceState == STATE_OTHER) {
                cancelPendingQueryLocked();
                sendSwitchToBluetoothLocked(app, tag, "non-bt:" + lastSourceDesc, true);
                return;
            }
            cancelPendingQueryLocked();
            logLocked("[" + tag + "] source unknown -> querying PLAY_INFO");
            Runnable r = new Runnable() {
                @Override
                public void run() {
                    synchronized (LOCK) {
                        if (pendingQueryRunnable != this) {
                            return;
                        }
                        pendingQueryRunnable = null;
                        if (sourceState == STATE_BLUETOOTH) {
                            logLocked("[" + tag + "] skip after query: already-bt (" + lastSourceDesc + ")");
                            return;
                        }
                        String reason = (sourceState == STATE_OTHER)
                                ? ("queried-non-bt:" + lastSourceDesc)
                                : "unknown-fallback";
                        sendSwitchToBluetoothLocked(app, tag, reason, true);
                    }
                }
            };
            pendingQueryRunnable = r;
            MAIN_HANDLER.postDelayed(r, QUERY_WAIT_MS);
        }
        sendQueryInfo(app);
    }

    public static int getCachedSourceState() {
        synchronized (LOCK) {
            return sourceState;
        }
    }

    public static boolean ensureBluetoothFromDotTap(Context context) {
        if (context == null) {
            return false;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        synchronized (LOCK) {
            appContext = app;
        }
        try {
            BroadcastSniffer.INSTANCE.attach(app);
        } catch (Throwable t) {
            Log.w(TAG, "attach BroadcastSniffer failed", t);
        }
        try {
            FordCallScreenGuard.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "init FordCallScreenGuard failed", t);
        }
        try {
            FordNightMode.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "init FordNightMode failed", t);
        }
        registerLifecycleCallbacks(app);

        final boolean needQuery;
        synchronized (LOCK) {
            if (context instanceof Activity) {
                Activity act = (Activity) context;
                if (isTargetActivity(act)) {
                    activeActivityClass = act.getClass();
                    activeActivityHash = System.identityHashCode(act);
                    isActivityStarted = true;
                    isActivityResumed = true;
                }
            }
            if (sourceState == STATE_BLUETOOTH) {
                cancelPendingQueryLocked();
                logLocked("[dot-tap] skip: already-bt (" + lastSourceDesc + ")");
                return false;
            }
            if (sourceState == STATE_OTHER) {
                cancelPendingQueryLocked();
                sendSwitchToBluetoothLocked(app, "dot-tap", "cached-non-bt:" + lastSourceDesc, true);
                return true;
            }
            cancelPendingQueryLocked();
            logLocked("[dot-tap] source unknown -> querying PLAY_INFO");
            Runnable r = new Runnable() {
                @Override
                public void run() {
                    synchronized (LOCK) {
                        if (pendingQueryRunnable != this) {
                            return;
                        }
                        pendingQueryRunnable = null;
                        if (sourceState == STATE_BLUETOOTH) {
                            logLocked("[dot-tap] skip after query: already-bt (" + lastSourceDesc + ")");
                            return;
                        }
                        String reason = (sourceState == STATE_OTHER)
                                ? ("queried-non-bt:" + lastSourceDesc)
                                : "unknown-fallback";
                        sendSwitchToBluetoothLocked(app, "dot-tap", reason, true);
                    }
                }
            };
            pendingQueryRunnable = r;
            MAIN_HANDLER.postDelayed(r, QUERY_WAIT_MS);
            needQuery = true;
        }
        if (needQuery) {
            sendQueryInfo(app);
        }
        return true;
    }

    private static void cancelPendingQueryLocked() {
        if (pendingQueryRunnable != null) {
            MAIN_HANDLER.removeCallbacks(pendingQueryRunnable);
            pendingQueryRunnable = null;
        }
    }

    private static void clearReturnLocked() {
        awaitingReturnWindowUntilMs = 0L;
        returnSentCount = 0;
        targetReturnClass = null;
        if (pendingReturnRunnable != null) {
            MAIN_HANDLER.removeCallbacks(pendingReturnRunnable);
            pendingReturnRunnable = null;
        }
    }

    private static void scheduleReturnLocked(final Context app, long delayMs, final String reason) {
        if (pendingReturnRunnable != null) {
            MAIN_HANDLER.removeCallbacks(pendingReturnRunnable);
            pendingReturnRunnable = null;
        }
        Runnable r = new Runnable() {
            @Override
            public void run() {
                synchronized (LOCK) {
                    if (pendingReturnRunnable != this) {
                        return;
                    }
                    pendingReturnRunnable = null;
                    dispatchReturnLocked(app, reason);
                }
            }
        };
        pendingReturnRunnable = r;
        MAIN_HANDLER.postDelayed(r, delayMs);
    }

    private static void dispatchReturnLocked(Context app, String reason) {
        long now = SystemClock.elapsedRealtime();
        if (isActivityResumed) {
            logLocked("return check (" + reason + "): already foreground");
            clearReturnLocked();
            return;
        }
        if (targetReturnClass == null || now > awaitingReturnWindowUntilMs || returnSentCount >= MAX_RETURN_ATTEMPTS) {
            clearReturnLocked();
            return;
        }
        returnSentCount++;
        Class<?> cls = targetReturnClass;
        try {
            Intent back = new Intent(app, cls);
            back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            back.putExtra("autobt_return", true);
            app.startActivity(back);
            logLocked("brought DiPlay back (" + reason + ", attempt=" + returnSentCount + ", target=" + cls.getSimpleName() + ")");
            if (returnSentCount < MAX_RETURN_ATTEMPTS) {
                scheduleReturnLocked(app, RETURN_RETRY_DELAY_MS, "retry+" + RETURN_RETRY_DELAY_MS + "ms");
            }
        } catch (Throwable t) {
            logLocked("bring DiPlay back FAILED (" + reason + "): " + t.getClass().getSimpleName() + ": " + t.getMessage());
            Log.e(TAG, "bring DiPlay back failed", t);
            clearReturnLocked();
        }
    }

    private static void sendQueryInfo(Context app) {
        try {
            Intent query = new Intent(ACTION_QUERY_INFO);
            query.setPackage(RADIO_PKG);
            query.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            app.sendBroadcast(query);
        } catch (Throwable t) {
            Log.w(TAG, "send QUERY_INFO failed", t);
        }
    }

    private static void sendSwitchToBluetoothLocked(Context app, String trigger, String reason, boolean snapBack) {
        long now = SystemClock.elapsedRealtime();
        long elapsed = now - lastSwitchSentElapsedMs;
        if (lastSwitchSentElapsedMs != 0L && elapsed >= 0L && elapsed < SWITCH_COOLDOWN_MS) {
            logLocked("[" + trigger + "] skip: cooldown " + elapsed + "ms (" + reason + ")");
            return;
        }
        lastSwitchSentElapsedMs = now;
        if (snapBack) {
            targetReturnClass = (activeActivityClass != null) ? activeActivityClass : DiPlayActivity.class;
            awaitingReturnWindowUntilMs = now + RETURN_WINDOW_MS;
            returnSentCount = 0;
        } else {
            clearReturnLocked();
        }
        try {
            // Exact SYNC+ voice command ("你好福特，打开蓝牙音乐") so com.baidu.car.radio
            // switches to Bluetooth audio AND claims full BT audio focus + playback readiness
            Intent cmd = new Intent(ACTION_COMMON_OPERATE_CMD);
            cmd.setPackage(RADIO_PKG);
            cmd.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            cmd.putExtra("key_from_type", "vr");
            cmd.putExtra("operate", 0);
            cmd.putExtra("opt_type", 1);
            cmd.putExtra("type", 1);
            app.sendBroadcast(cmd);
            logLocked("[" + trigger + "] sent VR BT cmd (opt_type=1,type=1,operate=0; " + reason + "), snapBack=" + snapBack);
            if (snapBack) {
                scheduleReturnLocked(app, RETURN_FALLBACK_DELAY_MS, "fallback+" + RETURN_FALLBACK_DELAY_MS + "ms");
            }
        } catch (Throwable t) {
            clearReturnLocked();
            logLocked("[" + trigger + "] send BT switch FAILED: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            Log.e(TAG, "send COMMON_OPERATE_CMD failed", t);
        }
    }

    public static String report() {
        Context ctx;
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            ctx = appContext;
            sb.append("\n--- Auto BT audio switch (SYNC+) ---\n");
            sb.append("state=").append(stateName(sourceState))
                    .append(" lastSource=").append(lastSourceDesc)
                    .append(" playState=").append(lastPlayState)
                    .append(" btPlaying=").append(btCurrentlyPlaying)
                    .append(" fg=").append(isActivityResumed ? "resumed" : (isActivityStarted ? "started" : "bg"));
            if (lastPlayInfoElapsedMs > 0L) {
                long ageMs = SystemClock.elapsedRealtime() - lastPlayInfoElapsedMs;
                sb.append(" ageMs=").append(ageMs);
            }
            sb.append('\n');
            if (HISTORY.isEmpty()) {
                sb.append("no events yet\n");
            } else {
                for (String line : HISTORY) {
                    sb.append(line).append('\n');
                }
            }
        }
        try {
            sb.append(FordConnectionPolicy.report(ctx));
        } catch (Throwable ignored) {
        }
        try {
            sb.append(FordFloatingDot.report());
        } catch (Throwable ignored) {
        }
        try {
            sb.append(FordCallScreenGuard.report());
        } catch (Throwable ignored) {
        }
        try {
            sb.append(FordNightMode.report(ctx));
        } catch (Throwable ignored) {
        }
        try {
            sb.append(AppUninstallerLogic.readDiagReport(ctx != null ? ctx.getFilesDir() : null));
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static String stateName(int s) {
        if (s == STATE_BLUETOOTH) {
            return "bt";
        }
        if (s == STATE_OTHER) {
            return "other";
        }
        return "unknown";
    }

    private static String safeShort(String s) {
        if (s == null) {
            return "null";
        }
        if (s.length() > 24) {
            return s.substring(0, 24) + "...";
        }
        return s;
    }

    private static void logLocked(String msg) {
        String line = CLOCK.format(new Date()) + " " + msg;
        Log.i(TAG, msg);
        if (HISTORY.size() >= MAX_HISTORY) {
            HISTORY.removeFirst();
        }
        HISTORY.addLast(line);
    }
}
