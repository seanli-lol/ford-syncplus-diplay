package com.shilapi.xcertplay;

public final class CarPlayBackgroundSession {
    public static final CarPlayBackgroundSession INSTANCE = new CarPlayBackgroundSession();

    public final synchronized boolean hasSession() {
        return false;
    }
}
