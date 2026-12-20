package com.shilapi.xcertplay;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

public final class AppUninstallerLogicTest {

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    private static void testFilterIncludesSelfExcludesSystemAndSupportsSearch() {
        List<AppUninstallerLogic.AppEntry> installed = Arrays.asList(
                new AppUninstallerLogic.AppEntry("com.android.settings", "系统设置", "8.1", true),
                new AppUninstallerLogic.AppEntry("com.shihab.diplay", "DiPlay", "0.2.22", false),
                new AppUninstallerLogic.AppEntry("com.netease.cloudmusic", "网易云音乐", "9.0", false),
                new AppUninstallerLogic.AppEntry("com.autonavi.amapauto", "高德地图车机版", "7.5", false),
                new AppUninstallerLogic.AppEntry("com.bilibili.app.in", "Bilibili", "3.2", false)
        );

        List<AppUninstallerLogic.AppEntry> allUserApps =
                AppUninstallerLogic.filterThirdPartyApps(installed, "com.shihab.diplay", "");
        assertEquals(4, allUserApps.size(), "must exclude system apps while including DiPlay itself");
        assertEquals("com.bilibili.app.in", allUserApps.get(0).packageName, "sorted alphabetically (Bilibili first)");
        assertEquals("com.shihab.diplay", allUserApps.get(1).packageName, "DiPlay included in list");
        assertEquals(Boolean.TRUE, Boolean.valueOf(AppUninstallerLogic.isSelfPackage(allUserApps.get(1), "com.shihab.diplay")),
                "DiPlay identified as self package");
        assertEquals(Boolean.FALSE, Boolean.valueOf(AppUninstallerLogic.isSelfPackage(allUserApps.get(0), "com.shihab.diplay")),
                "other app is not self package");
        assertEquals("com.netease.cloudmusic", allUserApps.get(2).packageName, "third user app");
        assertEquals("com.autonavi.amapauto", allUserApps.get(3).packageName, "fourth user app");

        // Search by label (case-insensitive)
        List<AppUninstallerLogic.AppEntry> byLabel =
                AppUninstallerLogic.filterThirdPartyApps(installed, "com.shihab.diplay", "bili");
        assertEquals(1, byLabel.size(), "case-insensitive label search");
        assertEquals("com.bilibili.app.in", byLabel.get(0).packageName, "matched Bilibili");

        // Search for DiPlay itself
        List<AppUninstallerLogic.AppEntry> bySelf =
                AppUninstallerLogic.filterThirdPartyApps(installed, "com.shihab.diplay", "diplay");
        assertEquals(1, bySelf.size(), "can search DiPlay itself");
        assertEquals("com.shihab.diplay", bySelf.get(0).packageName, "matched DiPlay");

        // Search by package name
        List<AppUninstallerLogic.AppEntry> byPkg =
                AppUninstallerLogic.filterThirdPartyApps(installed, "com.shihab.diplay", "amapauto");
        assertEquals(1, byPkg.size(), "package name search");
        assertEquals("com.autonavi.amapauto", byPkg.get(0).packageName, "matched Amap Auto");
    }

    private static void testPolicyBlockedNoticeMessage() {
        String adminMsg = AppUninstallerLogic.buildPolicyBlockedNotice("简悬浮 Pro", true, "DELETE_FAILED_USER_RESTRICTED");
        if (!adminMsg.contains("设备管理器")) {
            throw new AssertionError("admin notice should mention 设备管理器: " + adminMsg);
        }
        String osLockMsg = AppUninstallerLogic.buildPolicyBlockedNotice("简悬浮 Pro", false, "DELETE_FAILED_USER_RESTRICTED");
        if (osLockMsg.contains("设备管理器")) {
            throw new AssertionError("non-admin OS lock notice should NOT blame 设备管理器: " + osLockMsg);
        }
        if (!osLockMsg.contains("系统应用管理") || !osLockMsg.contains("开发者选项") || !osLockMsg.contains("ADB")) {
            throw new AssertionError("non-admin OS lock notice missing guidance: " + osLockMsg);
        }
    }

    private static void testNonAdbUninstallFallsBackToAppDetailsWhenSystemDialogUnavailable() {
        final String[] lastCalled = new String[2];
        AppUninstallerLogic.UninstallLauncher dialogWorks = new AppUninstallerLogic.UninstallLauncher() {
            @Override
            public boolean launchSystemUninstall(String packageName) {
                lastCalled[0] = "uninstall:" + packageName;
                return true;
            }

            @Override
            public boolean launchAppDetails(String packageName) {
                lastCalled[1] = "details:" + packageName;
                return true;
            }
        };
        assertEquals(
                AppUninstallerLogic.UninstallDispatchResult.SYSTEM_UNINSTALL_OPENED,
                AppUninstallerLogic.requestUninstall("com.example.foo", dialogWorks),
                "should open system uninstall dialog when available");
        assertEquals("uninstall:com.example.foo", lastCalled[0], "system uninstall called with package");
        assertEquals(null, lastCalled[1], "fallback must not be called when system dialog opens");

        AppUninstallerLogic.UninstallLauncher dialogBlocked = new AppUninstallerLogic.UninstallLauncher() {
            @Override
            public boolean launchSystemUninstall(String packageName) {
                throw new SecurityException("blocked by headunit");
            }

            @Override
            public boolean launchAppDetails(String packageName) {
                lastCalled[1] = "details:" + packageName;
                return true;
            }
        };
        assertEquals(
                AppUninstallerLogic.UninstallDispatchResult.APP_DETAILS_FALLBACK_OPENED,
                AppUninstallerLogic.requestUninstall("com.example.bar", dialogBlocked),
                "should automatically fall back to system app details when uninstall dialog fails");
        assertEquals("details:com.example.bar", lastCalled[1], "app details called with package");

        AppUninstallerLogic.UninstallLauncher bothBlocked = new AppUninstallerLogic.UninstallLauncher() {
            @Override
            public boolean launchSystemUninstall(String packageName) {
                return false;
            }

            @Override
            public boolean launchAppDetails(String packageName) {
                return false;
            }
        };
        assertEquals(
                AppUninstallerLogic.UninstallDispatchResult.UNAVAILABLE,
                AppUninstallerLogic.requestUninstall("com.example.baz", bothBlocked),
                "returns UNAVAILABLE when neither system uninstall nor app details is available");
    }

    private static void testProcessKillDecisionOnlyKillsWhenClosing() {
        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.shouldKillProcessOnDestroy(true, false, false)),
                "explicit close/back must kill :uninstaller process to release RAM");

        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldKillProcessOnDestroy(true, false, true)),
                "must NOT kill process while awaiting system uninstall dialog result");

        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldKillProcessOnDestroy(true, true, false)),
                "must NOT kill process during configuration change");

        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldKillProcessOnDestroy(false, false, false)),
                "must NOT kill process if activity is not finishing");

        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.isUninstallerProcessName("com.shihab.diplay:uninstaller")),
                "matches :uninstaller process suffix");
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.isUninstallerProcessName("com.shihab.diplay")),
                "main DiPlay process is not uninstaller process");
    }

    private static void testUninstallStepCascadeOrder() {
        assertEquals(
                AppUninstallerLogic.UninstallStep.PACKAGE_INSTALLER,
                AppUninstallerLogic.nextStepAfter(null),
                "null starts at PACKAGE_INSTALLER");
        assertEquals(
                AppUninstallerLogic.UninstallStep.ACTION_DELETE,
                AppUninstallerLogic.nextStepAfter(AppUninstallerLogic.UninstallStep.PACKAGE_INSTALLER),
                "PACKAGE_INSTALLER -> ACTION_DELETE");
        assertEquals(
                AppUninstallerLogic.UninstallStep.ACTION_UNINSTALL_PACKAGE,
                AppUninstallerLogic.nextStepAfter(AppUninstallerLogic.UninstallStep.ACTION_DELETE),
                "ACTION_DELETE -> ACTION_UNINSTALL_PACKAGE");
        assertEquals(
                AppUninstallerLogic.UninstallStep.APP_DETAILS,
                AppUninstallerLogic.nextStepAfter(AppUninstallerLogic.UninstallStep.ACTION_UNINSTALL_PACKAGE),
                "ACTION_UNINSTALL_PACKAGE -> APP_DETAILS");
        assertEquals(
                AppUninstallerLogic.UninstallStep.MANAGE_APPS,
                AppUninstallerLogic.nextStepAfter(AppUninstallerLogic.UninstallStep.APP_DETAILS),
                "APP_DETAILS -> MANAGE_APPS");
        assertEquals(
                null,
                AppUninstallerLogic.nextStepAfter(AppUninstallerLogic.UninstallStep.MANAGE_APPS),
                "MANAGE_APPS is terminal");
    }

    private static void testAutoCascadeOnActivityResult() {
        // Immediate exit (<800ms) while still installed and focused => cascade
        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.ACTION_DELETE,
                        AppUninstallerLogic.RESULT_CANCELED_CODE,
                        120L,
                        true,
                        true)),
                "immediate silent exit must auto-cascade");

        // RESULT_FIRST_USER even after >=800ms on uninstall dialog steps => cascade
        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.ACTION_UNINSTALL_PACKAGE,
                        AppUninstallerLogic.RESULT_FIRST_USER_CODE,
                        2500L,
                        true,
                        true)),
                "RESULT_FIRST_USER indicates OEM failure and must auto-cascade");

        // User saw dialog >=800ms and pressed Cancel (RESULT_CANCELED) => do NOT cascade
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.ACTION_DELETE,
                        AppUninstallerLogic.RESULT_CANCELED_CODE,
                        1500L,
                        true,
                        true)),
                "deliberate user cancel after >=800ms must not auto-cascade");

        // App already uninstalled => do NOT cascade
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.ACTION_DELETE,
                        AppUninstallerLogic.RESULT_CANCELED_CODE,
                        50L,
                        false,
                        true)),
                "already uninstalled package must not cascade");

        // RESULT_OK => do NOT cascade
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.ACTION_DELETE,
                        AppUninstallerLogic.RESULT_OK_CODE,
                        50L,
                        true,
                        true)),
                "RESULT_OK must not cascade");

        // Activity does not have focus (dialog still covering us) => do NOT cascade
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.ACTION_DELETE,
                        AppUninstallerLogic.RESULT_CANCELED_CODE,
                        50L,
                        true,
                        false)),
                "must not cascade while another window holds focus");

        // Terminal step MANAGE_APPS => do NOT cascade
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnActivityResult(
                        AppUninstallerLogic.UninstallStep.MANAGE_APPS,
                        AppUninstallerLogic.RESULT_CANCELED_CODE,
                        50L,
                        true,
                        true)),
                "terminal step has no next step");
    }

    private static void testAutoCascadeOnPackageInstallerStatus() {
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                        AppUninstallerLogic.PI_STATUS_SUCCESS, true, 100L)),
                "STATUS_SUCCESS must not cascade");
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                        AppUninstallerLogic.PI_STATUS_PENDING_USER_ACTION, false, 10L)),
                "STATUS_PENDING_USER_ACTION must not cascade");
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                        AppUninstallerLogic.PI_STATUS_FAILURE_ABORTED, true, 1200L)),
                "user cancel after seeing dialog >=800ms must not cascade");
        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                        AppUninstallerLogic.PI_STATUS_FAILURE_ABORTED, false, 1200L)),
                "aborted without user seeing dialog must cascade");
        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                        AppUninstallerLogic.PI_STATUS_FAILURE_ABORTED, true, 200L)),
                "immediate abort <800ms must cascade");
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.shouldAutoCascadeOnPackageInstallerStatus(
                        AppUninstallerLogic.PI_STATUS_FAILURE_BLOCKED, true, 2000L)),
                "STATUS_FAILURE_BLOCKED (2) must NOT blindly stack ACTION_DELETE");
        assertEquals(
                Boolean.TRUE,
                Boolean.valueOf(AppUninstallerLogic.isPolicyBlockedUninstall(
                        AppUninstallerLogic.PI_STATUS_FAILURE_BLOCKED,
                        "DELETE_FAILED_USER_RESTRICTED: DELETE_FAILED_USER_RESTRICTED")),
                "DELETE_FAILED_USER_RESTRICTED must be recognized as policy blocked");
        assertEquals(
                Boolean.FALSE,
                Boolean.valueOf(AppUninstallerLogic.isPolicyBlockedUninstall(
                        AppUninstallerLogic.PI_STATUS_FAILURE_ABORTED, "USER_CANCELED")),
                "USER_CANCELED is not policy blocked");
    }

    private static void testDiagnosticFileRoundTrip() throws Exception {
        String nullReport = AppUninstallerLogic.readDiagReport(null);
        if (!nullReport.contains("unavailable")) {
            throw new AssertionError("expected unavailable for null filesDir: " + nullReport);
        }

        File tmpDir = Files.createTempDirectory("uninstaller-diag-test").toFile();
        try {
            String emptyReport = AppUninstallerLogic.readDiagReport(tmpDir);
            if (!emptyReport.contains("no uninstaller events yet")) {
                throw new AssertionError("expected empty marker: " + emptyReport);
            }

            AppUninstallerLogic.appendDiag(tmpDir, "probe: ACTION_DELETE=1");
            AppUninstallerLogic.appendDiag(tmpDir, "step: PACKAGE_INSTALLER -> ACTION_DELETE");

            String report = AppUninstallerLogic.readDiagReport(tmpDir);
            if (!report.contains("--- App Uninstaller (SYNC+) ---")) {
                throw new AssertionError("missing report header: " + report);
            }
            if (!report.contains("probe: ACTION_DELETE=1")
                    || !report.contains("step: PACKAGE_INSTALLER -> ACTION_DELETE")) {
                throw new AssertionError("missing appended lines: " + report);
            }

            // Write enough lines to trigger trimming (>16KB) and verify latest line survives
            for (int i = 0; i < 350; i++) {
                AppUninstallerLogic.appendDiag(tmpDir, "bulk-line-" + i + " padding-payload-0123456789abcdef0123456789");
            }
            String trimmedReport = AppUninstallerLogic.readDiagReport(tmpDir);
            if (!trimmedReport.contains("bulk-line-349")) {
                throw new AssertionError("latest line missing after trim");
            }
        } finally {
            File logFile = new File(new File(tmpDir, "logs"), "uninstaller_diag.log");
            logFile.delete();
            new File(tmpDir, "logs").delete();
            tmpDir.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        testFilterIncludesSelfExcludesSystemAndSupportsSearch();
        testPolicyBlockedNoticeMessage();
        testNonAdbUninstallFallsBackToAppDetailsWhenSystemDialogUnavailable();
        testProcessKillDecisionOnlyKillsWhenClosing();
        testUninstallStepCascadeOrder();
        testAutoCascadeOnActivityResult();
        testAutoCascadeOnPackageInstallerStatus();
        testDiagnosticFileRoundTrip();
        System.out.println("AppUninstallerLogicTest: ALL PASSED");
    }
}
