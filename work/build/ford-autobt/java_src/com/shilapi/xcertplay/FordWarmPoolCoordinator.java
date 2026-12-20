package com.shilapi.xcertplay;

import android.media.MediaCodec;
import android.util.Log;
import android.view.Surface;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Coordinates VideoDecoderWarmPool prewarm/take/adopt/discard operations so two MediaCodec
 * instances never contend for the same Surface (BufferQueue producer) on head units such as
 * Ford SYNC+ (i.MX8Q / Android 8.1) when the display resizes (e.g. 1920x546 -> 1920x618).
 */
public final class FordWarmPoolCoordinator {
    private static final String TAG = "xcertplay-usb";

    public interface DiscardCallback {
        void discardParked(String reason);
    }

    private static final FordWarmPoolCoordinator DEFAULT = new FordWarmPoolCoordinator(
            Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "carplay-decoder-prewarm-serial");
                    t.setDaemon(true);
                    return t;
                }
            }));

    private final Object monitor = new Object();
    private final ExecutorService executor;

    private long generation = 0L;
    private String wantedKey = null;
    private WeakReference<Object> wantedSurface = null;
    private WeakReference<Object> parkedSurface = null;
    private int pendingPrewarms = 0;
    private String runningKey = null;

    public FordWarmPoolCoordinator(ExecutorService executor) {
        this.executor = executor;
    }

    public static FordWarmPoolCoordinator getDefault() {
        return DEFAULT;
    }

    // ---- Static bridge methods called from VideoDecoderWarmPool.smali ----

    public static long beginPrewarm(String key, Surface surface, String currentParkedKey) {
        return DEFAULT.beginPrewarmInternal(key, surface, currentParkedKey);
    }

    public static void submitPrewarm(final long gen, final String key, final Surface surface, final Runnable work) {
        DEFAULT.submitPrewarmInternal(gen, key, surface, work);
    }

    public static boolean shouldProceedToConfigure(String key, Surface surface) {
        return DEFAULT.shouldProceedToConfigureInternal(key, surface, surface != null && surface.isValid());
    }

    public static boolean shouldParkAfterStart(String key, Surface surface) {
        return DEFAULT.shouldParkAfterStartInternal(key, surface, surface != null && surface.isValid());
    }

    public static void awaitPrewarmForAdopt(String wantedKey, long timeoutMs) {
        DEFAULT.awaitPrewarmForAdoptInternal(wantedKey, timeoutMs);
    }

    public static void onAdopted() {
        DEFAULT.onAdoptedInternal();
    }

    public static void onParkedCleared() {
        DEFAULT.onParkedClearedInternal();
    }

    public static void onExternalPark() {
        DEFAULT.onExternalParkInternal();
    }

    public static void onDiscardAll() {
        DEFAULT.onDiscardAllInternal();
    }

    // ---- Instance methods (directly unit-testable without Android framework) ----

    public long beginPrewarmInternal(String key, Object surface, String currentParkedKey) {
        if (key == null || surface == null) {
            return -1L;
        }
        synchronized (monitor) {
            Object existingParkedSurf = parkedSurface != null ? parkedSurface.get() : null;
            boolean alreadyParkedSame = key.equals(currentParkedKey)
                    && (existingParkedSurf == null || existingParkedSurf == surface);
            if (alreadyParkedSame && pendingPrewarms == 0) {
                return -1L;
            }
            Object existingWantedSurf = wantedSurface != null ? wantedSurface.get() : null;
            if (pendingPrewarms > 0 && key.equals(wantedKey) && existingWantedSurf == surface) {
                return -1L;
            }
            generation++;
            long gen = generation;
            wantedKey = key;
            wantedSurface = new WeakReference<Object>(surface);
            pendingPrewarms++;
            return gen;
        }
    }

    public void submitPrewarmInternal(final long gen, final String key, final Object surface, final Runnable work) {
        if (gen < 0L || work == null) {
            return;
        }
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    boolean active;
                    synchronized (monitor) {
                        active = (gen == generation);
                        if (active) {
                            runningKey = key;
                        }
                    }
                    try {
                        if (active) {
                            work.run();
                        }
                    } finally {
                        synchronized (monitor) {
                            if (key != null && key.equals(runningKey)) {
                                runningKey = null;
                            }
                            if (pendingPrewarms > 0) {
                                pendingPrewarms--;
                            }
                            if (pendingPrewarms == 0 && gen == generation) {
                                wantedKey = null;
                                wantedSurface = null;
                            }
                            monitor.notifyAll();
                        }
                    }
                }
            });
        } catch (Throwable t) {
            synchronized (monitor) {
                if (pendingPrewarms > 0) {
                    pendingPrewarms--;
                }
                monitor.notifyAll();
            }
        }
    }

    public boolean shouldProceedToConfigureInternal(String key, Object surface, boolean surfaceValid) {
        if (!surfaceValid || key == null || surface == null) {
            return false;
        }
        synchronized (monitor) {
            Object ws = wantedSurface != null ? wantedSurface.get() : null;
            return key.equals(wantedKey) && ws == surface;
        }
    }

    public boolean shouldParkAfterStartInternal(String key, Object surface, boolean surfaceValid) {
        if (!surfaceValid || key == null || surface == null) {
            return false;
        }
        synchronized (monitor) {
            Object ws = wantedSurface != null ? wantedSurface.get() : null;
            if (key.equals(wantedKey) && ws == surface) {
                parkedSurface = new WeakReference<Object>(surface);
                return true;
            }
            return false;
        }
    }

    public long awaitPrewarmForAdoptInternal(String targetKey, long timeoutMs) {
        long startMs = System.currentTimeMillis();
        synchronized (monitor) {
            if (pendingPrewarms <= 0) {
                return 0L;
            }
            // If the in-flight prewarm is for a DIFFERENT key (e.g. stale 1920x546 while
            // the session now wants 1920x618), cancel it so it releases its codec immediately
            // rather than parking it, AND still wait for it to finish releasing the Surface.
            if (targetKey != null && !targetKey.equals(wantedKey)) {
                generation++;
                wantedKey = null;
                wantedSurface = null;
            }
            long deadline = startMs + Math.max(0L, timeoutMs);
            while (pendingPrewarms > 0) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    break;
                }
                try {
                    monitor.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return System.currentTimeMillis() - startMs;
        }
    }

    public void onAdoptedInternal() {
        synchronized (monitor) {
            parkedSurface = null;
        }
    }

    public void onParkedClearedInternal() {
        synchronized (monitor) {
            parkedSurface = null;
        }
    }

    public void onExternalParkInternal() {
        synchronized (monitor) {
            parkedSurface = null;
        }
    }

    public void onDiscardAllInternal() {
        synchronized (monitor) {
            generation++;
            wantedKey = null;
            wantedSurface = null;
            parkedSurface = null;
            monitor.notifyAll();
        }
    }

    public boolean isPrewarmBusyForTest() {
        synchronized (monitor) {
            return pendingPrewarms > 0;
        }
    }

    public static void logMismatchDiscard(String parkedKey, String wantedKey) {
        try {
            Log.i(TAG, "video decoder warm pool discarding mismatched codec "
                    + parkedKey + " (wanted " + wantedKey + ")");
        } catch (Throwable ignored) {
        }
    }

    public static void logSupersededDiscard(String key) {
        try {
            Log.i(TAG, "video decoder prewarm superseded; releasing codec for " + key);
        } catch (Throwable ignored) {
        }
    }

    public static void safeRelease(MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.release();
        } catch (Throwable ignored) {
        }
    }

    public static void safeStopAndRelease(MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.stop();
        } catch (Throwable ignored) {
        }
        try {
            codec.release();
        } catch (Throwable ignored) {
        }
    }
}
