package com.shilapi.xcertplay;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class AppUninstallerActivity extends Activity {
    private static final String TAG = "DiPlay-Uninstaller";
    private static final int REQ_UNINSTALL_CONFIRM = 7101;
    private static final int REQ_UNINSTALL_INTENT = 7102;
    private static final int REQ_APP_DETAILS = 7103;
    private static final String EXTRA_TARGET_PKG = "target_pkg";
    private static final String EXTRA_ATTEMPT_ID = "attempt_id";

    private static final long PI_CALLBACK_TIMEOUT_MS = 1800L;
    private static final long NO_FOCUS_WATCHDOG_MS = 950L;
    private static final long DETAILS_BOUNCE_THRESHOLD_MS = 1200L;
    private static final long RESULT_CASCADE_SETTLE_MS = 260L;
    private static final long ASYNC_RELOAD_DELAY_MS = 650L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private List<AppUninstallerLogic.AppEntry> allInstalled = new ArrayList<AppUninstallerLogic.AppEntry>();
    private Set<String> activeAdminPackages = new HashSet<String>();
    private String query = "";
    private boolean awaitingUninstallResult = false;
    private boolean explicitCloseRequested = false;
    private boolean activityResumed = false;
    private boolean windowFocused = false;

    private int activeAttemptId = 0;
    private AppUninstallerLogic.AppEntry activeEntry = null;
    private String lastAttemptedPkg = null;
    private AppUninstallerLogic.UninstallStep activeStep = null;
    private long stepStartedAtMs = 0L;
    private boolean stepSawFocusLoss = false;
    private boolean stepUserDialogLaunched = false;
    private boolean cascadedFromDetails = false;
    private Runnable pendingWatchdog = null;
    private Runnable pendingResultCheck = null;
    private Runnable pendingReload = null;

    private boolean uninstallReceiverRegistered = false;
    private boolean pkgRemovedReceiverRegistered = false;

    private LinearLayout listContainer;
    private TextView countView;
    private TextView statusView;
    private TextView emptyView;

    private final BroadcastReceiver uninstallStatusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            int attemptId = intent.getIntExtra(EXTRA_ATTEMPT_ID, -1);
            String pkg = intent.getStringExtra(EXTRA_TARGET_PKG);
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            diag("pi_status attempt=" + attemptId + " pkg=" + pkg + " status=" + status
                    + (msg != null ? (" msg=" + msg) : ""));

            if (attemptId != activeAttemptId || activeEntry == null) {
                return;
            }
            cancelWatchdog();

            if (status == PackageInstaller.STATUS_SUCCESS) {
                onUninstallCompleted(activeEntry);
                return;
            }
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) {
                    diag("pi_pending_no_intent -> cascade");
                    advanceToNextStep("PackageInstaller 未返回确认框");
                    return;
                }
                diag("pi_pending_intent action=" + confirm.getAction()
                        + " comp=" + (confirm.getComponent() != null ? confirm.getComponent().flattenToShortString() : "null")
                        + " flags=0x" + Integer.toHexString(confirm.getFlags()));
                stepUserDialogLaunched = true;
                stepStartedAtMs = SystemClock.elapsedRealtime();
                stepSawFocusLoss = false;
                try {
                    Intent forResult = new Intent(confirm);
                    forResult.setFlags(forResult.getFlags() & ~Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivityForResult(forResult, REQ_UNINSTALL_CONFIRM);
                    armNoFocusWatchdog(attemptId, activeStep);
                } catch (Throwable firstErr) {
                    diag("pi_confirm_forResult_err=" + firstErr.getClass().getSimpleName() + ":" + firstErr.getMessage());
                    try {
                        startActivity(confirm);
                        armNoFocusWatchdog(attemptId, activeStep);
                    } catch (Throwable secondErr) {
                        diag("pi_confirm_start_err=" + secondErr.getClass().getSimpleName() + ":" + secondErr.getMessage());
                        advanceToNextStep("系统卸载确认框启动失败");
                    }
                }
                return;
            }

            if (AppUninstallerLogic.isPolicyBlockedUninstall(status, msg)) {
                AppUninstallerLogic.AppEntry blockedEntry = activeEntry;
                lastAttemptedPkg = blockedEntry != null ? blockedEntry.packageName : lastAttemptedPkg;
                awaitingUninstallResult = false;
                clearActiveSession();
                refreshActiveAdminPackages();
                boolean isAdmin = blockedEntry != null && activeAdminPackages.contains(blockedEntry.packageName);
                String reason = msg != null && msg.length() > 0 ? msg : ("status=" + status);
                diag("policy_blocked pkg=" + (blockedEntry != null ? blockedEntry.packageName : "null")
                        + " isAdmin=" + isAdmin + " reason=" + reason);
                String notice = AppUninstallerLogic.buildPolicyBlockedNotice(
                        blockedEntry != null ? blockedEntry.label : null, isAdmin, reason);
                setStatus(notice);
                Toast.makeText(AppUninstallerActivity.this, notice, Toast.LENGTH_LONG).show();
                return;
            }

            long elapsed = SystemClock.elapsedRealtime() - stepStartedAtMs;
            boolean shouldCascade = AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                    status, stepUserDialogLaunched && stepSawFocusLoss, elapsed);
            if (shouldCascade) {
                advanceToNextStep("PackageInstaller 返回 status=" + status + (msg != null ? (" (" + msg + ")") : ""));
            } else {
                awaitingUninstallResult = false;
                setStatus("已取消卸载「" + activeEntry.label + "」");
                clearActiveSession();
            }
        }
    };

    private final BroadcastReceiver packageRemovedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())) {
                return;
            }
            if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                return;
            }
            Uri data = intent.getData();
            String removedPkg = data != null ? data.getSchemeSpecificPart() : null;
            diag("pkg_removed pkg=" + removedPkg);
            if (removedPkg != null && activeEntry != null && removedPkg.equals(activeEntry.packageName)) {
                onUninstallCompleted(activeEntry);
            } else {
                reloadInstalledApps();
            }
        }
    };

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private String uninstallStatusAction() {
        return getPackageName() + ".UNINSTALL_STATUS";
    }

    private void diag(String msg) {
        Log.i(TAG, msg);
        AppUninstallerLogic.appendDiag(getFilesDir(), msg);
    }

    private void setStatus(String text) {
        if (statusView == null) {
            return;
        }
        if (text == null || text.trim().length() == 0) {
            statusView.setVisibility(View.GONE);
            statusView.setText("");
        } else {
            statusView.setText(text);
            statusView.setVisibility(View.VISIBLE);
        }
    }

    private void registerCompatReceiver(BroadcastReceiver receiver, IntentFilter filter, boolean exported) {
        if (Build.VERSION.SDK_INT >= 33) {
            int flags = exported ? Context.RECEIVER_EXPORTED : Context.RECEIVER_NOT_EXPORTED;
            registerReceiver(receiver, filter, flags);
        } else {
            registerReceiver(receiver, filter);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#11141A"));
        root.setPadding(dp(24), dp(18), dp(24), dp(12));
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        root.requestFocus();

        // Top header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("应用卸载");
        title.setTextSize(22f);
        title.setTextColor(Color.WHITE);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("显示自行安装的第三方软件及本应用 · 关闭后彻底退出释放内存");
        subtitle.setTextSize(12.5f);
        subtitle.setTextColor(Color.parseColor("#9AA3B2"));
        subtitle.setPadding(0, dp(3), 0, 0);
        titleCol.addView(subtitle);

        header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = buildPillButton("关闭并释放内存", Color.parseColor("#C62828"), Color.WHITE);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeAndReleaseMemory();
            }
        });
        header.addView(closeBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(header);

        // Quick system entry toolbar
        HorizontalScrollView toolsScroll = new HorizontalScrollView(this);
        toolsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout toolsRow = new LinearLayout(this);
        toolsRow.setOrientation(LinearLayout.HORIZONTAL);
        toolsRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView sysAppsBtn = buildPillButton("系统应用管理", Color.parseColor("#2B3548"), Color.WHITE);
        sysAppsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSystemManageApps(null);
            }
        });
        addToolbarPill(toolsRow, sysAppsBtn);

        if (resolveNativeSettingsIntent() != null) {
            TextView settingsBtn = buildPillButton("原生设置", Color.parseColor("#2D4263"), Color.WHITE);
            settingsBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openNativeSettings();
                }
            });
            addToolbarPill(toolsRow, settingsBtn);
        }

        if (resolveDeveloperOptionsIntent() != null) {
            TextView devBtn = buildPillButton("开发者选项", Color.parseColor("#4A3B6B"), Color.WHITE);
            devBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openDeveloperOptions();
                }
            });
            addToolbarPill(toolsRow, devBtn);
        }

        if (resolveDeviceAdminIntent() != null) {
            TextView adminBtn = buildPillButton("设备管理器", Color.parseColor("#39455B"), Color.WHITE);
            adminBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openDeviceAdminSettings();
                }
            });
            addToolbarPill(toolsRow, adminBtn);
        }

        toolsScroll.addView(toolsRow, new HorizontalScrollView.LayoutParams(
                HorizontalScrollView.LayoutParams.WRAP_CONTENT, HorizontalScrollView.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams toolsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        toolsLp.topMargin = dp(12);
        root.addView(toolsScroll, toolsLp);

        // Search input
        EditText search = new EditText(this);
        search.setHint("搜索应用名称或包名");
        search.setHintTextColor(Color.parseColor("#7A8496"));
        search.setTextColor(Color.WHITE);
        search.setSingleLine(true);
        search.setTextSize(15f);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setColor(Color.parseColor("#1C222D"));
        searchBg.setCornerRadius(dp(10));
        searchBg.setStroke(dp(1), Color.parseColor("#2E3747"));
        search.setBackground(searchBg);
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                query = s != null ? s.toString() : "";
                renderList();
            }
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        searchLp.topMargin = dp(14);
        root.addView(search, searchLp);

        // Count status
        countView = new TextView(this);
        countView.setTextSize(12.5f);
        countView.setTextColor(Color.parseColor("#8D97A8"));
        countView.setPadding(dp(2), dp(10), dp(2), dp(4));
        root.addView(countView);

        // Live operation feedback line
        statusView = new TextView(this);
        statusView.setTextSize(12.5f);
        statusView.setTextColor(Color.parseColor("#64B5F6"));
        statusView.setPadding(dp(2), 0, dp(2), dp(6));
        statusView.setVisibility(View.GONE);
        root.addView(statusView);

        // Empty placeholder
        emptyView = new TextView(this);
        emptyView.setTextSize(15f);
        emptyView.setTextColor(Color.parseColor("#9AA3B2"));
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(0, dp(36), 0, dp(36));
        emptyView.setVisibility(View.GONE);
        root.addView(emptyView);

        // Scrollable app list
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(listContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        try {
            registerCompatReceiver(uninstallStatusReceiver, new IntentFilter(uninstallStatusAction()), false);
            uninstallReceiverRegistered = true;
        } catch (Throwable t) {
            diag("register uninstallStatusReceiver failed: " + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
        try {
            IntentFilter pkgFilter = new IntentFilter(Intent.ACTION_PACKAGE_REMOVED);
            pkgFilter.addDataScheme("package");
            registerCompatReceiver(packageRemovedReceiver, pkgFilter, true);
            pkgRemovedReceiverRegistered = true;
        } catch (Throwable t) {
            diag("register packageRemovedReceiver failed: " + t.getClass().getSimpleName() + ":" + t.getMessage());
        }

        reloadInstalledApps();
        logEnvironmentProbe();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (awaitingUninstallResult) {
            if (activeEntry != null && !isPackageInstalled(activeEntry.packageName)) {
                onUninstallCompleted(activeEntry);
                return;
            }
            if (maybeCascadeAfterDetailsBounce("onResume")) {
                return;
            }
            reloadInstalledApps();
            scheduleDelayedReload();
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        if (activeEntry != null || awaitingUninstallResult) {
            stepSawFocusLoss = true;
            if (activeStep != AppUninstallerLogic.UninstallStep.APP_DETAILS) {
                cancelWatchdog();
            }
        }
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        windowFocused = hasFocus;
        if (!hasFocus && (activeEntry != null || awaitingUninstallResult)) {
            stepSawFocusLoss = true;
            if (activeStep != AppUninstallerLogic.UninstallStep.APP_DETAILS) {
                cancelWatchdog();
            }
        } else if (hasFocus && awaitingUninstallResult) {
            maybeCascadeAfterDetailsBounce("windowFocus");
        }
    }

    private boolean maybeCascadeAfterDetailsBounce(String via) {
        if (activeStep != AppUninstallerLogic.UninstallStep.APP_DETAILS || activeEntry == null) {
            return false;
        }
        long elapsedMs = SystemClock.elapsedRealtime() - stepStartedAtMs;
        if (!stepSawFocusLoss || elapsedMs < 0L || elapsedMs >= DETAILS_BOUNCE_THRESHOLD_MS) {
            return false;
        }
        if (!isPackageInstalled(activeEntry.packageName)) {
            onUninstallCompleted(activeEntry);
            return true;
        }
        diag("details_bounce via=" + via + " pkg=" + activeEntry.packageName + " elapsedMs=" + elapsedMs);
        cascadedFromDetails = true;
        advanceToNextStep("应用详情页被系统拦截退回 (" + via + ", " + elapsedMs + "ms)");
        return true;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_UNINSTALL_CONFIRM
                && requestCode != REQ_UNINSTALL_INTENT
                && requestCode != REQ_APP_DETAILS) {
            return;
        }
        final int attemptId = activeAttemptId;
        final AppUninstallerLogic.AppEntry entry = activeEntry;
        final AppUninstallerLogic.UninstallStep step = activeStep;
        final long elapsedMs = SystemClock.elapsedRealtime() - stepStartedAtMs;
        final String checkPkg = entry != null ? entry.packageName : lastAttemptedPkg;
        final boolean stillInstalled = checkPkg != null && isPackageInstalled(checkPkg);
        diag("activity_result req=" + requestCode + " code=" + resultCode
                + " step=" + step + " elapsedMs=" + elapsedMs
                + " focusLoss=" + stepSawFocusLoss
                + " pkg=" + (checkPkg != null ? checkPkg : "none")
                + " stillInstalled=" + (checkPkg != null ? String.valueOf(stillInstalled) : "n/a"));

        cancelWatchdog();
        if (entry == null) {
            awaitingUninstallResult = false;
            lastAttemptedPkg = null;
            reloadInstalledApps();
            return;
        }
        if (!stillInstalled || resultCode == Activity.RESULT_OK) {
            if (!stillInstalled) {
                onUninstallCompleted(entry);
            } else {
                setStatus("正在完成卸载「" + entry.label + "」...");
                scheduleDelayedReload();
            }
            return;
        }

        // Wait briefly in case a singleTask activity is still taking foreground focus
        cancelResultCheck();
        pendingResultCheck = new Runnable() {
            @Override
            public void run() {
                pendingResultCheck = null;
                if (attemptId != activeAttemptId || activeEntry != entry) {
                    return;
                }
                boolean nowStillInstalled = isPackageInstalled(entry.packageName);
                if (!nowStillInstalled) {
                    onUninstallCompleted(entry);
                    return;
                }
                boolean hasFocusNow = activityResumed && windowFocused;
                if (AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        step, resultCode, elapsedMs, true, hasFocusNow)) {
                    diag("auto_cascade_after_result step=" + step + " code=" + resultCode + " elapsedMs=" + elapsedMs);
                    if (step == AppUninstallerLogic.UninstallStep.APP_DETAILS) {
                        cascadedFromDetails = true;
                    }
                    advanceToNextStep(step + " 未响应 (code=" + resultCode + ", " + elapsedMs + "ms)");
                } else {
                    awaitingUninstallResult = false;
                    reloadInstalledApps();
                    if (step == AppUninstallerLogic.UninstallStep.APP_DETAILS
                            || step == AppUninstallerLogic.UninstallStep.MANAGE_APPS) {
                        setStatus("已返回，如未完成卸载可点击「详情」或「系统应用管理」");
                    } else if (hasFocusNow) {
                        setStatus("未卸载「" + entry.label + "」，可点「详情」尝试在系统设置中卸载");
                    }
                    clearActiveSession();
                }
            }
        };
        main.postDelayed(pendingResultCheck, RESULT_CASCADE_SETTLE_MS);
    }

    @Override
    public void onBackPressed() {
        closeAndReleaseMemory();
    }

    private void closeAndReleaseMemory() {
        explicitCloseRequested = true;
        awaitingUninstallResult = false;
        clearActiveSession();
        if (listContainer != null) {
            listContainer.removeAllViews();
        }
        allInstalled.clear();
        if (Build.VERSION.SDK_INT >= 21) {
            finishAndRemoveTask();
        } else {
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        cancelWatchdog();
        cancelResultCheck();
        cancelDelayedReload();
        if (uninstallReceiverRegistered) {
            uninstallReceiverRegistered = false;
            try {
                unregisterReceiver(uninstallStatusReceiver);
            } catch (Throwable ignored) {
            }
        }
        if (pkgRemovedReceiverRegistered) {
            pkgRemovedReceiverRegistered = false;
            try {
                unregisterReceiver(packageRemovedReceiver);
            } catch (Throwable ignored) {
            }
        }
        if (listContainer != null) {
            listContainer.removeAllViews();
        }
        allInstalled.clear();
        boolean shouldKill = AppUninstallerLogic.shouldKillProcessOnDestroy(
                isFinishing() || explicitCloseRequested,
                isChangingConfigurations(),
                awaitingUninstallResult);
        super.onDestroy();
        if (shouldKill) {
            Log.i(TAG, "exiting :uninstaller process to release RAM");
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    Process.killProcess(Process.myPid());
                    System.exit(0);
                }
            }, 120L);
        }
    }

    private void cancelWatchdog() {
        if (pendingWatchdog != null) {
            main.removeCallbacks(pendingWatchdog);
            pendingWatchdog = null;
        }
    }

    private void cancelResultCheck() {
        if (pendingResultCheck != null) {
            main.removeCallbacks(pendingResultCheck);
            pendingResultCheck = null;
        }
    }

    private void cancelDelayedReload() {
        if (pendingReload != null) {
            main.removeCallbacks(pendingReload);
            pendingReload = null;
        }
    }

    private void clearActiveSession() {
        cancelWatchdog();
        cancelResultCheck();
        activeEntry = null;
        activeStep = null;
        stepSawFocusLoss = false;
        stepUserDialogLaunched = false;
        cascadedFromDetails = false;
    }

    private void scheduleDelayedReload() {
        cancelDelayedReload();
        pendingReload = new Runnable() {
            @Override
            public void run() {
                pendingReload = null;
                reloadInstalledApps();
            }
        };
        main.postDelayed(pendingReload, ASYNC_RELOAD_DELAY_MS);
    }

    private void onUninstallCompleted(AppUninstallerLogic.AppEntry entry) {
        String label = entry != null ? entry.label : "";
        diag("uninstall_completed pkg=" + (entry != null ? entry.packageName : "null"));
        awaitingUninstallResult = false;
        clearActiveSession();
        reloadInstalledApps();
        setStatus("已卸载「" + label + "」");
        Toast.makeText(this, "已卸载「" + label + "」", Toast.LENGTH_SHORT).show();
    }

    private boolean isPackageInstalled(String packageName) {
        if (packageName == null || packageName.length() == 0) {
            return false;
        }
        try {
            getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void logEnvironmentProbe() {
        try {
            PackageManager pm = getPackageManager();
            String samplePkg = getPackageName();
            List<AppUninstallerLogic.AppEntry> visible =
                    AppUninstallerLogic.filterThirdPartyApps(allInstalled, getPackageName(), "");
            if (!visible.isEmpty()) {
                samplePkg = visible.get(0).packageName;
            }
            Uri sampleUri = Uri.fromParts("package", samplePkg, null);

            StringBuilder sb = new StringBuilder();
            sb.append("probe api=").append(Build.VERSION.SDK_INT)
                    .append(" thirdParty=").append(visible.size());

            try {
                UserManager um = (UserManager) getSystemService(Context.USER_SERVICE);
                if (um != null) {
                    sb.append(" noUninstall=").append(um.hasUserRestriction(UserManager.DISALLOW_UNINSTALL_APPS))
                            .append(" noAppsCtrl=").append(um.hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL));
                }
            } catch (Throwable t) {
                sb.append(" umErr=").append(t.getClass().getSimpleName());
            }

            sb.append(" del=").append(describeHandlers(pm, new Intent(Intent.ACTION_DELETE, sampleUri)));
            sb.append(" uninst=").append(describeHandlers(pm, new Intent(Intent.ACTION_UNINSTALL_PACKAGE, sampleUri)));
            sb.append(" details=").append(describeHandlers(pm, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, sampleUri)));
            sb.append(" manage=").append(describeHandlers(pm, new Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)));
            sb.append(" settings=").append(describeHandlers(pm, new Intent(Settings.ACTION_SETTINGS)));
            sb.append(" devOpts=").append(describeHandlers(pm, new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)));
            sb.append(" adb=").append(readAdbEnabledState());
            Intent adminIntent = resolveDeviceAdminIntent();
            sb.append(" devAdmin=").append(adminIntent != null && adminIntent.resolveActivity(pm) != null
                    ? adminIntent.resolveActivity(pm).flattenToShortString() : "none");
            diag(sb.toString());

            // Dump all UserManager restrictions and DevicePolicyManager state for SYNC+ diagnosis
            try {
                UserManager um = (UserManager) getSystemService(Context.USER_SERVICE);
                if (um != null) {
                    Bundle restrictions = um.getUserRestrictions();
                    if (restrictions == null || restrictions.isEmpty()) {
                        diag("um_restrictions=none");
                    } else {
                        StringBuilder rsb = new StringBuilder("um_restrictions=");
                        int rc = 0;
                        for (String key : restrictions.keySet()) {
                            Object val = restrictions.get(key);
                            if (Boolean.TRUE.equals(val)) {
                                if (rc > 0) {
                                    rsb.append(',');
                                }
                                rsb.append(key);
                                rc++;
                            }
                        }
                        if (rc == 0) {
                            rsb.append("none");
                        }
                        diag(rsb.toString());
                    }
                }
            } catch (Throwable t) {
                diag("um_restrictions_err=" + t.getClass().getSimpleName());
            }

            try {
                DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (dpm != null) {
                    List<ComponentName> admins = dpm.getActiveAdmins();
                    StringBuilder asb = new StringBuilder("active_admins=");
                    if (admins == null || admins.isEmpty()) {
                        asb.append("none");
                    } else {
                        for (int i = 0; i < admins.size() && i < 8; i++) {
                            if (i > 0) {
                                asb.append(',');
                            }
                            asb.append(admins.get(i).flattenToShortString());
                        }
                    }
                    String[] ownerChecks = new String[]{
                            "com.baidu.bodyguard",
                            "com.android.managedprovisioning",
                            samplePkg
                    };
                    asb.append(" owners=");
                    int oc = 0;
                    for (int i = 0; i < ownerChecks.length; i++) {
                        String p = ownerChecks[i];
                        if (dpm.isDeviceOwnerApp(p)) {
                            if (oc > 0) asb.append(',');
                            asb.append("DO:").append(p);
                            oc++;
                        }
                        if (dpm.isProfileOwnerApp(p)) {
                            if (oc > 0) asb.append(',');
                            asb.append("PO:").append(p);
                            oc++;
                        }
                    }
                    if (oc == 0) {
                        asb.append("none");
                    }
                    diag(asb.toString());
                }
            } catch (Throwable t) {
                diag("dpm_err=" + t.getClass().getSimpleName());
            }

            try {
                AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
                if (am != null) {
                    List<AccessibilityServiceInfo> svcs =
                            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                    StringBuilder esb = new StringBuilder("a11y_enabled=");
                    if (svcs == null || svcs.isEmpty()) {
                        esb.append("none");
                    } else {
                        for (int i = 0; i < svcs.size() && i < 8; i++) {
                            if (i > 0) {
                                esb.append(',');
                            }
                            esb.append(svcs.get(i).getId());
                        }
                    }
                    diag(esb.toString());
                }
            } catch (Throwable t) {
                diag("a11y_err=" + t.getClass().getSimpleName());
            }

            try {
                PackageInfo bgInfo = pm.getPackageInfo("com.baidu.bodyguard", PackageManager.GET_ACTIVITIES);
                if (bgInfo != null && bgInfo.activities != null) {
                    StringBuilder bsb = new StringBuilder("bodyguard_acts=");
                    int bc = 0;
                    for (int i = 0; i < bgInfo.activities.length && bc < 10; i++) {
                        ActivityInfo ai = bgInfo.activities[i];
                        if (ai != null && ai.exported) {
                            if (bc > 0) {
                                bsb.append(',');
                            }
                            bsb.append(ai.name);
                            bc++;
                        }
                    }
                    if (bc == 0) {
                        bsb.append("none");
                    }
                    diag(bsb.toString());
                }
            } catch (Throwable ignored) {
            }

            // Also list system package-management packages once for Ford SYNC+ diagnostics
            StringBuilder pkgs = new StringBuilder("pm_pkgs=");
            int matched = 0;
            for (int i = 0; i < allInstalled.size(); i++) {
                String p = allInstalled.get(i).packageName;
                String lp = p.toLowerCase(Locale.ROOT);
                if (lp.contains("installer") || lp.contains("settings") || lp.contains("bodyguard")
                        || lp.contains("appmgr") || lp.contains("store") || lp.contains("market")
                        || lp.contains("uninstall") || lp.contains("manage")) {
                    if (matched > 0) {
                        pkgs.append(',');
                    }
                    pkgs.append(p);
                    matched++;
                }
            }
            if (matched == 0) {
                pkgs.append("none");
            }
            diag(pkgs.toString());
        } catch (Throwable t) {
            diag("probe_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    private String describeHandlers(PackageManager pm, Intent intent) {
        try {
            List<ResolveInfo> list = pm.queryIntentActivities(intent, 0);
            if (list == null || list.isEmpty()) {
                return "none";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size() && i < 4; i++) {
                ResolveInfo ri = list.get(i);
                if (ri == null || ri.activityInfo == null) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('|');
                }
                sb.append(ri.activityInfo.packageName).append('/').append(ri.activityInfo.name);
            }
            return sb.length() > 0 ? sb.toString() : "none";
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    private void reloadInstalledApps() {
        PackageManager pm = getPackageManager();
        ArrayList<AppUninstallerLogic.AppEntry> entries = new ArrayList<AppUninstallerLogic.AppEntry>();
        try {
            List<PackageInfo> packages = pm.getInstalledPackages(0);
            if (packages != null) {
                for (int i = 0; i < packages.size(); i++) {
                    PackageInfo pi = packages.get(i);
                    if (pi == null || pi.applicationInfo == null) {
                        continue;
                    }
                    ApplicationInfo ai = pi.applicationInfo;
                    boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    String label = pi.packageName;
                    try {
                        CharSequence cs = pm.getApplicationLabel(ai);
                        if (cs != null && cs.length() > 0) {
                            label = cs.toString();
                        }
                    } catch (Throwable ignored) {
                    }
                    String ver = pi.versionName != null ? pi.versionName : "";
                    entries.add(new AppUninstallerLogic.AppEntry(pi.packageName, label, ver, isSystem));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "failed to enumerate installed packages", t);
        }
        allInstalled = entries;
        refreshActiveAdminPackages();
        renderList();
    }

    private void refreshActiveAdminPackages() {
        HashSet<String> pkgs = new HashSet<String>();
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null) {
                List<ComponentName> admins = dpm.getActiveAdmins();
                if (admins != null) {
                    for (int i = 0; i < admins.size(); i++) {
                        ComponentName cn = admins.get(i);
                        if (cn != null && cn.getPackageName() != null) {
                            pkgs.add(cn.getPackageName());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        activeAdminPackages = pkgs;
    }

    private void addToolbarPill(LinearLayout row, View btn) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(10);
        row.addView(btn, lp);
    }

    private int readAdbEnabledState() {
        try {
            return Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private Intent resolveNativeSettingsIntent() {
        PackageManager pm = getPackageManager();
        Intent settings = new Intent(Settings.ACTION_SETTINGS);
        if (settings.resolveActivity(pm) != null) {
            return settings;
        }
        Intent info = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
        if (info.resolveActivity(pm) != null) {
            return info;
        }
        return null;
    }

    private void openNativeSettings() {
        Intent intent = resolveNativeSettingsIntent();
        if (intent == null) {
            setStatus("车机系统未提供原生设置入口");
            Toast.makeText(this, "车机系统未提供原生设置入口", Toast.LENGTH_SHORT).show();
            return;
        }
        ComponentName resolved = intent.resolveActivity(getPackageManager());
        int adbState = readAdbEnabledState();
        diag("open_native_settings resolved=" + (resolved != null ? resolved.flattenToShortString() : "null")
                + " adb=" + adbState);
        try {
            clearActiveSession();
            lastAttemptedPkg = null;
            awaitingUninstallResult = true;
            stepStartedAtMs = SystemClock.elapsedRealtime();
            stepSawFocusLoss = false;
            startActivityForResult(intent, REQ_APP_DETAILS);
            setStatus("已打开原生设置（当前 USB 调试：" + (adbState == 1 ? "已开启" : "未开启")
                    + "；可在「系统 → 关于」连点 7 次版本号解锁开发者选项）");
        } catch (Throwable t) {
            diag("open_native_settings_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            setStatus("无法打开原生设置");
            Toast.makeText(this, "无法打开原生设置", Toast.LENGTH_SHORT).show();
        }
    }

    private Intent resolveDeveloperOptionsIntent() {
        PackageManager pm = getPackageManager();
        Intent dev = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        if (dev.resolveActivity(pm) != null) {
            return dev;
        }
        Intent direct = new Intent();
        direct.setComponent(new ComponentName("com.android.settings", "com.android.settings.DevelopmentSettings"));
        if (direct.resolveActivity(pm) != null) {
            return direct;
        }
        Intent about = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
        if (about.resolveActivity(pm) != null) {
            return about;
        }
        return null;
    }

    private void openDeveloperOptions() {
        Intent intent = resolveDeveloperOptionsIntent();
        if (intent == null) {
            setStatus("车机系统未开放开发者选项入口");
            Toast.makeText(this, "车机系统未开放开发者选项入口", Toast.LENGTH_SHORT).show();
            return;
        }
        ComponentName resolved = intent.resolveActivity(getPackageManager());
        int adbState = readAdbEnabledState();
        diag("open_dev_options resolved=" + (resolved != null ? resolved.flattenToShortString() : "null")
                + " adb=" + adbState);
        try {
            clearActiveSession();
            lastAttemptedPkg = null;
            awaitingUninstallResult = true;
            stepStartedAtMs = SystemClock.elapsedRealtime();
            stepSawFocusLoss = false;
            startActivityForResult(intent, REQ_APP_DETAILS);
            String hint = "已请求打开开发者选项（当前 USB 调试：" + (adbState == 1 ? "已开启" : "未开启")
                    + "）；若未弹出，请先点「原生设置 → 系统 → 关于」连点 7 次版本号";
            setStatus(hint);
        } catch (Throwable t) {
            diag("open_dev_options_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            Intent fallback = resolveNativeSettingsIntent();
            if (fallback != null) {
                openNativeSettings();
            } else {
                setStatus("无法打开开发者选项");
                Toast.makeText(this, "无法打开开发者选项", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Intent resolveDeviceAdminIntent() {
        PackageManager pm = getPackageManager();
        Intent direct = new Intent();
        direct.setComponent(new ComponentName("com.android.settings", "com.android.settings.DeviceAdminSettings"));
        if (direct.resolveActivity(pm) != null) {
            return direct;
        }
        Intent security = new Intent(Settings.ACTION_SECURITY_SETTINGS);
        if (security.resolveActivity(pm) != null) {
            return security;
        }
        return null;
    }

    private void openDeviceAdminSettings() {
        Intent intent = resolveDeviceAdminIntent();
        if (intent == null) {
            setStatus("车机系统未提供设备管理器设置页面");
            Toast.makeText(this, "车机系统未提供设备管理器设置页面", Toast.LENGTH_SHORT).show();
            return;
        }
        ComponentName resolved = intent.resolveActivity(getPackageManager());
        diag("open_device_admin resolved=" + (resolved != null ? resolved.flattenToShortString() : "null"));
        try {
            awaitingUninstallResult = true;
            stepStartedAtMs = SystemClock.elapsedRealtime();
            startActivityForResult(intent, REQ_APP_DETAILS);
            setStatus("已打开设备管理器，请取消目标应用的激活后再返回卸载");
        } catch (Throwable t) {
            diag("open_device_admin_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            setStatus("无法打开设备管理器设置");
        }
    }

    private void renderList() {
        if (listContainer == null) {
            return;
        }
        listContainer.removeAllViews();
        List<AppUninstallerLogic.AppEntry> visible =
                AppUninstallerLogic.filterThirdPartyApps(allInstalled, getPackageName(), query);

        countView.setText("共 " + visible.size() + " 个可卸载的第三方软件");
        if (visible.isEmpty()) {
            emptyView.setVisibility(View.VISIBLE);
            emptyView.setText(query.trim().length() > 0
                    ? "没有找到匹配「" + query.trim() + "」的第三方软件"
                    : "当前没有可卸载的第三方软件");
            return;
        }
        emptyView.setVisibility(View.GONE);
        PackageManager pm = getPackageManager();
        for (int i = 0; i < visible.size(); i++) {
            listContainer.addView(buildAppRow(visible.get(i), pm));
        }
    }

    private View buildAppRow(final AppUninstallerLogic.AppEntry entry, PackageManager pm) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#19202B"));
        cardBg.setCornerRadius(dp(12));
        cardBg.setStroke(dp(1), Color.parseColor("#273142"));
        row.setBackground(cardBg);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(8);
        row.setLayoutParams(rowLp);

        ImageView iconView = new ImageView(this);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        try {
            Drawable icon = pm.getApplicationIcon(entry.packageName);
            iconView.setImageDrawable(icon);
        } catch (Throwable ignored) {
        }
        row.addView(iconView, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setPadding(dp(14), 0, dp(12), 0);

        TextView nameTv = new TextView(this);
        nameTv.setText(entry.label);
        nameTv.setTextSize(16f);
        nameTv.setTextColor(Color.WHITE);
        nameTv.setMaxLines(1);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(nameTv);

        TextView metaTv = new TextView(this);
        String meta = entry.versionName.length() > 0
                ? (entry.packageName + " · v" + entry.versionName)
                : entry.packageName;
        if (AppUninstallerLogic.isSelfPackage(entry, getPackageName())) {
            meta = meta + " · 本应用";
        }
        if (activeAdminPackages.contains(entry.packageName)) {
            meta = meta + " · 已激活设备管理器";
        }
        metaTv.setText(meta);
        metaTv.setTextSize(12f);
        metaTv.setTextColor(Color.parseColor("#8D97A8"));
        metaTv.setMaxLines(1);
        metaTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        metaTv.setPadding(0, dp(2), 0, 0);
        textCol.addView(metaTv);

        row.addView(textCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView detailsBtn = buildPillButton("详情", Color.parseColor("#2E3B52"), Color.WHITE);
        detailsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openDetailsDirectly(entry);
            }
        });
        LinearLayout.LayoutParams detailsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        detailsLp.rightMargin = dp(8);
        row.addView(detailsBtn, detailsLp);

        TextView uninstallBtn = buildPillButton("卸载", Color.parseColor("#D84315"), Color.WHITE);
        View.OnClickListener clickListener = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                triggerUninstall(entry);
            }
        };
        uninstallBtn.setOnClickListener(clickListener);
        row.setOnClickListener(clickListener);
        row.addView(uninstallBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private TextView buildPillButton(String text, int bgColor, int textColor) {
        TextView btn = new TextView(this);
        btn.setText(text);
        btn.setTextSize(14f);
        btn.setTextColor(textColor);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(16), dp(9), dp(16), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(999));
        btn.setBackground(bg);
        btn.setClickable(true);
        btn.setFocusable(true);
        return btn;
    }

    private void openDetailsDirectly(final AppUninstallerLogic.AppEntry entry) {
        clearActiveSession();
        activeAttemptId++;
        activeEntry = entry;
        lastAttemptedPkg = entry.packageName;
        activeStep = AppUninstallerLogic.UninstallStep.APP_DETAILS;
        awaitingUninstallResult = true;
        diag("click_details attempt=" + activeAttemptId + " pkg=" + entry.packageName);
        runStep(AppUninstallerLogic.UninstallStep.APP_DETAILS);
    }

    private void triggerUninstall(final AppUninstallerLogic.AppEntry entry) {
        clearActiveSession();
        activeAttemptId++;
        activeEntry = entry;
        lastAttemptedPkg = entry.packageName;
        awaitingUninstallResult = true;
        diag("click_uninstall attempt=" + activeAttemptId + " pkg=" + entry.packageName + " label=" + entry.label);
        setStatus("正在请求卸载「" + entry.label + "」...");
        runStep(AppUninstallerLogic.UninstallStep.PACKAGE_INSTALLER);
    }

    private void advanceToNextStep(String reason) {
        AppUninstallerLogic.AppEntry entry = activeEntry;
        AppUninstallerLogic.UninstallStep prev = activeStep;
        AppUninstallerLogic.UninstallStep next = AppUninstallerLogic.nextStepAfter(prev);
        diag("cascade attempt=" + activeAttemptId + " from=" + prev + " to=" + next + " reason=" + reason);
        if (entry == null) {
            awaitingUninstallResult = false;
            return;
        }
        if (next == null) {
            awaitingUninstallResult = false;
            clearActiveSession();
            String msg = "车机系统拦截了所有卸载入口，无法卸载「" + entry.label + "」（可在 DiPlay 导出日志排查）";
            setStatus(msg);
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            return;
        }
        runStep(next);
    }

    private void runStep(AppUninstallerLogic.UninstallStep step) {
        final AppUninstallerLogic.AppEntry entry = activeEntry;
        if (entry == null) {
            awaitingUninstallResult = false;
            return;
        }
        final int attemptId = activeAttemptId;
        activeStep = step;
        stepStartedAtMs = SystemClock.elapsedRealtime();
        stepSawFocusLoss = false;
        stepUserDialogLaunched = false;
        cancelWatchdog();
        cancelResultCheck();

        String pkg = entry.packageName;
        Uri pkgUri = Uri.fromParts("package", pkg, null);

        if (step == AppUninstallerLogic.UninstallStep.PACKAGE_INSTALLER) {
            if (Build.VERSION.SDK_INT < 21 || !uninstallReceiverRegistered) {
                advanceToNextStep("PackageInstaller 不可用");
                return;
            }
            try {
                PackageInstaller pi = getPackageManager().getPackageInstaller();
                Intent callback = new Intent(uninstallStatusAction());
                callback.setPackage(getPackageName());
                callback.putExtra(EXTRA_TARGET_PKG, pkg);
                callback.putExtra(EXTRA_ATTEMPT_ID, attemptId);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) {
                    flags |= 0x02000000; // PendingIntent.FLAG_MUTABLE
                }
                PendingIntent sender = PendingIntent.getBroadcast(this, attemptId, callback, flags);
                diag("step_pi_call attempt=" + attemptId + " pkg=" + pkg);
                pi.uninstall(pkg, sender.getIntentSender());
                pendingWatchdog = new Runnable() {
                    @Override
                    public void run() {
                        pendingWatchdog = null;
                        if (attemptId != activeAttemptId || activeStep != AppUninstallerLogic.UninstallStep.PACKAGE_INSTALLER) {
                            return;
                        }
                        if (!isPackageInstalled(entry.packageName)) {
                            onUninstallCompleted(entry);
                            return;
                        }
                        if (activityResumed && windowFocused && !stepSawFocusLoss) {
                            advanceToNextStep("PackageInstaller 回调超时");
                        }
                    }
                };
                main.postDelayed(pendingWatchdog, PI_CALLBACK_TIMEOUT_MS);
            } catch (Throwable t) {
                diag("step_pi_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                advanceToNextStep("PackageInstaller 异常: " + t.getClass().getSimpleName());
            }
            return;
        }

        if (step == AppUninstallerLogic.UninstallStep.ACTION_DELETE) {
            Intent del = new Intent(Intent.ACTION_DELETE, pkgUri);
            ComponentName resolved = del.resolveActivity(getPackageManager());
            diag("step_delete resolved=" + (resolved != null ? resolved.flattenToShortString() : "null"));
            if (resolved == null) {
                advanceToNextStep("ACTION_DELETE 无可用组件");
                return;
            }
            try {
                startActivityForResult(del, REQ_UNINSTALL_INTENT);
                armNoFocusWatchdog(attemptId, step);
            } catch (Throwable t) {
                diag("step_delete_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                advanceToNextStep("ACTION_DELETE 启动失败");
            }
            return;
        }

        if (step == AppUninstallerLogic.UninstallStep.ACTION_UNINSTALL_PACKAGE) {
            Intent uninstall = new Intent(Intent.ACTION_UNINSTALL_PACKAGE, pkgUri);
            uninstall.putExtra(Intent.EXTRA_RETURN_RESULT, true);
            ComponentName resolved = uninstall.resolveActivity(getPackageManager());
            diag("step_uninst resolved=" + (resolved != null ? resolved.flattenToShortString() : "null"));
            if (resolved == null) {
                advanceToNextStep("ACTION_UNINSTALL_PACKAGE 无可用组件");
                return;
            }
            try {
                startActivityForResult(uninstall, REQ_UNINSTALL_INTENT);
                armNoFocusWatchdog(attemptId, step);
            } catch (Throwable t) {
                diag("step_uninst_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                advanceToNextStep("ACTION_UNINSTALL_PACKAGE 启动失败");
            }
            return;
        }

        if (step == AppUninstallerLogic.UninstallStep.APP_DETAILS) {
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri);
            ComponentName resolved = details.resolveActivity(getPackageManager());
            diag("step_details resolved=" + (resolved != null ? resolved.flattenToShortString() : "null"));
            if (resolved == null) {
                cascadedFromDetails = true;
                advanceToNextStep("应用详情页无可用组件");
                return;
            }
            try {
                startActivityForResult(details, REQ_APP_DETAILS);
                setStatus("正在打开「" + entry.label + "」的系统应用详情页...");
                armNoFocusWatchdog(attemptId, step);
            } catch (Throwable t) {
                diag("step_details_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
                cascadedFromDetails = true;
                advanceToNextStep("应用详情页启动失败");
            }
            return;
        }

        if (step == AppUninstallerLogic.UninstallStep.MANAGE_APPS) {
            if (!openSystemManageApps(entry)) {
                advanceToNextStep("系统应用管理页不可用");
            } else {
                armNoFocusWatchdog(attemptId, step);
            }
        }
    }

    private boolean openSystemManageApps(AppUninstallerLogic.AppEntry entry) {
        String[] actions = new String[]{
                Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
                Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS
        };
        for (int i = 0; i < actions.length; i++) {
            Intent intent = new Intent(actions[i]);
            ComponentName resolved = intent.resolveActivity(getPackageManager());
            diag("step_manage action=" + actions[i]
                    + " resolved=" + (resolved != null ? resolved.flattenToShortString() : "null"));
            if (resolved == null) {
                continue;
            }
            try {
                if (entry == null) {
                    lastAttemptedPkg = null;
                }
                awaitingUninstallResult = true;
                activeStep = AppUninstallerLogic.UninstallStep.MANAGE_APPS;
                stepStartedAtMs = SystemClock.elapsedRealtime();
                stepSawFocusLoss = false;
                startActivityForResult(intent, REQ_APP_DETAILS);
                String hint;
                if (entry != null && cascadedFromDetails) {
                    hint = "系统拦截了应用详情直达，已打开系统应用管理，请找到「" + entry.label + "」";
                } else if (entry != null) {
                    hint = "已打开系统应用管理，请找到「" + entry.label + "」操作";
                } else {
                    hint = "已打开系统应用管理";
                }
                cascadedFromDetails = false;
                setStatus(hint);
                Toast.makeText(this, hint, Toast.LENGTH_SHORT).show();
                return true;
            } catch (Throwable t) {
                diag("step_manage_err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            }
        }
        cascadedFromDetails = false;
        if (entry == null) {
            setStatus("车机系统未提供系统应用管理页面");
            Toast.makeText(this, "车机系统未提供系统应用管理页面", Toast.LENGTH_SHORT).show();
        }
        return false;
    }

    private void armNoFocusWatchdog(final int attemptId, final AppUninstallerLogic.UninstallStep step) {
        cancelWatchdog();
        pendingWatchdog = new Runnable() {
            @Override
            public void run() {
                pendingWatchdog = null;
                if (attemptId != activeAttemptId || activeStep != step || activeEntry == null) {
                    return;
                }
                if (!isPackageInstalled(activeEntry.packageName)) {
                    onUninstallCompleted(activeEntry);
                    return;
                }
                boolean stuckOnDetails = (step == AppUninstallerLogic.UninstallStep.APP_DETAILS)
                        && activityResumed && windowFocused;
                if (stuckOnDetails || (activityResumed && windowFocused && !stepSawFocusLoss)) {
                    diag("no_focus_watchdog_fired step=" + step + " pkg=" + activeEntry.packageName
                            + " focusLoss=" + stepSawFocusLoss);
                    if (step == AppUninstallerLogic.UninstallStep.APP_DETAILS) {
                        cascadedFromDetails = true;
                    }
                    advanceToNextStep(step + " 未弹出界面");
                }
            }
        };
        main.postDelayed(pendingWatchdog, NO_FOCUS_WATCHDOG_MS);
    }
}
