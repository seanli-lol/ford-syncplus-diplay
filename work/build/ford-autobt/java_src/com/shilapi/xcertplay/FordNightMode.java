package com.shilapi.xcertplay;

import android.app.UiModeManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SYNC+ CarPlay automatic day/night controller:
 * - Accepts live iPhone appearance pushes via local HTTP (port 19471) for iOS Shortcuts automation.
 * - Falls back automatically to NOAA astronomical sunrise/sunset using head-unit GPS (cached to 0.1 deg),
 *   and finally to a 18:30-06:30 clock window when no GPS fix has ever been cached yet.
 * - Ticks every 60s while CarPlay is active so sunset/sunrise transitions apply mid-drive.
 */
public final class FordNightMode {
    private static final String TAG = "DiPlay-NightMode";
    public static final int HTTP_PORT = 19471;

    private static final String PREFS_NAME = "ford_night_mode";
    private static final String KEY_LAT_TENTHS = "lat_tenths";
    private static final String KEY_LON_TENTHS = "lon_tenths";
    private static final String[] LOCATION_PROVIDERS = new String[]{"gps", "network", "passive"};

    private static final long TICK_INTERVAL_MS = 60_000L;
    private static final long LOCATION_REFRESH_INTERVAL_MS = 5 * 60_000L;
    private static final int MAX_HTTP_BYTES = 4096;
    private static final int HTTP_SOCKET_TIMEOUT_MS = 2000;
    private static final int MAX_HISTORY = 32;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static final ArrayDeque<String> HISTORY = new ArrayDeque<String>(MAX_HISTORY + 8);
    private static final ThreadLocal<Boolean> SELF_DISPATCH = new ThreadLocal<Boolean>();

    private static Context appContext = null;
    private static boolean initialized = false;
    private static boolean httpStarted = false;
    private static volatile boolean httpBound = false;
    private static String httpBindError = null;
    private static ExecutorService httpWorkers = null;

    private static WeakReference<CarPlayNightModeController> activeControllerRef = null;
    private static boolean tickScheduled = false;

    private static FordNightModeLogic.PhoneOverride phoneOverride = FordNightModeLogic.PhoneOverride.NONE;
    private static long phoneOverrideSetElapsedMs = 0L;
    private static String phoneOverrideRemote = null;

    private static boolean locationLoaded = false;
    private static Integer cachedLatTenths = null;
    private static Integer cachedLonTenths = null;
    private static long lastLocationQueryElapsedMs = 0L;

    private static int cachedSunKeyY = -1;
    private static int cachedSunKeyM = -1;
    private static int cachedSunKeyD = -1;
    private static int cachedSunKeyLat = Integer.MIN_VALUE;
    private static int cachedSunKeyLon = Integer.MIN_VALUE;
    private static int cachedSunKeyTz = Integer.MIN_VALUE;
    private static FordNightModeLogic.SunDay cachedSunDay = null;

    private static FordNightModeLogic.Decision lastDecision = null;

    private static final Runnable TICK_TASK = new Runnable() {
        @Override
        public void run() {
            CarPlayNightModeController controller;
            synchronized (LOCK) {
                tickScheduled = false;
                controller = activeControllerRef != null ? activeControllerRef.get() : null;
                if (controller == null) {
                    return;
                }
                scheduleTickLocked();
            }
            dispatchCurrentToController("tick", controller);
        }
    };

    private FordNightMode() {
    }

    public static void init(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        boolean startServer = false;
        synchronized (LOCK) {
            appContext = app;
            if (!initialized) {
                initialized = true;
                loadCachedLocationLocked(app);
            }
            if (!httpStarted) {
                httpStarted = true;
                startServer = true;
            }
        }
        if (startServer) {
            startHttpServerThread();
        }
    }

    /**
     * Hooked from CarPlayNightModeController.configure / resume / systemChanged.
     */
    public static boolean resolveForController(boolean rawSystemNight) {
        if (Boolean.TRUE.equals(SELF_DISPATCH.get())) {
            return rawSystemNight;
        }
        Context ctx;
        synchronized (LOCK) {
            ctx = appContext;
        }
        FordNightModeLogic.Decision d = evaluate(ctx, rawSystemNight);
        return d.dark;
    }

    /**
     * Hooked from AppAppearanceKt.resolveAppNightNow.
     */
    public static boolean resolveSystemNight(Context context) {
        if (context != null) {
            init(context);
        }
        Context ctx = context != null ? context : appContext;
        boolean rawNight = false;
        if (ctx != null) {
            try {
                rawNight = (ctx.getResources().getConfiguration().uiMode
                        & FordNightModeLogic.UI_MODE_NIGHT_MASK) == FordNightModeLogic.UI_MODE_NIGHT_YES;
            } catch (Throwable ignored) {
            }
        }
        FordNightModeLogic.Decision d = evaluate(ctx, rawNight);
        return d.dark;
    }

    /**
     * Hooked from CarPlayNightModeController.resume.
     */
    public static void onControllerResumed(CarPlayNightModeController controller) {
        if (controller == null) {
            return;
        }
        synchronized (LOCK) {
            activeControllerRef = new WeakReference<CarPlayNightModeController>(controller);
            scheduleTickLocked();
        }
    }

    /**
     * Hooked from CarPlayNightModeController.pause.
     */
    public static void onControllerPaused(CarPlayNightModeController controller) {
        synchronized (LOCK) {
            CarPlayNightModeController cur = activeControllerRef != null ? activeControllerRef.get() : null;
            if (cur == null || cur == controller) {
                activeControllerRef = null;
                if (tickScheduled) {
                    MAIN.removeCallbacks(TICK_TASK);
                    tickScheduled = false;
                }
            }
        }
    }

    /**
     * Hooked from CarPlayBackgroundSession.setActive / clear.
     */
    public static void onCarPlayActiveChanged(boolean active) {
        if (active) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        boolean cleared = false;
        synchronized (LOCK) {
            if (phoneOverride != FordNightModeLogic.PhoneOverride.NONE
                    && FordNightModeLogic.shouldClearPhoneOverrideOnDisconnect(phoneOverrideSetElapsedMs, now)) {
                phoneOverride = FordNightModeLogic.PhoneOverride.NONE;
                phoneOverrideSetElapsedMs = 0L;
                phoneOverrideRemote = null;
                cleared = true;
                logLocked("phone override cleared on CarPlay disconnect");
            }
        }
        if (cleared) {
            postDispatch("disconnect_clear");
        }
    }

    private static void scheduleTickLocked() {
        if (tickScheduled) {
            return;
        }
        tickScheduled = true;
        MAIN.postDelayed(TICK_TASK, TICK_INTERVAL_MS);
    }

    private static FordNightModeLogic.Decision evaluate(Context ctx, boolean rawSystemNight) {
        int uiMode = 0;
        Integer uiModeMgrNight = null;
        if (ctx != null) {
            try {
                uiMode = ctx.getResources().getConfiguration().uiMode;
            } catch (Throwable ignored) {
            }
            try {
                Object svc = ctx.getSystemService(Context.UI_MODE_SERVICE);
                if (svc instanceof UiModeManager) {
                    uiModeMgrNight = Integer.valueOf(((UiModeManager) svc).getNightMode());
                }
            } catch (Throwable ignored) {
            }
        }

        Calendar cal = Calendar.getInstance();
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        FordNightModeLogic.SunDay sunDay = resolveSunToday(ctx, cal);

        FordNightModeLogic.PhoneOverride override;
        FordNightModeLogic.Decision prev;
        synchronized (LOCK) {
            override = phoneOverride;
            prev = lastDecision;
        }
        FordNightModeLogic.Decision next = FordNightModeLogic.decide(
                override, rawSystemNight, uiMode, uiModeMgrNight, minuteOfDay, sunDay);

        synchronized (LOCK) {
            lastDecision = next;
            if (prev == null || prev.dark != next.dark || prev.source != next.source) {
                String sunDesc = next.sun != null ? next.sun.describe() : "none";
                logLocked("resolved=" + (next.dark ? "dark" : "light")
                        + " source=" + next.source.name()
                        + " time=" + FordNightModeLogic.formatMinute(minuteOfDay)
                        + " sun=" + sunDesc);
            }
        }
        return next;
    }

    private static FordNightModeLogic.SunDay resolveSunToday(Context ctx, Calendar cal) {
        Integer latTenths;
        Integer lonTenths;
        synchronized (LOCK) {
            if (ctx != null) {
                if (!locationLoaded) {
                    loadCachedLocationLocked(ctx);
                }
                long now = SystemClock.elapsedRealtime();
                if (lastLocationQueryElapsedMs == 0L
                        || (now - lastLocationQueryElapsedMs) >= LOCATION_REFRESH_INTERVAL_MS) {
                    lastLocationQueryElapsedMs = now;
                    refreshLocationLocked(ctx);
                }
            }
            latTenths = cachedLatTenths;
            lonTenths = cachedLonTenths;
        }
        if (latTenths == null || lonTenths == null) {
            return null;
        }
        int y = cal.get(Calendar.YEAR);
        int m = cal.get(Calendar.MONTH) + 1;
        int d = cal.get(Calendar.DAY_OF_MONTH);
        int tzMin = (cal.get(Calendar.ZONE_OFFSET) + cal.get(Calendar.DST_OFFSET)) / 60000;
        int latT = latTenths.intValue();
        int lonT = lonTenths.intValue();

        synchronized (LOCK) {
            if (cachedSunDay != null
                    && cachedSunKeyY == y
                    && cachedSunKeyM == m
                    && cachedSunKeyD == d
                    && cachedSunKeyLat == latT
                    && cachedSunKeyLon == lonT
                    && cachedSunKeyTz == tzMin) {
                return cachedSunDay;
            }
        }
        FordNightModeLogic.SunDay computed = FordNightModeLogic.computeSunDay(
                y, m, d, latT / 10.0d, lonT / 10.0d, tzMin);
        synchronized (LOCK) {
            cachedSunKeyY = y;
            cachedSunKeyM = m;
            cachedSunKeyD = d;
            cachedSunKeyLat = latT;
            cachedSunKeyLon = lonT;
            cachedSunKeyTz = tzMin;
            cachedSunDay = computed;
        }
        return computed;
    }

    private static void loadCachedLocationLocked(Context ctx) {
        locationLoaded = true;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (sp.contains(KEY_LAT_TENTHS) && sp.contains(KEY_LON_TENTHS)) {
                int lat = sp.getInt(KEY_LAT_TENTHS, 0);
                int lon = sp.getInt(KEY_LON_TENTHS, 0);
                if ((lat != 0 || lon != 0) && lat >= -900 && lat <= 900 && lon >= -1800 && lon <= 1800) {
                    cachedLatTenths = Integer.valueOf(lat);
                    cachedLonTenths = Integer.valueOf(lon);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void refreshLocationLocked(Context ctx) {
        try {
            boolean fine = ctx.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION")
                    == PackageManager.PERMISSION_GRANTED;
            boolean coarse = ctx.checkSelfPermission("android.permission.ACCESS_COARSE_LOCATION")
                    == PackageManager.PERMISSION_GRANTED;
            if (!fine && !coarse) {
                return;
            }
            Object svc = ctx.getSystemService(Context.LOCATION_SERVICE);
            if (!(svc instanceof LocationManager)) {
                return;
            }
            LocationManager lm = (LocationManager) svc;
            List<String> available = lm.getAllProviders();
            if (available == null || available.isEmpty()) {
                return;
            }
            Location best = null;
            for (int i = 0; i < LOCATION_PROVIDERS.length; i++) {
                String provider = LOCATION_PROVIDERS[i];
                if (!available.contains(provider)) {
                    continue;
                }
                if (!fine && !"network".equals(provider)) {
                    continue;
                }
                Location loc = null;
                try {
                    loc = lm.getLastKnownLocation(provider);
                } catch (SecurityException ignored) {
                } catch (RuntimeException ignored) {
                }
                if (loc == null) {
                    continue;
                }
                double lat = loc.getLatitude();
                double lon = loc.getLongitude();
                if (Double.isNaN(lat) || Double.isNaN(lon)
                        || lat < -90.0d || lat > 90.0d
                        || lon < -180.0d || lon > 180.0d
                        || (lat == 0.0d && lon == 0.0d)) {
                    continue;
                }
                if (best == null || loc.getTime() > best.getTime()) {
                    best = loc;
                }
            }
            if (best != null) {
                int latT = (int) Math.round(best.getLatitude() * 10.0d);
                int lonT = (int) Math.round(best.getLongitude() * 10.0d);
                if (cachedLatTenths == null || cachedLonTenths == null
                        || cachedLatTenths.intValue() != latT
                        || cachedLonTenths.intValue() != lonT) {
                    cachedLatTenths = Integer.valueOf(latT);
                    cachedLonTenths = Integer.valueOf(lonT);
                    try {
                        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putInt(KEY_LAT_TENTHS, latT)
                                .putInt(KEY_LON_TENTHS, lonT)
                                .apply();
                    } catch (Throwable ignored) {
                    }
                    logLocked("cached GPS place updated (0.1 deg precision)");
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void postDispatch(final String reason) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                CarPlayNightModeController controller;
                synchronized (LOCK) {
                    controller = activeControllerRef != null ? activeControllerRef.get() : null;
                }
                dispatchCurrentToController(reason, controller);
            }
        });
    }

    private static void dispatchCurrentToController(String reason, CarPlayNightModeController controller) {
        Context ctx;
        synchronized (LOCK) {
            ctx = appContext;
        }
        FordNightModeLogic.Decision d = evaluate(ctx, false);
        if (controller == null) {
            return;
        }
        SELF_DISPATCH.set(Boolean.TRUE);
        try {
            controller.systemChanged(d.dark);
        } catch (Throwable t) {
            Log.w(TAG, "dispatch " + reason + " failed", t);
        } finally {
            SELF_DISPATCH.set(Boolean.FALSE);
        }
    }

    private static void startHttpServerThread() {
        Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runHttpAcceptLoop();
            }
        }, "diplay-night-http");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private static void runHttpAcceptLoop() {
        ServerSocket server = null;
        for (int attempt = 0; attempt < 2 && server == null; attempt++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), HTTP_PORT), 8);
                server = s;
                httpBound = true;
                synchronized (LOCK) {
                    httpBindError = null;
                    logLocked("local HTTP server listening on port " + HTTP_PORT);
                }
            } catch (Throwable t) {
                synchronized (LOCK) {
                    httpBindError = t.getClass().getSimpleName() + ": " + t.getMessage();
                    logLocked("HTTP bind attempt#" + (attempt + 1) + " failed: " + httpBindError);
                }
                if (attempt == 0) {
                    SystemClock.sleep(3000L);
                }
            }
        }
        if (server == null) {
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        synchronized (LOCK) {
            httpWorkers = pool;
        }
        while (!server.isClosed()) {
            try {
                final Socket client = server.accept();
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleHttpClient(client);
                    }
                });
            } catch (Throwable t) {
                if (server.isClosed()) {
                    break;
                }
                SystemClock.sleep(250L);
            }
        }
    }

    private static void handleHttpClient(Socket socket) {
        try {
            socket.setSoTimeout(HTTP_SOCKET_TIMEOUT_MS);
            InetAddress remote = socket.getInetAddress();
            if (!FordNightModeLogic.isLocalOrPrivateAddress(remote)) {
                writeHttpResponse(socket.getOutputStream(), 403, "Forbidden",
                        "{\"ok\":false,\"error\":\"local_network_only\"}\n");
                return;
            }
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            byte[] buf = new byte[MAX_HTTP_BYTES];
            int total = 0;
            int headerEnd = -1;
            int contentLength = 0;
            while (total < buf.length) {
                int n;
                try {
                    n = in.read(buf, total, buf.length - total);
                } catch (IOException timeoutOrErr) {
                    if (total > 0) {
                        break;
                    }
                    return;
                }
                if (n <= 0) {
                    break;
                }
                total += n;
                if (headerEnd < 0) {
                    headerEnd = findHeaderEnd(buf, total);
                    if (headerEnd >= 0) {
                        contentLength = parseContentLength(buf, headerEnd);
                        if (contentLength <= 0 || total >= headerEnd + contentLength) {
                            break;
                        }
                    }
                } else if (total >= headerEnd + contentLength) {
                    break;
                }
            }
            if (total <= 0) {
                return;
            }
            String reqStr = new String(buf, 0, total, StandardCharsets.UTF_8);
            int lineEnd = reqStr.indexOf("\r\n");
            if (lineEnd < 0) {
                lineEnd = reqStr.indexOf('\n');
            }
            String firstLine = lineEnd >= 0 ? reqStr.substring(0, lineEnd) : reqStr;
            String[] parts = firstLine.trim().split("\\s+");
            String target = parts.length >= 2 ? parts[1] : "";
            String body = "";
            if (headerEnd >= 0 && headerEnd < total) {
                body = new String(buf, headerEnd, total - headerEnd, StandardCharsets.UTF_8);
            }

            FordNightModeLogic.HttpAction action = FordNightModeLogic.parseHttpRequest(target, body);
            String remoteHost = remote != null ? remote.getHostAddress() : "?";
            if (action == FordNightModeLogic.HttpAction.SET_DARK) {
                applyPhoneOverride(FordNightModeLogic.PhoneOverride.DARK, remoteHost);
                writeHttpResponse(socket.getOutputStream(), 200, "OK", buildStatusJson(true));
            } else if (action == FordNightModeLogic.HttpAction.SET_LIGHT) {
                applyPhoneOverride(FordNightModeLogic.PhoneOverride.LIGHT, remoteHost);
                writeHttpResponse(socket.getOutputStream(), 200, "OK", buildStatusJson(true));
            } else if (action == FordNightModeLogic.HttpAction.CLEAR_OVERRIDE) {
                applyPhoneOverride(FordNightModeLogic.PhoneOverride.NONE, remoteHost);
                writeHttpResponse(socket.getOutputStream(), 200, "OK", buildStatusJson(true));
            } else if (action == FordNightModeLogic.HttpAction.STATUS) {
                writeHttpResponse(socket.getOutputStream(), 200, "OK", buildStatusJson(true));
            } else if (action == FordNightModeLogic.HttpAction.NOT_FOUND) {
                writeHttpResponse(socket.getOutputStream(), 404, "Not Found",
                        "{\"ok\":false,\"error\":\"not_found\",\"hint\":\"/night?appearance=dark|light|auto\"}\n");
            } else {
                writeHttpResponse(socket.getOutputStream(), 400, "Bad Request",
                        "{\"ok\":false,\"error\":\"bad_request\",\"hint\":\"/night?appearance=dark|light|auto\"}\n");
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyPhoneOverride(FordNightModeLogic.PhoneOverride next, String remoteHost) {
        long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            phoneOverride = next;
            phoneOverrideSetElapsedMs = (next == FordNightModeLogic.PhoneOverride.NONE) ? 0L : now;
            phoneOverrideRemote = remoteHost;
            logLocked("HTTP phone push -> " + next.name() + " from " + remoteHost);
        }
        postDispatch("http_push_" + next.name());
    }

    private static String buildStatusJson(boolean ok) {
        Context ctx;
        FordNightModeLogic.PhoneOverride override;
        synchronized (LOCK) {
            ctx = appContext;
            override = phoneOverride;
        }
        FordNightModeLogic.Decision d = evaluate(ctx, false);
        String sunDesc = d.sun != null ? d.sun.describe() : "none";
        return "{\"ok\":" + ok
                + ",\"dark\":" + d.dark
                + ",\"source\":\"" + d.source.name() + "\""
                + ",\"phoneOverride\":\"" + override.name() + "\""
                + ",\"sun\":\"" + sunDesc + "\""
                + ",\"port\":" + HTTP_PORT
                + "}\n";
    }

    private static int findHeaderEnd(byte[] buf, int len) {
        for (int i = 0; i + 3 < len; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i + 4;
            }
        }
        for (int i = 0; i + 1 < len; i++) {
            if (buf[i] == '\n' && buf[i + 1] == '\n') {
                return i + 2;
            }
        }
        return -1;
    }

    private static int parseContentLength(byte[] buf, int headerEnd) {
        String headers = new String(buf, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String[] lines = headers.split("\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                try {
                    int n = Integer.parseInt(line.substring("content-length:".length()).trim());
                    return n > 0 ? Math.min(n, MAX_HTTP_BYTES - headerEnd) : 0;
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static void writeHttpResponse(OutputStream out, int code, String reason, String body) throws IOException {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes);
        out.flush();
    }

    private static List<String> listLocalIpv4s() {
        List<String> out = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (nif == null || !nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add(nif.getName() + "=" + a.getHostAddress());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static String report(Context context) {
        if (context != null) {
            init(context);
        }
        FordNightModeLogic.Decision d = evaluate(context != null ? context : appContext, false);
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            sb.append("\n--- Auto Night Mode (SYNC+) ---\n");
            sb.append("dark=").append(d.dark)
                    .append(" source=").append(d.source.name())
                    .append(" phoneOverride=").append(phoneOverride.name());
            if (phoneOverrideRemote != null) {
                sb.append(" remote=").append(phoneOverrideRemote);
            }
            sb.append(" sun=").append(d.sun != null ? d.sun.describe() : "none");
            sb.append(" gpsCached=").append(cachedLatTenths != null && cachedLonTenths != null);
            sb.append(" httpPort=").append(HTTP_PORT)
                    .append(" httpBound=").append(httpBound);
            if (httpBindError != null) {
                sb.append(" httpErr=").append(httpBindError);
            }
            sb.append('\n');
            List<String> ips = listLocalIpv4s();
            if (!ips.isEmpty()) {
                sb.append("localIpv4=").append(ips).append('\n');
            }
            if (HISTORY.isEmpty()) {
                sb.append("no night mode events yet\n");
            } else {
                for (String line : HISTORY) {
                    sb.append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static void logLocked(String msg) {
        String line = CLOCK.format(new Date()) + " " + msg;
        Log.i(TAG, msg);
        if (HISTORY.size() >= MAX_HISTORY) {
            HISTORY.removeFirst();
        }
        HISTORY.addLast(line);
    }
}
