package com.shilapi.xcertplay;

import android.content.Context;

public final class DiPlayPreferences {
    public static final DiPlayPreferences INSTANCE = new DiPlayPreferences();

    public final DefaultConnectionMode defaultConnectionMode(Context context) {
        return DefaultConnectionMode.LAST_USED;
    }
}
