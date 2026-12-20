package com.shilapi.xcertplay;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;

public final class FordConnectionPolicy {
    private static final String TAG = "DiPlay-ConnPolicy";
    private static final String USB_ATTACH_ALIAS = "com.shilapi.xcertplay.CarPlayUsbAttachAlias";
    private static final String ACTION_USB_ATTACHED = "android.hardware.usb.action.USB_DEVICE_ATTACHED";
    private static final int APPLE_VENDOR_ID = 1452; // 0x05AC
    private static final int MAX_HISTORY = 24;

    private static final Object LOCK = new Object();
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static final ArrayDeque<String> HISTORY = new ArrayDeque<String>(32);

    private FordConnectionPolicy() {
    }

    public static DefaultConnectionMode getMode(Context context) {
        if (context == null) {
            return DefaultConnectionMode.LAST_USED;
        }
        try {
            DefaultConnectionMode mode = DiPlayPreferences.INSTANCE.defaultConnectionMode(context);
            return mode != null ? mode : DefaultConnectionMode.LAST_USED;
        } catch (Throwable t) {
            Log.w(TAG, "read defaultConnectionMode failed", t);
            return DefaultConnectionMode.LAST_USED;
        }
    }

    public static boolean hasAttachedAppleUsbDevice(Context context) {
        if (context == null) {
            return false;
        }
        try {
            Object svc = context.getSystemService("usb");
            if (!(svc instanceof UsbManager)) {
                return false;
            }
            HashMap<String, UsbDevice> devices = ((UsbManager) svc).getDeviceList();
            if (devices == null || devices.isEmpty()) {
                return false;
            }
            for (UsbDevice dev : devices.values()) {
                if (dev != null && dev.getVendorId() == APPLE_VENDOR_ID) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "query UsbManager devices failed", t);
        }
        return false;
    }

    public static boolean isUsbAttachIntent(Intent intent) {
        return intent != null && ACTION_USB_ATTACHED.equals(intent.getAction());
    }

    public static void syncUsbAttachComponent(Context context) {
        if (context == null) {
            return;
        }
        syncUsbAttachComponent(context, getMode(context));
    }

    public static void syncUsbAttachComponent(Context context, DefaultConnectionMode mode) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        boolean enableAlias = (mode != DefaultConnectionMode.WIRELESS);
        int targetState = enableAlias
                ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        try {
            PackageManager pm = app.getPackageManager();
            if (pm == null) {
                return;
            }
            ComponentName cn = new ComponentName(app.getPackageName(), USB_ATTACH_ALIAS);
            int curState = pm.getComponentEnabledSetting(cn);
            if (curState != targetState) {
                pm.setComponentEnabledSetting(cn, targetState, PackageManager.DONT_KILL_APP);
                log("usbAttachAlias -> " + (enableAlias ? "ENABLED" : "DISABLED") + " (mode=" + modeLabel(mode) + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncUsbAttachComponent failed", t);
            log("usbAttachAlias sync failed: " + t.getClass().getSimpleName());
        }
    }

    public static void onModeSaved(Context context, DefaultConnectionMode mode) {
        if (context == null || mode == null) {
            return;
        }
        syncUsbAttachComponent(context, mode);
        try {
            if (mode == DefaultConnectionMode.WIRELESS) {
                AirPlayPersistence.INSTANCE.saveWirelessEnabled(context, true);
            } else if (mode == DefaultConnectionMode.USB) {
                AirPlayPersistence.INSTANCE.saveWirelessEnabled(context, false);
            } else {
                boolean usbPresent = hasAttachedAppleUsbDevice(context);
                AirPlayPersistence.INSTANCE.saveWirelessEnabled(context, !usbPresent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "sync wirelessEnabled on mode save failed", t);
        }
        log("mode saved -> " + modeLabel(mode));
    }

    public static boolean shouldIgnoreColdUsbLaunch(Context context, Intent intent) {
        if (!isUsbAttachIntent(intent)) {
            return false;
        }
        DefaultConnectionMode mode = getMode(context);
        if (mode == DefaultConnectionMode.WIRELESS) {
            log("ignored cold USB launch (mode=wireless)");
            return true;
        }
        return false;
    }

    public static boolean shouldHandleUsbAttachment(Context context, Intent intent) {
        if (!isUsbAttachIntent(intent)) {
            return false;
        }
        DefaultConnectionMode mode = getMode(context);
        if (mode == DefaultConnectionMode.WIRELESS) {
            log("ignored USB attach (mode=wireless)");
            return false;
        }
        return true;
    }

    public static boolean allowBluetoothAutoConnect(Context context) {
        DefaultConnectionMode mode = getMode(context);
        if (mode == DefaultConnectionMode.USB) {
            log("blocked BT auto-connect (mode=usb)");
            return false;
        }
        return true;
    }

    public static boolean resolveAutoConnectWireless(Context context) {
        DefaultConnectionMode mode = getMode(context);
        if (mode == DefaultConnectionMode.WIRELESS) {
            return true;
        }
        if (mode == DefaultConnectionMode.USB) {
            return false;
        }
        // AUTO (LAST_USED): wired USB has higher priority than wireless
        boolean usbAttached = hasAttachedAppleUsbDevice(context);
        log("auto-connect (mode=auto): usbAttached=" + usbAttached + " -> " + (usbAttached ? "USB" : "WIRELESS"));
        return !usbAttached;
    }

    public static boolean resolveConnectWireless(Context context, boolean requestedWireless) {
        DefaultConnectionMode mode = getMode(context);
        if (mode == DefaultConnectionMode.WIRELESS) {
            if (!requestedWireless) {
                log("connect coerced USB -> WIRELESS (mode=wireless)");
            }
            return true;
        }
        if (mode == DefaultConnectionMode.USB) {
            if (requestedWireless) {
                log("connect coerced WIRELESS -> USB (mode=usb)");
            }
            return false;
        }
        // AUTO (LAST_USED): if Apple USB is attached, wired USB takes priority
        if (requestedWireless && hasAttachedAppleUsbDevice(context)) {
            log("connect (mode=auto): Apple USB attached -> USB priority");
            return false;
        }
        return requestedWireless;
    }

    public static boolean shouldBlockManualUsbButton(Context context) {
        if (context == null) {
            return false;
        }
        if (getMode(context) == DefaultConnectionMode.WIRELESS) {
            log("blocked manual USB button (mode=wireless)");
            try {
                Toast.makeText(context, "当前连接模式为「无线」，有线 USB 已禁用（可在设置中切换为自动或 USB）", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
            return true;
        }
        return false;
    }

    public static boolean resolveHostWireless(Context context, boolean loadedWireless) {
        DefaultConnectionMode mode = getMode(context);
        if (mode == DefaultConnectionMode.WIRELESS) {
            return true;
        }
        if (mode == DefaultConnectionMode.USB) {
            return false;
        }
        if (loadedWireless && hasAttachedAppleUsbDevice(context)) {
            return false;
        }
        return loadedWireless;
    }

    public static String report(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n--- Connection mode policy (SYNC+) ---\n");
        if (context != null) {
            DefaultConnectionMode mode = getMode(context);
            boolean usbAttached = hasAttachedAppleUsbDevice(context);
            String aliasState = "unknown";
            try {
                PackageManager pm = context.getPackageManager();
                int st = pm.getComponentEnabledSetting(new ComponentName(context.getPackageName(), USB_ATTACH_ALIAS));
                if (st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    aliasState = "disabled";
                } else if (st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    aliasState = "enabled";
                } else {
                    aliasState = "default(" + st + ")";
                }
            } catch (Throwable ignored) {
            }
            sb.append("mode=").append(modeLabel(mode))
                    .append(" appleUsbAttached=").append(usbAttached)
                    .append(" usbAttachAlias=").append(aliasState)
                    .append('\n');
        }
        synchronized (LOCK) {
            if (HISTORY.isEmpty()) {
                sb.append("no policy events yet\n");
            } else {
                for (String line : HISTORY) {
                    sb.append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String modeLabel(DefaultConnectionMode mode) {
        if (mode == DefaultConnectionMode.WIRELESS) {
            return "wireless";
        }
        if (mode == DefaultConnectionMode.USB) {
            return "usb";
        }
        return "auto";
    }

    private static void log(String msg) {
        Log.i(TAG, msg);
        String line = CLOCK.format(new Date()) + " " + msg;
        synchronized (LOCK) {
            if (HISTORY.size() >= MAX_HISTORY) {
                HISTORY.removeFirst();
            }
            HISTORY.addLast(line);
        }
    }
}
