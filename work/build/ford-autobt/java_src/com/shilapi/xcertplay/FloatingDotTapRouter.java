package com.shilapi.xcertplay;

public final class FloatingDotTapRouter {

    public enum ForegroundScreen {
        EXTERNAL_APP,
        DIPLAY_HOME,
        CARPLAY
    }

    public enum CachedBtState {
        UNKNOWN,
        BLUETOOTH,
        OTHER
    }

    public enum Action {
        CLOSE_MENU,
        LAUNCH_DIPLAY,
        LAUNCH_CARPLAY,
        BT_ALREADY_READY,
        SWITCH_BT_NOW,
        QUERY_THEN_SWITCH_BT,
        NO_OP
    }

    private FloatingDotTapRouter() {
    }

    public static ForegroundScreen classifyForeground(
            boolean hasResumedActivity,
            boolean hasWindowFocus,
            boolean isCarPlayActivity) {
        if (!hasResumedActivity || !hasWindowFocus) {
            return ForegroundScreen.EXTERNAL_APP;
        }
        return isCarPlayActivity ? ForegroundScreen.CARPLAY : ForegroundScreen.DIPLAY_HOME;
    }

    public static Action decide(
            boolean menuOpen,
            ForegroundScreen foreground,
            boolean carPlayActive,
            CachedBtState cachedBtState) {
        if (menuOpen) {
            return Action.CLOSE_MENU;
        }
        if (foreground == ForegroundScreen.EXTERNAL_APP) {
            return carPlayActive ? Action.LAUNCH_CARPLAY : Action.LAUNCH_DIPLAY;
        }
        if (foreground == ForegroundScreen.DIPLAY_HOME) {
            return carPlayActive ? Action.LAUNCH_CARPLAY : Action.NO_OP;
        }
        if (foreground == ForegroundScreen.CARPLAY) {
            if (cachedBtState == CachedBtState.BLUETOOTH) {
                return Action.BT_ALREADY_READY;
            }
            if (cachedBtState == CachedBtState.OTHER) {
                return Action.SWITCH_BT_NOW;
            }
            return Action.QUERY_THEN_SWITCH_BT;
        }
        return Action.NO_OP;
    }

    public static CachedBtState fromSwitcherState(int rawState) {
        if (rawState == 1) {
            return CachedBtState.BLUETOOTH;
        }
        if (rawState == 2) {
            return CachedBtState.OTHER;
        }
        return CachedBtState.UNKNOWN;
    }
}
