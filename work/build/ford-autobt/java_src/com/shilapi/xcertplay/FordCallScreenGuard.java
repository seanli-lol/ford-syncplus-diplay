package com.shilapi.xcertplay;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

import com.shilapi.xcertplay.glance.CarPlayGlance;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Keeps CarPlay on screen when Ford SYNC+ pops up its native Bluetooth Phone UI
 * during cellular or WeChat voice calls, while preserving car Bluetooth HFP audio/mic.
 */
public final class FordCallScreenGuard {
    private static final String TAG = "DiPlay-CallGuard";

    private static final String ACTION_HFP_CALL_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CALL_CHANGED";
    private static final String ACTION_HFP_AUDIO_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED";
    private static final String ACTION_HFP_AG_EVENT =
            "android.bluetooth.headsetclient.profile.action.AG_EVENT";
    private static final String ACTION_HFP_CONNECTION_STATE_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED";

    private static final String EXTRA_HFP_CALL = "android.bluetooth.headsetclient.extra.CALL";
    private static final String EXTRA_HFP_CALL_STATE = "android.bluetooth.headsetclient.extra.CALL_STATE";
    private static final String EXTRA_HFP_AG_CALL = "android.bluetooth.headsetclient.extra.CALL";
    private static final String EXTRA_HFP_AG_CALLSETUP = "android.bluetooth.headsetclient.extra.CALLSETUP";
    private static final String EXTRA_HFP_AG_CALLHELD = "android.bluetooth.headsetclient.extra.CALLHELD";
    private static final String EXTRA_PROFILE_STATE = "android.bluetooth.profile.extra.STATE";

    private static final long[] SNAP_RETRY_DELAYS_MS = new long[]{160L, 420L};
    private static final int MAX_HISTORY = 48;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static final ArrayDeque<String> HISTORY = new ArrayDeque<String>(MAX_HISTORY + 8);
    private static final FordCallScreenGuardLogic LOGIC = new FordCallScreenGuardLogic();

    private static Context appContext = null;
    private static boolean initialized = false;
    private static boolean hfpReceiverRegistered = false;
    private static WeakReference<Activity> resumedCarPlayRef = null;

    private static int agCallInd = 0;
    private static int agCallSetupInd = 0;
    private static int agCallHeldInd = 0;

    private static int snapSeq = 0;
    private static long snapStartedMs = 0L;
    private static Runnable pendingRetryTask = null;
    private static int totalSnapTriggers = 0;
    private static int totalSnapSuccess = 0;
    private static int totalYields = 0;

    private FordCallScreenGuard() {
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
            if (initialized) {
                return;
            }
            initialized = true;
        }
        registerLifecycleCallbacks(app);
        registerHfpReceiver(app);
        synchronized (LOCK) {
            logLocked("init ok hfpRx=" + hfpReceiverRegistered);
        }
    }

    private static void registerLifecycleCallbacks(Context app) {
        if (!(app instanceof Application)) {
            return;
        }
        ((Application) app).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
            }

            @Override
            public void onActivityResumed(Activity activity) {
                if (!isCarPlayHostActivity(activity)) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                synchronized (LOCK) {
                    resumedCarPlayRef = new WeakReference<Activity>(activity);
                    LOGIC.setCarPlayConnected(isCarPlayConnectedNow(), now);
                    LOGIC.onCarPlayForeground(true, now);
                    if (pendingRetryTask != null || snapStartedMs > 0L) {
                        long elapsed = snapStartedMs > 0L ? (now - snapStartedMs) : -1L;
                        cancelSnapRetryLocked();
                        totalSnapSuccess++;
                        logLocked("snap_back_ok " + activity.getClass().getSimpleName() + " (" + elapsed + "ms)");
                    } else if (LOGIC.isWithinDiagWindow(now)) {
                        logLocked("cp_resumed " + activity.getClass().getSimpleName() + " " + LOGIC.summary());
                    }
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                if (!isCarPlayHostActivity(activity)) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                synchronized (LOCK) {
                    WeakReference<Activity> ref = resumedCarPlayRef;
                    if (ref != null && ref.get() == activity) {
                        resumedCarPlayRef = null;
                    }
                    LOGIC.onCarPlayForeground(false, now);
                    if (LOGIC.isWithinDiagWindow(now)) {
                        logLocked("cp_paused " + activity.getClass().getSimpleName() + " " + LOGIC.summary());
                    }
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                if (!isCarPlayHostActivity(activity)) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                synchronized (LOCK) {
                    WeakReference<Activity> ref = resumedCarPlayRef;
                    if (ref != null && ref.get() == activity) {
                        resumedCarPlayRef = null;
                    }
                    if (LOGIC.isCarPlayInForeground()) {
                        LOGIC.onCarPlayForeground(false, now);
                    }
                    if (LOGIC.isWithinDiagWindow(now)) {
                        logLocked("cp_stopped " + activity.getClass().getSimpleName() + " " + LOGIC.summary());
                    }
                }
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                if (!isCarPlayHostActivity(activity)) {
                    return;
                }
                synchronized (LOCK) {
                    WeakReference<Activity> ref = resumedCarPlayRef;
                    if (ref != null && ref.get() == activity) {
                        resumedCarPlayRef = null;
                    }
                }
            }
        });
    }

    private static void registerHfpReceiver(Context app) {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_HFP_CALL_CHANGED);
        filter.addAction(ACTION_HFP_AUDIO_STATE_CHANGED);
        filter.addAction(ACTION_HFP_AG_EVENT);
        filter.addAction(ACTION_HFP_CONNECTION_STATE_CHANGED);

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null) {
                    handleHfpBroadcast(context, intent);
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            hfpReceiverRegistered = true;
        } catch (Throwable t) {
            hfpReceiverRegistered = false;
            Log.w(TAG, "register HFP receiver failed", t);
        }
    }

    /**
     * Hooked from BydCarPlayCall.onFrame(...) and BydCarPlayCall.end().
     * Receives strings like "CarPlay call RINGING", "CarPlay call DIALING",
     * "CarPlay call ACTIVE", or "CarPlay call ended".
     */
    public static void onCarPlayCallLog(String logLine) {
        long now = SystemClock.elapsedRealtime();
        boolean connected = isCarPlayConnectedNow();
        Context ctx;
        FordCallScreenGuardLogic.EvalResult result;
        synchronized (LOCK) {
            ctx = appContext;
            LOGIC.setCarPlayConnected(connected, now);
            result = LOGIC.onIap2CallPhase(logLine, now);
            logLocked("iap2_call phase=" + LOGIC.getIap2Phase()
                    + " dec=" + result.decision
                    + " (" + result.reason + ") " + LOGIC.summary());
            if (!LOGIC.isCallActive()) {
                cancelSnapRetryLocked();
            }
        }
        if (result.decision == FordCallScreenGuardLogic.Decision.SNAP_BACK && ctx != null) {
            triggerSnapBack(ctx, result.reason);
        }
    }

    /**
     * Hooked from EdgeDockService.onAccessibilityEvent(AccessibilityEvent).
     */
    public static void onAccessibilityEvent(Context serviceCtx, AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkgCs = event.getPackageName();
        CharSequence clsCs = event.getClassName();
        String pkg = pkgCs != null ? pkgCs.toString() : "";
        String cls = clsCs != null ? clsCs.toString() : "";
        if (pkg.length() == 0) {
            return;
        }

        Context ctx = serviceCtx != null ? serviceCtx.getApplicationContext() : null;
        if (ctx == null) {
            ctx = serviceCtx;
        }
        long now = SystemClock.elapsedRealtime();
        boolean connected = isCarPlayConnectedNow();
        String selfPkg = ctx != null ? ctx.getPackageName() : "com.shihab.diplay";

        FordCallScreenGuardLogic.EvalResult result;
        synchronized (LOCK) {
            if (ctx != null && appContext == null) {
                appContext = ctx;
            }
            boolean diagBefore = LOGIC.isWithinDiagWindow(now) || LOGIC.isCarPlayInForeground();
            result = LOGIC.onWindowChanged(pkg, cls, selfPkg, connected, now);
            boolean diagAfter = LOGIC.isWithinDiagWindow(now);
            if (result.decision == FordCallScreenGuardLogic.Decision.YIELD) {
                totalYields++;
                cancelSnapRetryLocked();
            }
            if (result.decision != FordCallScreenGuardLogic.Decision.IGNORE
                    || (result.windowKind != FordCallScreenGuardLogic.WindowKind.IGNORED_TRANSIENT
                    && (diagBefore || diagAfter))) {
                logLocked("win " + pkg + "/" + shortClass(cls)
                        + " kind=" + result.windowKind
                        + " dec=" + result.decision
                        + " (" + result.reason + ")");
            }
        }

        if (result.decision == FordCallScreenGuardLogic.Decision.SNAP_BACK) {
            Context launchCtx = ctx != null ? ctx : appContext;
            if (launchCtx != null) {
                triggerSnapBack(launchCtx, result.reason + " [" + pkg + "/" + shortClass(cls) + "]");
            }
        }
    }

    private static void handleHfpBroadcast(Context context, Intent intent) {
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        boolean connected = isCarPlayConnectedNow();
        Context ctx = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        FordCallScreenGuardLogic.EvalResult result = null;

        synchronized (LOCK) {
            if (ctx != null && appContext == null) {
                appContext = ctx;
            }
            LOGIC.setCarPlayConnected(connected, now);

            if (ACTION_HFP_CALL_CHANGED.equals(action)) {
                int state = extractHfpCallState(intent);
                if (state >= 0) {
                    boolean active = FordCallScreenGuardLogic.isHfpCallStateActive(state);
                    result = LOGIC.onHfpCallActive(active, "state=" + state, now);
                    logLocked("hfp_call_changed state=" + state
                            + " active=" + active
                            + " dec=" + result.decision
                            + " (" + result.reason + ") " + LOGIC.summary());
                } else {
                    logLocked("hfp_call_changed state=unknown");
                }
            } else if (ACTION_HFP_AUDIO_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(EXTRA_PROFILE_STATE, -1);
                if (state >= 0) {
                    boolean active = FordCallScreenGuardLogic.isHfpAudioStateActive(state);
                    result = LOGIC.onHfpAudioActive(active, "state=" + state, now);
                    logLocked("hfp_audio state=" + state
                            + " active=" + active
                            + " dec=" + result.decision
                            + " (" + result.reason + ") " + LOGIC.summary());
                }
            } else if (ACTION_HFP_AG_EVENT.equals(action)) {
                boolean relevant = false;
                if (intent.hasExtra(EXTRA_HFP_AG_CALL)) {
                    agCallInd = intent.getIntExtra(EXTRA_HFP_AG_CALL, 0);
                    relevant = true;
                }
                if (intent.hasExtra(EXTRA_HFP_AG_CALLSETUP)) {
                    agCallSetupInd = intent.getIntExtra(EXTRA_HFP_AG_CALLSETUP, 0);
                    relevant = true;
                }
                if (intent.hasExtra(EXTRA_HFP_AG_CALLHELD)) {
                    agCallHeldInd = intent.getIntExtra(EXTRA_HFP_AG_CALLHELD, 0);
                    relevant = true;
                }
                if (relevant) {
                    boolean active = agCallInd > 0 || agCallSetupInd > 0 || agCallHeldInd > 0;
                    String detail = "c=" + agCallInd + ",s=" + agCallSetupInd + ",h=" + agCallHeldInd;
                    result = LOGIC.onHfpCallActive(active, detail, now);
                    logLocked("hfp_ag " + detail
                            + " active=" + active
                            + " dec=" + result.decision
                            + " (" + result.reason + ") " + LOGIC.summary());
                }
            } else if (ACTION_HFP_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(EXTRA_PROFILE_STATE, -1);
                if (state == 0) {
                    agCallInd = 0;
                    agCallSetupInd = 0;
                    agCallHeldInd = 0;
                    LOGIC.onHfpDisconnected(now);
                    cancelSnapRetryLocked();
                    logLocked("hfp_disconnected " + LOGIC.summary());
                }
            }

            if (!LOGIC.isCallActive()) {
                cancelSnapRetryLocked();
            }
        }

        if (result != null && result.decision == FordCallScreenGuardLogic.Decision.SNAP_BACK && ctx != null) {
            triggerSnapBack(ctx, result.reason);
        }
    }

    private static int extractHfpCallState(Intent intent) {
        try {
            Object callObj = intent.getParcelableExtra(EXTRA_HFP_CALL);
            if (callObj != null) {
                Method getState = callObj.getClass().getMethod("getState");
                Object val = getState.invoke(callObj);
                if (val instanceof Integer) {
                    return ((Integer) val).intValue();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            int direct = intent.getIntExtra(EXTRA_HFP_CALL_STATE, -1);
            if (direct >= 0) {
                return direct;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static void triggerSnapBack(final Context ctx, final String reason) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                dispatchSnapBackOnMain(ctx, reason);
            }
        });
    }

    private static void dispatchSnapBackOnMain(final Context ctx, final String reason) {
        final Class<?> target = resolveCarPlayTarget(ctx);
        final int seq;
        synchronized (LOCK) {
            if (!LOGIC.isCarPlayConnected() || !LOGIC.isCallActive() || LOGIC.isUserYielded()) {
                return;
            }
            cancelSnapRetryLocked();
            seq = snapSeq;
            snapStartedMs = SystemClock.elapsedRealtime();
            totalSnapTriggers++;
        }

        boolean moved = tryMoveTaskToFront(ctx, target);
        boolean started = startCarPlayActivity(ctx, target, false);
        synchronized (LOCK) {
            logLocked("snap_back -> " + target.getSimpleName()
                    + " moveTask=" + moved + " start=" + started + " reason=" + reason);
            scheduleSnapRetryLocked(ctx, target, seq, 0);
        }
    }

    private static void scheduleSnapRetryLocked(
            final Context ctx,
            final Class<?> target,
            final int seq,
            final int retryIdx) {
        if (retryIdx >= SNAP_RETRY_DELAYS_MS.length) {
            return;
        }
        long delay = SNAP_RETRY_DELAYS_MS[retryIdx];
        long prev = retryIdx > 0 ? SNAP_RETRY_DELAYS_MS[retryIdx - 1] : 0L;
        long waitMs = Math.max(120L, delay - prev);

        Runnable task = new Runnable() {
            @Override
            public void run() {
                boolean shouldFire;
                synchronized (LOCK) {
                    if (seq != snapSeq) {
                        return;
                    }
                    pendingRetryTask = null;
                    if (!LOGIC.isCarPlayConnected() || !LOGIC.isCallActive() || LOGIC.isUserYielded()) {
                        return;
                    }
                    if (isCarPlayResumedAndFocusedLocked()) {
                        return;
                    }
                    shouldFire = true;
                }
                if (!shouldFire) {
                    return;
                }
                boolean moved = tryMoveTaskToFront(ctx, target);
                boolean started = startCarPlayActivity(ctx, target, retryIdx >= 1);
                synchronized (LOCK) {
                    if (seq != snapSeq) {
                        return;
                    }
                    logLocked("snap_back_retry#" + (retryIdx + 1)
                            + " target=" + target.getSimpleName()
                            + " moveTask=" + moved + " start=" + started);
                    scheduleSnapRetryLocked(ctx, target, seq, retryIdx + 1);
                }
            }
        };
        pendingRetryTask = task;
        MAIN.postDelayed(task, waitMs);
    }

    private static void cancelSnapRetryLocked() {
        snapSeq++;
        snapStartedMs = 0L;
        if (pendingRetryTask != null) {
            MAIN.removeCallbacks(pendingRetryTask);
            pendingRetryTask = null;
        }
    }

    private static boolean isCarPlayResumedAndFocusedLocked() {
        Activity act = resumedCarPlayRef != null ? resumedCarPlayRef.get() : null;
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return false;
        }
        try {
            return act.hasWindowFocus();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Class<?> resolveCarPlayTarget(Context ctx) {
        try {
            Class<?> target = CarPlayScreen.INSTANCE.target(ctx);
            if (target != null) {
                return target;
            }
        } catch (Throwable ignored) {
        }
        return CarPlayHostActivity.class;
    }

    private static boolean isCarPlayConnectedNow() {
        try {
            if (CarPlayGlance.INSTANCE.snapshot().getConnected()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (CarPlayScreen.INSTANCE.current() != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isCarPlayHostActivity(Activity activity) {
        if (activity == null) {
            return false;
        }
        String name = activity.getClass().getName();
        return "com.shilapi.xcertplay.CarPlayHostActivity".equals(name)
                || "com.shilapi.xcertplay.SameTaskCarPlayHostActivity".equals(name);
    }

    private static boolean tryMoveTaskToFront(Context ctx, Class<?> target) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            List<ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null || tasks.isEmpty()) {
                return false;
            }
            String targetName = target.getName();
            for (int i = 0; i < tasks.size(); i++) {
                ActivityManager.AppTask appTask = tasks.get(i);
                if (appTask == null) {
                    continue;
                }
                ActivityManager.RecentTaskInfo info = appTask.getTaskInfo();
                if (info == null) {
                    continue;
                }
                ComponentName top = Build.VERSION.SDK_INT >= 23 ? info.topActivity : null;
                ComponentName base = Build.VERSION.SDK_INT >= 23 ? info.baseActivity : null;
                ComponentName intentComp = info.baseIntent != null ? info.baseIntent.getComponent() : null;
                if (matchesClass(top, targetName)
                        || matchesClass(base, targetName)
                        || matchesClass(intentComp, targetName)) {
                    appTask.moveToFront();
                    return true;
                }
            }
        } catch (Throwable t) {
            synchronized (LOCK) {
                logLocked("moveTask err: " + t.getClass().getSimpleName());
            }
        }
        return false;
    }

    private static boolean matchesClass(ComponentName comp, String className) {
        return comp != null && className.equals(comp.getClassName());
    }

    private static boolean startCarPlayActivity(Context ctx, Class<?> target, boolean preferPendingIntent) {
        Intent intent = new Intent(ctx, target);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        intent.putExtra("call_guard_return", true);
        if (preferPendingIntent && sendActivityPendingIntent(ctx, intent, 7201)) {
            return true;
        }
        try {
            ctx.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startCarPlayActivity failed: " + target, t);
            return sendActivityPendingIntent(ctx, intent, 7202);
        }
    }

    private static boolean sendActivityPendingIntent(Context ctx, Intent intent, int reqCode) {
        try {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(ctx, reqCode, intent, flags);
            if (pi != null) {
                pi.send();
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String shortClass(String cls) {
        if (cls == null || cls.length() == 0) {
            return "?";
        }
        int dot = cls.lastIndexOf('.');
        return (dot >= 0 && dot + 1 < cls.length()) ? cls.substring(dot + 1) : cls;
    }

    private static void logLocked(String msg) {
        String line = CLOCK.format(new Date()) + " " + msg;
        Log.i(TAG, msg);
        if (HISTORY.size() >= MAX_HISTORY) {
            HISTORY.removeFirst();
        }
        HISTORY.addLast(line);
    }

    public static String report() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            sb.append("\n--- Call Screen Guard (SYNC+) ---\n");
            sb.append("init=").append(initialized)
                    .append(" hfpRx=").append(hfpReceiverRegistered)
                    .append(" snaps=").append(totalSnapSuccess).append('/').append(totalSnapTriggers)
                    .append(" yields=").append(totalYields)
                    .append(' ').append(LOGIC.summary()).append('\n');
            if (HISTORY.isEmpty()) {
                sb.append("no call guard events yet\n");
            } else {
                for (String line : HISTORY) {
                    sb.append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }
}
