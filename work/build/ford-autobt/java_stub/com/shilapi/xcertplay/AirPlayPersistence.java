package com.shilapi.xcertplay;

import android.content.Context;

public final class AirPlayPersistence {
    public static final AirPlayPersistence INSTANCE = new AirPlayPersistence();

    public final boolean loadWirelessEnabled(Context context) {
        return true;
    }

    public final void saveWirelessEnabled(Context context, boolean z) {
    }

    public final boolean loadLauncherBubble(Context context) {
        return false;
    }

    public final boolean loadDockGlobalBack(Context context) {
        return false;
    }
}
