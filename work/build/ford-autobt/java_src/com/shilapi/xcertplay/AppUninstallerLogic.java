package com.shilapi.xcertplay;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class AppUninstallerLogic {

    public static final int RESULT_OK_CODE = -1;
    public static final int RESULT_CANCELED_CODE = 0;
    public static final int RESULT_FIRST_USER_CODE = 1;

    public static final int PI_STATUS_PENDING_USER_ACTION = -1;
    public static final int PI_STATUS_SUCCESS = 0;
    public static final int PI_STATUS_FAILURE_BLOCKED = 2;
    public static final int PI_STATUS_FAILURE_ABORTED = 3;

    public static final long IMMEDIATE_EXIT_THRESHOLD_MS = 800L;

    private static final String DIAG_DIR_NAME = "logs";
    private static final String DIAG_FILE_NAME = "uninstaller_diag.log";
    private static final int DIAG_MAX_BYTES = 16384;
    private static final int DIAG_KEEP_LINES = 80;

    public static final class AppEntry {
        public final String packageName;
        public final String label;
        public final String versionName;
        public final boolean systemApp;

        public AppEntry(String packageName, String label, String versionName, boolean systemApp) {
            this.packageName = packageName != null ? packageName : "";
            this.label = (label != null && label.trim().length() > 0) ? label.trim() : this.packageName;
            this.versionName = versionName != null ? versionName : "";
            this.systemApp = systemApp;
        }
    }

    public enum UninstallDispatchResult {
        SYSTEM_UNINSTALL_OPENED,
        APP_DETAILS_FALLBACK_OPENED,
        UNAVAILABLE
    }

    public enum UninstallStep {
        PACKAGE_INSTALLER,
        ACTION_DELETE,
        ACTION_UNINSTALL_PACKAGE,
        APP_DETAILS,
        MANAGE_APPS
    }

    public interface UninstallLauncher {
        boolean launchSystemUninstall(String packageName);
        boolean launchAppDetails(String packageName);
    }

    private AppUninstallerLogic() {
    }

    public static UninstallStep nextStepAfter(UninstallStep current) {
        if (current == null) {
            return UninstallStep.PACKAGE_INSTALLER;
        }
        if (current == UninstallStep.PACKAGE_INSTALLER) {
            return UninstallStep.ACTION_DELETE;
        }
        if (current == UninstallStep.ACTION_DELETE) {
            return UninstallStep.ACTION_UNINSTALL_PACKAGE;
        }
        if (current == UninstallStep.ACTION_UNINSTALL_PACKAGE) {
            return UninstallStep.APP_DETAILS;
        }
        if (current == UninstallStep.APP_DETAILS) {
            return UninstallStep.MANAGE_APPS;
        }
        return null;
    }

    public static boolean shouldAutoCascadeOnActivityResult(
            UninstallStep step,
            int resultCode,
            long elapsedMs,
            boolean stillInstalled,
            boolean activityHasFocus) {
        if (!stillInstalled || resultCode == RESULT_OK_CODE) {
            return false;
        }
        if (step == null || nextStepAfter(step) == null) {
            return false;
        }
        if (!activityHasFocus) {
            return false;
        }
        if (elapsedMs < IMMEDIATE_EXIT_THRESHOLD_MS) {
            return true;
        }
        if (resultCode == RESULT_FIRST_USER_CODE
                && (step == UninstallStep.PACKAGE_INSTALLER
                || step == UninstallStep.ACTION_DELETE
                || step == UninstallStep.ACTION_UNINSTALL_PACKAGE)) {
            return true;
        }
        return false;
    }

    public static boolean isPolicyBlockedUninstall(int status, String message) {
        if (status != PI_STATUS_FAILURE_BLOCKED && message == null) {
            return false;
        }
        String upper = message != null ? message.toUpperCase(Locale.ROOT) : "";
        return upper.contains("DELETE_FAILED_USER_RESTRICTED")
                || upper.contains("DELETE_FAILED_DEVICE_POLICY_MANAGER")
                || upper.contains("DELETE_FAILED_OWNER_BLOCKED")
                || status == PI_STATUS_FAILURE_BLOCKED;
    }

    public static boolean shouldAutoCascadeOnPackageInstallerStatus(
            int status,
            boolean userSawDialog,
            long elapsedMs) {
        if (status == PI_STATUS_SUCCESS || status == PI_STATUS_PENDING_USER_ACTION) {
            return false;
        }
        if (status == PI_STATUS_FAILURE_BLOCKED) {
            return false;
        }
        if (status == PI_STATUS_FAILURE_ABORTED && userSawDialog && elapsedMs >= IMMEDIATE_EXIT_THRESHOLD_MS) {
            return false;
        }
        return true;
    }

    public static UninstallDispatchResult requestUninstall(String packageName, UninstallLauncher launcher) {
        if (packageName == null || packageName.trim().length() == 0 || launcher == null) {
            return UninstallDispatchResult.UNAVAILABLE;
        }
        String pkg = packageName.trim();
        try {
            if (launcher.launchSystemUninstall(pkg)) {
                return UninstallDispatchResult.SYSTEM_UNINSTALL_OPENED;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (launcher.launchAppDetails(pkg)) {
                return UninstallDispatchResult.APP_DETAILS_FALLBACK_OPENED;
            }
        } catch (Throwable ignored) {
        }
        return UninstallDispatchResult.UNAVAILABLE;
    }

    public static boolean shouldKillProcessOnDestroy(
            boolean isFinishing,
            boolean isChangingConfigurations,
            boolean awaitingUninstallResult) {
        return isFinishing && !isChangingConfigurations && !awaitingUninstallResult;
    }

    public static boolean isUninstallerProcessName(String processName) {
        return processName != null && processName.endsWith(":uninstaller");
    }

    public static boolean isUninstallerProcess() {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[128];
            int n = fis.read(buf);
            if (n <= 0) {
                return false;
            }
            int end = n;
            for (int i = 0; i < n; i++) {
                if (buf[i] == 0) {
                    end = i;
                    break;
                }
            }
            String name = new String(buf, 0, end, StandardCharsets.UTF_8).trim();
            return isUninstallerProcessName(name);
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static boolean isSelfPackage(AppEntry entry, String selfPackage) {
        return entry != null && selfPackage != null && selfPackage.equals(entry.packageName);
    }

    public static String buildPolicyBlockedNotice(String label, boolean isAdmin, String reason) {
        String safeLabel = (label != null && label.trim().length() > 0) ? label.trim() : "该应用";
        String safeReason = (reason != null && reason.trim().length() > 0) ? reason.trim() : "USER_RESTRICTED";
        if (isAdmin) {
            return "「" + safeLabel + "」已激活设备管理器，需先点右上角「设备管理器」取消激活后再卸载";
        }
        return "车机系统底层锁死了卸载权限 (" + safeReason
                + ")：可在「系统应用管理」尝试强行停止/清除数据/停用；彻底删除需通过开发者选项开启 USB 调试后用电脑 ADB 或恢复出厂设置";
    }

    public static List<AppEntry> filterThirdPartyApps(
            List<AppEntry> installed,
            String selfPackage,
            String rawQuery) {
        if (installed == null || installed.isEmpty()) {
            return Collections.emptyList();
        }
        String query = rawQuery != null ? rawQuery.trim().toLowerCase(Locale.ROOT) : "";
        ArrayList<AppEntry> result = new ArrayList<AppEntry>();
        for (int i = 0; i < installed.size(); i++) {
            AppEntry entry = installed.get(i);
            if (entry == null || entry.systemApp) {
                continue;
            }
            if (query.length() > 0) {
                String lowerLabel = entry.label.toLowerCase(Locale.ROOT);
                String lowerPkg = entry.packageName.toLowerCase(Locale.ROOT);
                if (!lowerLabel.contains(query) && !lowerPkg.contains(query)) {
                    continue;
                }
            }
            result.add(entry);
        }
        Collections.sort(result, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                int cmp = a.label.toLowerCase(Locale.ROOT).compareTo(b.label.toLowerCase(Locale.ROOT));
                if (cmp != 0) {
                    return cmp;
                }
                return a.packageName.compareTo(b.packageName);
            }
        });
        return result;
    }

    public static void appendDiag(File filesDir, String message) {
        if (filesDir == null || message == null) {
            return;
        }
        try {
            File dir = new File(filesDir, DIAG_DIR_NAME);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File f = new File(dir, DIAG_FILE_NAME);
            SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
            String line = sdf.format(new Date()) + " " + message.replace('\n', ' ') + "\n";

            if (f.exists() && f.length() > DIAG_MAX_BYTES) {
                List<String> lines = readLines(f);
                int start = Math.max(0, lines.size() - (DIAG_KEEP_LINES / 2));
                StringBuilder trimmed = new StringBuilder();
                for (int i = start; i < lines.size(); i++) {
                    trimmed.append(lines.get(i)).append('\n');
                }
                trimmed.append(line);
                FileOutputStream fos = null;
                try {
                    fos = new FileOutputStream(f, false);
                    fos.write(trimmed.toString().getBytes(StandardCharsets.UTF_8));
                } finally {
                    if (fos != null) {
                        try {
                            fos.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                return;
            }

            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(f, true);
                fos.write(line.getBytes(StandardCharsets.UTF_8));
            } finally {
                if (fos != null) {
                    try {
                        fos.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static String readDiagReport(File filesDir) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n--- App Uninstaller (SYNC+) ---\n");
        if (filesDir == null) {
            sb.append("unavailable (filesDir=null)\n");
            return sb.toString();
        }
        try {
            File f = new File(new File(filesDir, DIAG_DIR_NAME), DIAG_FILE_NAME);
            if (!f.exists() || f.length() <= 0L) {
                sb.append("no uninstaller events yet\n");
                return sb.toString();
            }
            List<String> lines = readLines(f);
            if (lines.isEmpty()) {
                sb.append("no uninstaller events yet\n");
                return sb.toString();
            }
            int start = Math.max(0, lines.size() - DIAG_KEEP_LINES);
            for (int i = start; i < lines.size(); i++) {
                sb.append(lines.get(i)).append('\n');
            }
        } catch (Throwable t) {
            sb.append("read failed: ").append(t.getClass().getSimpleName()).append('\n');
        }
        return sb.toString();
    }

    private static List<String> readLines(File f) {
        ArrayList<String> out = new ArrayList<String>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.length() > 0) {
                    out.add(line);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }
}
