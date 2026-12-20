package com.shilapi.xcertplay;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.LinearInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.shilapi.xcertplay.glance.CarPlayGlance;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class FordFloatingDot {
    private static final String TAG = "DiPlay-EdgeDock";
    private static final String PREF_PLACE = "diplay_edge_dock_place";
    private static final String KEY_FREE_X = "free_x";
    private static final String KEY_FREE_Y = "free_y";

    private static final int DOT_WINDOW_DP = 81;
    private static final float DRAG_SLOP_DP = 24.0f;
    private static final long LONG_PRESS_MS = 1500L;
    private static final long IDLE_DIM_DELAY_MS = 3000L;
    private static final float IDLE_DIM_ALPHA = 0.42f;
    private static final long MENU_AUTO_DISMISS_MS = 8000L;
    private static final long[] LAUNCH_RETRY_DELAYS_MS = new long[]{450L, 1400L, 2800L};
    private static final int MAX_DIAG_EVENTS = 40;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Object DIAG_LOCK = new Object();
    private static final ArrayDeque<String> DIAG_EVENTS = new ArrayDeque<String>();
    private static final SimpleDateFormat DIAG_CLOCK = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static Context appContext;
    private static WindowManager windows;
    private static FloatingDotView dotView;
    private static WindowManager.LayoutParams dotParams;
    private static FloatingDotController controller;
    private static View panel;
    private static WeakReference<Activity> shownScreen;
    private static WeakReference<Activity> resumedScreen;
    private static volatile boolean lifecycleRegistered;
    private static int pendingLaunchSeq = 0;
    private static long pendingLaunchStartedMs = 0L;
    private static Runnable pendingLaunchRetryTask;
    private static ValueAnimator progressAnimator;
    private static volatile String lastFailure;

    private static int areaWidth = 1920;
    private static int areaHeight = 1080;
    private static int topInset = 0;
    private static float density = 1.0f;

    private static final Runnable dismissMenuTask = new Runnable() {
        @Override
        public void run() {
            closeMenu();
        }
    };

    private static final Runnable longPressTask = new Runnable() {
        @Override
        public void run() {
            FloatingDotController ctrl = controller;
            if (ctrl != null) {
                ctrl.onLongPressTimeout();
            }
        }
    };

    private static final Runnable idleDimTask = new Runnable() {
        @Override
        public void run() {
            FloatingDotView view = dotView;
            if (view != null && panel == null) {
                view.animate().alpha(IDLE_DIM_ALPHA).setDuration(260L).start();
            }
        }
    };

    private FordFloatingDot() {
    }

    private static int dp(int v) {
        return Math.round(v * density);
    }

    public static void attach(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        appContext = app;
        registerLifecycleTracker(app);
        if ((dotView == null || !dotView.isAttachedToWindow())
                && permitted(app)
                && AirPlayPersistence.INSTANCE.loadLauncherBubble(app)) {
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    showOrRetry(0);
                }
            }, 300L);
        }
    }

    private static void registerLifecycleTracker(Context app) {
        if (lifecycleRegistered || !(app instanceof Application)) {
            return;
        }
        lifecycleRegistered = true;
        ((Application) app).registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
                if (isMainDiPlayActivity(activity)) {
                    shownScreen = new WeakReference<Activity>(activity);
                }
            }

            @Override
            public void onActivityResumed(Activity activity) {
                if (!isMainDiPlayActivity(activity)) {
                    return;
                }
                shownScreen = new WeakReference<Activity>(activity);
                resumedScreen = new WeakReference<Activity>(activity);
                if (pendingLaunchRetryTask != null) {
                    long elapsed = pendingLaunchStartedMs > 0L
                            ? (SystemClock.elapsedRealtime() - pendingLaunchStartedMs)
                            : -1L;
                    cancelPendingLaunchRetry();
                    recordDiag("launch_ok: " + activity.getClass().getSimpleName() + " (" + elapsed + "ms)");
                }
            }

            @Override
            public void onActivityPaused(Activity activity) {
                if (!isMainDiPlayActivity(activity)) {
                    return;
                }
                WeakReference<Activity> ref = resumedScreen;
                if (ref != null && ref.get() == activity) {
                    resumedScreen = null;
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                if (!isMainDiPlayActivity(activity)) {
                    return;
                }
                WeakReference<Activity> rRef = resumedScreen;
                if (rRef != null && rRef.get() == activity) {
                    resumedScreen = null;
                }
                WeakReference<Activity> sRef = shownScreen;
                if (sRef != null && sRef.get() == activity) {
                    shownScreen = null;
                }
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                WeakReference<Activity> rRef = resumedScreen;
                if (rRef != null && rRef.get() == activity) {
                    resumedScreen = null;
                }
                WeakReference<Activity> sRef = shownScreen;
                if (sRef != null && sRef.get() == activity) {
                    shownScreen = null;
                }
            }
        });
    }

    private static boolean isMainDiPlayActivity(Activity activity) {
        if (activity == null) {
            return false;
        }
        String name = activity.getClass().getName();
        return "com.shilapi.xcertplay.DiPlayActivity".equals(name)
                || "com.shilapi.xcertplay.CarPlayHostActivity".equals(name)
                || "com.shilapi.xcertplay.SameTaskCarPlayHostActivity".equals(name);
    }

    public static void scheduleShowAfterBoot() {
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                showOrRetry(0);
            }
        }, 1200L);
    }

    public static boolean permitted(Context context) {
        return context != null && Settings.canDrawOverlays(context);
    }

    public static String problem() {
        if (dotView != null || lastFailure == null) {
            return null;
        }
        return "悬浮圆点未显示：" + lastFailure;
    }

    public static void onAppScreenShown(Activity activity) {
        if (activity != null) {
            shownScreen = new WeakReference<Activity>(activity);
        }
    }

    public static void onAppScreenGone(Activity activity, boolean finishing) {
        WeakReference<Activity> ref = shownScreen;
        if (ref != null && ref.get() == activity) {
            shownScreen = null;
        }
        WeakReference<Activity> rRef = resumedScreen;
        if (rRef != null && rRef.get() == activity) {
            resumedScreen = null;
        }
    }

    public static void hide() {
        closeMenu();
        cancelPendingLaunchRetry();
        cancelHoldFeedback();
        main.removeCallbacks(idleDimTask);
        main.removeCallbacks(longPressTask);
        View view = dotView;
        dotView = null;
        dotParams = null;
        controller = null;
        if (view != null) {
            try {
                WindowManager wm = windows;
                if (wm != null) {
                    wm.removeViewImmediate(view);
                }
            } catch (Throwable ignored) {
            }
        }
        Log.i(TAG, "floating dot hidden");
    }

    private static void showOrRetry(final int attempt) {
        if (show()) {
            return;
        }
        if (attempt < 3) {
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    showOrRetry(attempt + 1);
                }
            }, 1500L);
            return;
        }
        Log.w(TAG, "floating dot still not shown after " + (attempt + 1) + " attempts: "
                + (lastFailure != null ? lastFailure : "?"));
    }

    public static boolean show() {
        if (dotView != null) {
            if (dotView.isAttachedToWindow()) {
                return true;
            }
            dotView = null;
            dotParams = null;
            controller = null;
        }
        final Context ctx = appContext;
        if (ctx == null) {
            return false;
        }
        if (!AirPlayPersistence.INSTANCE.loadLauncherBubble(ctx)) {
            lastFailure = "开关关闭";
            return false;
        }
        if (!permitted(ctx)) {
            lastFailure = "缺少“显示在其他应用上层”权限";
            Log.w(TAG, "floating dot skipped: overlay permission missing");
            return false;
        }
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            lastFailure = "拿不到 WindowManager";
            return false;
        }
        windows = wm;
        refreshArea(ctx);

        // 54dp dot (+50% from 36dp) + comfortable touch margin & progress ring room = 81dp window
        int winSize = dp(DOT_WINDOW_DP);
        final WindowManager.LayoutParams lp = overlayParams(winSize, winSize);
        final FloatingDotView view = new FloatingDotView(ctx);

        FloatingDotController.Host host = new FloatingDotController.Host() {
            @Override
            public void onTap() {
                handleDotTap(ctx);
            }

            @Override
            public void onLongPressMenu() {
                cancelHoldProgressOnly();
                view.setVisualState(FloatingDotController.VisualState.MENU_TRIGGERED);
                openMenu();
            }

            @Override
            public void onPositionChanged(int x, int y) {
                lp.x = x;
                lp.y = y;
                try {
                    WindowManager mgr = windows;
                    if (mgr != null && dotView == view) {
                        mgr.updateViewLayout(view, lp);
                    }
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onPositionSettled(int x, int y) {
                persistFreePosition(ctx, x, y);
            }

            @Override
            public void scheduleLongPress(long delayMs) {
                main.removeCallbacks(longPressTask);
                main.postDelayed(longPressTask, delayMs);
                startHoldProgress(view, delayMs);
            }

            @Override
            public void cancelLongPress() {
                main.removeCallbacks(longPressTask);
                cancelHoldProgressOnly();
            }

            @Override
            public void onVisualStateChanged(FloatingDotController.VisualState state) {
                view.setVisualState(state);
                if (state == FloatingDotController.VisualState.IDLE) {
                    scheduleIdleDim();
                } else {
                    wakeDotAlpha();
                }
            }
        };

        final FloatingDotController ctrl = new FloatingDotController(
                host,
                areaWidth,
                areaHeight,
                topInset,
                winSize,
                density * DRAG_SLOP_DP,
                LONG_PRESS_MS);

        SharedPreferences sp = ctx.getSharedPreferences(PREF_PLACE, Context.MODE_PRIVATE);
        int defaultX = Math.max(0, areaWidth - winSize - dp(12));
        int defaultY = Math.max(topInset, (areaHeight - winSize) / 2);
        int savedX = sp.getInt(KEY_FREE_X, defaultX);
        int savedY = sp.getInt(KEY_FREE_Y, defaultY);
        ctrl.setPosition(savedX, savedY);
        lp.x = ctrl.getPosX();
        lp.y = ctrl.getPosY();

        view.setOnTouchListener(new View.OnTouchListener() {
            private int activePointerId = MotionEvent.INVALID_POINTER_ID;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    activePointerId = event.getPointerId(0);
                    wakeDotAlpha();
                    ctrl.onDown(event.getRawX(), event.getRawY());
                    return true;
                }
                if (action == MotionEvent.ACTION_MOVE) {
                    if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        int idx = event.findPointerIndex(activePointerId);
                        if (idx >= 0) {
                            float rawX = idx == 0 ? event.getRawX() : (event.getRawX() - event.getX() + event.getX(idx));
                            float rawY = idx == 0 ? event.getRawY() : (event.getRawY() - event.getY() + event.getY(idx));
                            ctrl.onMove(rawX, rawY);
                        }
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_POINTER_UP) {
                    int idx = event.getActionIndex();
                    if (event.getPointerId(idx) == activePointerId) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID;
                        float rawX = idx == 0 ? event.getRawX() : (event.getRawX() - event.getX() + event.getX(idx));
                        float rawY = idx == 0 ? event.getRawY() : (event.getRawY() - event.getY() + event.getY(idx));
                        ctrl.onUp(rawX, rawY);
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_UP) {
                    if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID;
                        ctrl.onUp(event.getRawX(), event.getRawY());
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                    ctrl.onCancel();
                    return true;
                }
                return false;
            }
        });

        try {
            wm.addView(view, lp);
            dotView = view;
            dotParams = lp;
            controller = ctrl;
            lastFailure = null;
            excludeSystemGestures(view);
            scheduleIdleDim();
            Log.i(TAG, "floating dot shown pos=" + lp.x + "," + lp.y
                    + " size=" + winSize + " area=" + areaWidth + "x" + areaHeight);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "floating dot failed", e);
            String msg = e.getMessage() != null ? e.getMessage() : "";
            lastFailure = ("添加窗口失败：" + e.getClass().getSimpleName() + " " + msg).trim();
            Toast.makeText(ctx, "悬浮圆点未显示：" + lastFailure, Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private static void handleDotTap(Context ctx) {
        if (panel != null && !panel.isAttachedToWindow()) {
            panel = null;
        }
        boolean menuOpen = panel != null;

        Activity resumed = resumedScreen != null ? resumedScreen.get() : null;
        if (resumed != null && (resumed.isFinishing() || resumed.isDestroyed())) {
            resumed = null;
        }
        Activity fg = resumed;
        if (fg == null && !lifecycleRegistered) {
            Activity shown = shownScreen != null ? shownScreen.get() : null;
            if (shown != null && !shown.isFinishing() && !shown.isDestroyed()) {
                fg = shown;
            }
        }

        boolean hasFocus = false;
        if (fg != null) {
            try {
                hasFocus = fg.hasWindowFocus();
            } catch (Throwable ignored) {
                hasFocus = false;
            }
        }
        boolean isCarPlayActivity = fg instanceof CarPlayHostActivity;
        FloatingDotTapRouter.ForegroundScreen fgScreen = FloatingDotTapRouter.classifyForeground(
                fg != null, hasFocus, isCarPlayActivity);

        boolean carPlayActive = false;
        try {
            carPlayActive = CarPlayGlance.INSTANCE.snapshot().getConnected()
                    || CarPlayScreen.INSTANCE.current() != null;
        } catch (Throwable ignored) {
        }

        FloatingDotTapRouter.CachedBtState cachedBt =
                FloatingDotTapRouter.fromSwitcherState(FordBtAudioSwitcher.getCachedSourceState());

        FloatingDotTapRouter.Action action = FloatingDotTapRouter.decide(
                menuOpen, fgScreen, carPlayActive, cachedBt);

        recordDiag("tap: menu=" + menuOpen
                + " fg=" + (fg != null ? fg.getClass().getSimpleName() : "none")
                + " focus=" + hasFocus
                + " screen=" + fgScreen
                + " cp=" + carPlayActive
                + " bt=" + cachedBt
                + " -> " + action);

        if (action == FloatingDotTapRouter.Action.CLOSE_MENU) {
            closeMenu();
            return;
        }
        if (action == FloatingDotTapRouter.Action.LAUNCH_CARPLAY) {
            launchActivityWithRetry(ctx, CarPlayScreen.INSTANCE.target(ctx));
            return;
        }
        if (action == FloatingDotTapRouter.Action.LAUNCH_DIPLAY) {
            launchActivityWithRetry(ctx, DiPlayActivity.class);
            return;
        }
        if (action == FloatingDotTapRouter.Action.SWITCH_BT_NOW
                || action == FloatingDotTapRouter.Action.QUERY_THEN_SWITCH_BT) {
            boolean triggered = FordBtAudioSwitcher.ensureBluetoothFromDotTap(fg != null ? fg : ctx);
            if (triggered && action == FloatingDotTapRouter.Action.SWITCH_BT_NOW) {
                Toast.makeText(ctx, "正在切换到蓝牙音乐…", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static void cancelPendingLaunchRetry() {
        pendingLaunchSeq++;
        pendingLaunchStartedMs = 0L;
        if (pendingLaunchRetryTask != null) {
            main.removeCallbacks(pendingLaunchRetryTask);
            pendingLaunchRetryTask = null;
        }
    }

    private static void launchActivityWithRetry(final Context ctx, final Class<?> target) {
        cancelPendingLaunchRetry();
        final int seq = pendingLaunchSeq;
        pendingLaunchStartedMs = SystemClock.elapsedRealtime();

        boolean moved = tryMoveTaskToFront(ctx, target);
        boolean started = startTargetActivity(ctx, target, false);
        recordDiag("launch: target=" + target.getSimpleName()
                + " moveTask=" + moved + " start=" + started);

        scheduleLaunchRetry(ctx, target, seq, 0);
    }

    private static void scheduleLaunchRetry(
            final Context ctx,
            final Class<?> target,
            final int seq,
            final int retryIndex) {
        if (retryIndex >= LAUNCH_RETRY_DELAYS_MS.length) {
            return;
        }
        long delay = LAUNCH_RETRY_DELAYS_MS[retryIndex];
        long prevDelay = retryIndex > 0 ? LAUNCH_RETRY_DELAYS_MS[retryIndex - 1] : 0L;
        long waitMs = Math.max(200L, delay - prevDelay);

        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (seq != pendingLaunchSeq) {
                    return;
                }
                pendingLaunchRetryTask = null;
                Activity cur = resumedScreen != null ? resumedScreen.get() : null;
                if (cur != null && !cur.isFinishing() && !cur.isDestroyed()) {
                    try {
                        if (cur.hasWindowFocus()) {
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                boolean useLauncherFallback = (retryIndex >= 1 && target != DiPlayActivity.class);
                boolean moved = tryMoveTaskToFront(ctx, target);
                if (!moved && useLauncherFallback) {
                    moved = tryMoveTaskToFront(ctx, DiPlayActivity.class);
                }
                boolean sent = startTargetActivity(ctx, target, true);
                boolean launcherSent = false;
                if (useLauncherFallback) {
                    launcherSent = startLauncherFallback(ctx);
                }
                recordDiag("launch_retry#" + (retryIndex + 1)
                        + " target=" + target.getSimpleName()
                        + " moveTask=" + moved
                        + " pi=" + sent
                        + (useLauncherFallback ? (" launcher=" + launcherSent) : ""));
                scheduleLaunchRetry(ctx, target, seq, retryIndex + 1);
            }
        };
        pendingLaunchRetryTask = task;
        main.postDelayed(task, waitMs);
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
            recordDiag("moveTask err: " + t.getClass().getSimpleName());
        }
        return false;
    }

    private static boolean matchesClass(ComponentName comp, String className) {
        return comp != null && className.equals(comp.getClassName());
    }

    private static boolean startTargetActivity(Context ctx, Class<?> target, boolean preferPendingIntent) {
        Intent intent = new Intent(ctx, target);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (preferPendingIntent && sendActivityPendingIntent(ctx, intent, 7101)) {
            return true;
        }
        try {
            ctx.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "startActivity failed: " + target, t);
            recordDiag("startActivity err: " + t.getClass().getSimpleName());
            return sendActivityPendingIntent(ctx, intent, 7102);
        }
    }

    private static boolean startLauncherFallback(Context ctx) {
        try {
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (launch == null) {
                launch = new Intent(ctx, DiPlayActivity.class);
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (sendActivityPendingIntent(ctx, launch, 7103)) {
                return true;
            }
            ctx.startActivity(launch);
            return true;
        } catch (Throwable t) {
            recordDiag("launcherFallback err: " + t.getClass().getSimpleName());
            return false;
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
        } catch (Throwable t) {
            recordDiag("pi.send err: " + t.getClass().getSimpleName());
        }
        return false;
    }

    private static void recordDiag(String msg) {
        if (msg == null) {
            return;
        }
        Log.i(TAG, msg);
        synchronized (DIAG_LOCK) {
            if (DIAG_EVENTS.size() >= MAX_DIAG_EVENTS) {
                DIAG_EVENTS.removeFirst();
            }
            DIAG_EVENTS.addLast(DIAG_CLOCK.format(new Date()) + " " + msg);
        }
    }

    public static String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("\n--- Floating Dot (SYNC+) ---\n");
        Activity r = resumedScreen != null ? resumedScreen.get() : null;
        Activity s = shownScreen != null ? shownScreen.get() : null;
        sb.append("dotAttached=").append(dotView != null && dotView.isAttachedToWindow())
                .append(" panelOpen=").append(panel != null && panel.isAttachedToWindow())
                .append(" lifecycle=").append(lifecycleRegistered)
                .append(" resumed=").append(r != null ? r.getClass().getSimpleName() : "none")
                .append(" shown=").append(s != null ? s.getClass().getSimpleName() : "none")
                .append(" density=").append(density)
                .append(" area=").append(areaWidth).append('x').append(areaHeight)
                .append('\n');
        synchronized (DIAG_LOCK) {
            if (DIAG_EVENTS.isEmpty()) {
                sb.append("no dot events yet\n");
            } else {
                for (String line : DIAG_EVENTS) {
                    sb.append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static void wakeDotAlpha() {
        main.removeCallbacks(idleDimTask);
        FloatingDotView view = dotView;
        if (view != null) {
            view.animate().cancel();
            view.setAlpha(1.0f);
        }
    }

    private static void scheduleIdleDim() {
        main.removeCallbacks(idleDimTask);
        if (dotView != null && panel == null) {
            main.postDelayed(idleDimTask, IDLE_DIM_DELAY_MS);
        }
    }

    private static void startHoldProgress(final FloatingDotView view, long durationMs) {
        cancelHoldProgressOnly();
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(durationMs);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                Object val = animation.getAnimatedValue();
                if (val instanceof Float) {
                    view.setHoldProgress(((Float) val).floatValue());
                }
            }
        });
        anim.start();
        progressAnimator = anim;
    }

    private static void cancelHoldProgressOnly() {
        ValueAnimator anim = progressAnimator;
        progressAnimator = null;
        if (anim != null) {
            anim.cancel();
        }
        FloatingDotView view = dotView;
        if (view != null) {
            view.setHoldProgress(0f);
        }
    }

    private static void cancelHoldFeedback() {
        cancelHoldProgressOnly();
        FloatingDotView view = dotView;
        if (view != null) {
            view.setVisualState(FloatingDotController.VisualState.IDLE);
        }
    }

    private static void persistFreePosition(Context ctx, int x, int y) {
        try {
            ctx.getSharedPreferences(PREF_PLACE, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_FREE_X, x)
                    .putInt(KEY_FREE_Y, y)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private static void openMenu() {
        if (panel != null) {
            closeMenu();
            return;
        }
        final Context ctx = appContext;
        final WindowManager wm = windows;
        final FloatingDotController ctrl = controller;
        if (ctx == null || wm == null || ctrl == null) {
            return;
        }
        refreshArea(ctx);
        ctrl.updateViewport(areaWidth, areaHeight, topInset, dotParams != null ? dotParams.width : dp(DOT_WINDOW_DP));

        List<EdgeDockApps.Entry> entries = EdgeDockApps.INSTANCE.load(ctx);
        ArrayList<View> tiles = new ArrayList<View>();
        String selfPkg = ctx.getPackageName();
        for (int i = 0; i < entries.size(); i++) {
            final EdgeDockApps.Entry entry = entries.get(i);
            // Omit DiPlay entry from the long-press menu because tapping the dot returns to DiPlay
            if (selfPkg != null && selfPkg.equals(entry.getPkg())) {
                continue;
            }
            final boolean isDefault = EdgeDockApps.INSTANCE.isDefault(ctx, entry);
            tiles.add(buildTile(
                    ctx,
                    entry.getLabel(),
                    EdgeDockApps.INSTANCE.icon(ctx, entry),
                    new Runnable() {
                        @Override
                        public void run() {
                            EdgeDockApps.INSTANCE.launch(ctx, entry);
                            closeMenu();
                        }
                    },
                    new View.OnLongClickListener() {
                        @Override
                        public boolean onLongClick(View v) {
                            if (isDefault) {
                                Toast.makeText(ctx, "「" + entry.getLabel() + "」是固定项，不能删除", Toast.LENGTH_SHORT).show();
                                return true;
                            }
                            if (!EdgeDockApps.INSTANCE.remove(ctx, entry)) {
                                return false;
                            }
                            closeMenu();
                            openMenu();
                            Toast.makeText(ctx, "已删除「" + entry.getLabel() + "」，可以用「添加」再加回来", Toast.LENGTH_SHORT).show();
                            return true;
                        }
                    }));
        }

        // Fixed utility tiles: 添加 / 卸载 / 返回
        tiles.add(buildTile(ctx, "添加", buildGlyphCircleIcon("+", Color.argb(180, 255, 255, 255)), new Runnable() {
            @Override
            public void run() {
                closeMenu();
                try {
                    ctx.startActivity(new Intent(ctx, EdgeDockPickerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable ignored) {
                }
            }
        }, null));

        tiles.add(buildTile(ctx, "卸载", buildUninstallIcon(), new Runnable() {
            @Override
            public void run() {
                closeMenu();
                try {
                    AppUninstallerLogic.appendDiag(ctx.getFilesDir(), "dot_menu: start AppUninstallerActivity");
                    Intent intent = new Intent(ctx, AppUninstallerActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                    ctx.startActivity(intent);
                } catch (Throwable t) {
                    AppUninstallerLogic.appendDiag(ctx.getFilesDir(),
                            "dot_menu: start failed " + t.getClass().getSimpleName() + ":" + t.getMessage());
                    Log.w(TAG, "open AppUninstallerActivity failed", t);
                    Toast.makeText(ctx, "无法打开卸载管理页", Toast.LENGTH_SHORT).show();
                }
            }
        }, null));

        tiles.add(buildTile(ctx, "返回", buildBackIcon(ctx), new Runnable() {
            @Override
            public void run() {
                performBack();
            }
        }, null));

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(10), dp(10), dp(10), dp(10));

        int perRow = Math.min(4, Math.max(1, (areaWidth - dp(40)) / dp(78)));
        if (tiles.size() <= 4) {
            perRow = tiles.size();
        }
        for (int i = 0; i < tiles.size(); i += perRow) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            int end = Math.min(tiles.size(), i + perRow);
            for (int j = i; j < end; j++) {
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(74), LinearLayout.LayoutParams.WRAP_CONTENT);
                tlp.setMargins(dp(3), dp(3), dp(3), dp(3));
                row.addView(tiles.get(j), tlp);
            }
            container.addView(row);
        }

        container.setBackground(new GlassBackgroundDrawable(dp(24), dp(1)));
        WindowManager.LayoutParams mp = overlayParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT);
        mp.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;

        container.measure(
                View.MeasureSpec.makeMeasureSpec(areaWidth, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(areaHeight, View.MeasureSpec.AT_MOST));
        int[] origin = ctrl.computeMenuOrigin(
                container.getMeasuredWidth(), container.getMeasuredHeight(), dp(12), dp(12));
        mp.x = origin[0];
        mp.y = origin[1];

        container.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    closeMenu();
                    return true;
                }
                return false;
            }
        });
        container.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeMenu();
            }
        });

        try {
            wm.addView(container, mp);
            panel = container;
            wakeDotAlpha();
            main.removeCallbacks(dismissMenuTask);
            main.postDelayed(dismissMenuTask, MENU_AUTO_DISMISS_MS);
        } catch (Throwable t) {
            Log.w(TAG, "menu failed", t);
        }
    }

    private static void closeMenu() {
        main.removeCallbacks(dismissMenuTask);
        View p = panel;
        panel = null;
        if (p != null) {
            try {
                WindowManager wm = windows;
                if (wm != null) {
                    wm.removeViewImmediate(p);
                }
            } catch (Throwable ignored) {
            }
        }
        scheduleIdleDim();
    }

    private static void performBack() {
        closeMenu();
        Activity fg = resumedScreen != null ? resumedScreen.get() : null;
        if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
            boolean focused = false;
            try {
                focused = fg.hasWindowFocus();
            } catch (Throwable ignored) {
            }
            if (focused) {
                fg.onBackPressed();
                return;
            }
        }
        Context ctx = appContext;
        if (ctx == null) {
            return;
        }
        if (!AirPlayPersistence.INSTANCE.loadDockGlobalBack(ctx)) {
            Toast.makeText(ctx, "全局返回未开启：设置 → 边缘悬浮条 → 无障碍", Toast.LENGTH_LONG).show();
        } else if (EdgeDockService.Companion.requestGlobalBack() || WheelKeyService.Companion.requestGlobalBack()) {
            Log.i(TAG, "back via accessibility service");
        } else {
            Toast.makeText(ctx, "全局返回未生效：DiPlay 的无障碍服务未开启", Toast.LENGTH_LONG).show();
        }
    }

    private static LinearLayout buildTile(
            Context ctx,
            String label,
            Drawable icon,
            final Runnable onClick,
            View.OnLongClickListener onLongClick) {
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (onClick != null) {
                    onClick.run();
                }
            }
        });
        if (onLongClick != null) {
            tile.setOnLongClickListener(onLongClick);
        }

        ImageView iv = new ImageView(ctx);
        iv.setImageDrawable(icon);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tile.addView(iv, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(11.5f);
        tv.setTextColor(Color.parseColor("#1C1C1E"));
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(0, dp(5), 0, 0);
        tile.addView(tv, new LinearLayout.LayoutParams(dp(66), LinearLayout.LayoutParams.WRAP_CONTENT));
        return tile;
    }

    private static Drawable buildGlyphCircleIcon(final String glyph, int bgStrokeTint) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x2E1C1C1E);
        bg.setStroke(dp(1), 0x661C1C1E);
        bg.setSize(dp(44), dp(44));
        Drawable text = new GlyphDrawable(glyph, 0xE61C1C1E, density * 24f);
        return new LayerDrawable(new Drawable[]{bg, text});
    }

    private static Drawable buildUninstallIcon() {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x33D84315);
        bg.setStroke(dp(1), 0x88D84315);
        bg.setSize(dp(44), dp(44));
        Drawable text = new GlyphDrawable("×", 0xFFD84315, density * 24f);
        return new LayerDrawable(new Drawable[]{bg, text});
    }

    private static Drawable buildBackIcon(Context ctx) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x2E1C1C1E);
        bg.setStroke(dp(1), 0x661C1C1E);
        bg.setSize(dp(44), dp(44));
        try {
            int resId = ctx.getResources().getIdentifier("ic_dp_back", "drawable", ctx.getPackageName());
            if (resId != 0) {
                Drawable raw = ctx.getDrawable(resId);
                if (raw != null) {
                    Drawable icon = raw.mutate();
                    icon.setTint(0xE61C1C1E);
                    LayerDrawable ld = new LayerDrawable(new Drawable[]{bg, icon});
                    int inset = dp(11);
                    ld.setLayerInset(1, inset, inset, inset, inset);
                    return ld;
                }
            }
        } catch (Throwable ignored) {
        }
        return new LayerDrawable(new Drawable[]{bg, new GlyphDrawable("←", 0xE61C1C1E, density * 20f)});
    }

    private static WindowManager.LayoutParams overlayParams(int w, int h) {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                w,
                h,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        return lp;
    }

    private static void refreshArea(Context ctx) {
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        density = dm.density;
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        WindowManager wm = windows;
        if (wm != null && Build.VERSION.SDK_INT >= 30) {
            try {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                Insets insets = metrics.getWindowInsets().getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                w = metrics.getBounds().width() - insets.left - insets.right;
                h = metrics.getBounds().height() - insets.top - insets.bottom;
            } catch (Throwable ignored) {
            }
        }
        areaWidth = Math.max(1, w);
        areaHeight = Math.max(1, h);
        int statusH = 0;
        try {
            int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) {
                statusH = ctx.getResources().getDimensionPixelSize(id);
            }
        } catch (Throwable ignored) {
        }
        topInset = Math.min(statusH, dp(48));
    }

    private static void excludeSystemGestures(final View view) {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        view.post(new Runnable() {
            @Override
            public void run() {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w > 0 && h > 0) {
                    try {
                        view.setSystemGestureExclusionRects(Collections.singletonList(new Rect(0, 0, w, h)));
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static final class GlassBackgroundDrawable extends Drawable {
        private final float radius;
        private final float stroke;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF shape = new RectF();

        GlassBackgroundDrawable(float radius, float stroke) {
            this.radius = radius;
            this.stroke = stroke;
            border.setStyle(Paint.Style.STROKE);
            border.setColor(0x41FFFFFF);
            border.setStrokeWidth(stroke);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            shape.set(0f, 0f, b.width(), b.height());
            if (fill.getShader() == null && b.height() > 0) {
                fill.setShader(new LinearGradient(
                        0f, 0f, 0f, b.height(),
                        0xBAF6F8FC, 0xA6EAEFF7, Shader.TileMode.CLAMP));
            }
            canvas.drawRoundRect(shape, radius, radius, fill);
            shape.inset(stroke * 0.5f, stroke * 0.5f);
            canvas.drawRoundRect(shape, radius - stroke * 0.5f, radius - stroke * 0.5f, border);
        }

        @Override
        public void setAlpha(int alpha) {
            fill.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static final class GlyphDrawable extends Drawable {
        private final String glyph;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        GlyphDrawable(String glyph, int color, float textSizePx) {
            this.glyph = glyph;
            paint.setColor(color);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(textSizePx);
            paint.setFakeBoldText(true);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float y = b.exactCenterY() - (paint.ascent() + paint.descent()) * 0.5f;
            canvas.drawText(glyph, b.exactCenterX(), y, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
