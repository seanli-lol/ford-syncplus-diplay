package com.shilapi.xcertplay.glance;

public final class CarPlayGlance {
    public static final CarPlayGlance INSTANCE = new CarPlayGlance();

    public static final class Snapshot {
        public final boolean getConnected() {
            return false;
        }
    }

    public final Snapshot snapshot() {
        return new Snapshot();
    }
}
