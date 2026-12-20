package com.shilapi.xcertplay;

import android.content.Context;
import android.graphics.drawable.Drawable;
import java.util.Collections;
import java.util.List;

public final class EdgeDockApps {
    public static final EdgeDockApps INSTANCE = new EdgeDockApps();

    public static final class Entry {
        public final String getAction() {
            return null;
        }

        public final String getCls() {
            return "";
        }

        public final String getKey() {
            return "";
        }

        public final String getLabel() {
            return "";
        }

        public final String getPkg() {
            return "";
        }
    }

    public final List<Entry> load(Context context) {
        return Collections.emptyList();
    }

    public final boolean isDefault(Context context, Entry entry) {
        return false;
    }

    public final Drawable icon(Context context, Entry entry) {
        return null;
    }

    public final boolean launch(Context context, Entry entry) {
        return false;
    }

    public final boolean remove(Context context, Entry entry) {
        return false;
    }
}
