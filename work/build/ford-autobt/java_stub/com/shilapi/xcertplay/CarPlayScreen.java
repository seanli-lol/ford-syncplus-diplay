package com.shilapi.xcertplay;

import android.content.Context;

public final class CarPlayScreen {
    public static final CarPlayScreen INSTANCE = new CarPlayScreen();

    public final CarPlayHostActivity current() {
        return null;
    }

    public final Class<? extends CarPlayHostActivity> target(Context context) {
        return CarPlayHostActivity.class;
    }
}
