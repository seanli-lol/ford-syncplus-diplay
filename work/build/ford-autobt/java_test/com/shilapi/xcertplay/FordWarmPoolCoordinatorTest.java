package com.shilapi.xcertplay;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class FordWarmPoolCoordinatorTest {

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void testResizeSupersedesAndSerializesSurfaceAccess() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            final FordWarmPoolCoordinator coord = new FordWarmPoolCoordinator(exec);
            final Object surface = new Object();
            final CountDownLatch firstEntered = new CountDownLatch(1);
            final CountDownLatch allowFirstFinish = new CountDownLatch(1);
            final CountDownLatch secondDone = new CountDownLatch(1);
            final AtomicInteger concurrentOnSurface = new AtomicInteger(0);
            final AtomicInteger maxConcurrent = new AtomicInteger(0);
            final List<String> events = Collections.synchronizedList(new ArrayList<String>());

            long g1 = coord.beginPrewarmInternal("video/avc/1920x546", surface, null);
            assertTrue(g1 > 0, "first prewarm must start");
            coord.submitPrewarmInternal(g1, "video/avc/1920x546", surface, new Runnable() {
                @Override
                public void run() {
                    int c = concurrentOnSurface.incrementAndGet();
                    maxConcurrent.set(Math.max(maxConcurrent.get(), c));
                    events.add("start-546");
                    firstEntered.countDown();
                    try {
                        allowFirstFinish.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    boolean park = coord.shouldParkAfterStartInternal("video/avc/1920x546", surface, true);
                    events.add(park ? "park-546" : "release-546");
                    concurrentOnSurface.decrementAndGet();
                }
            });

            assertTrue(firstEntered.await(2, TimeUnit.SECONDS), "first prewarm started");

            // Display resizes 1920x546 -> 1920x618 on the SAME Surface while 546 is in progress!
            long g2 = coord.beginPrewarmInternal("video/avc/1920x618", surface, null);
            assertTrue(g2 > g1, "second prewarm must supersede first");
            coord.submitPrewarmInternal(g2, "video/avc/1920x618", surface, new Runnable() {
                @Override
                public void run() {
                    int c = concurrentOnSurface.incrementAndGet();
                    maxConcurrent.set(Math.max(maxConcurrent.get(), c));
                    assertTrue(coord.shouldProceedToConfigureInternal("video/avc/1920x618", surface, true),
                            "second prewarm must be allowed to configure");
                    events.add("start-618");
                    assertTrue(coord.shouldParkAfterStartInternal("video/avc/1920x618", surface, true),
                            "second prewarm must park");
                    events.add("park-618");
                    concurrentOnSurface.decrementAndGet();
                    secondDone.countDown();
                }
            });

            // Release first prewarm -> it must NOT park, and second must run strictly AFTER it
            allowFirstFinish.countDown();
            assertTrue(secondDone.await(3, TimeUnit.SECONDS), "second prewarm completed");

            assertEquals(1, maxConcurrent.get(), "prewarms must NEVER touch Surface concurrently");
            assertEquals(Arrays.asList("start-546", "release-546", "start-618", "park-618"),
                    events, "stale 546 must release before 618 starts and parks");
        } finally {
            exec.shutdownNow();
        }
    }

    private static void testAdoptWaitingCancelsAndWaitsForMismatchedPrewarm() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            final FordWarmPoolCoordinator coord = new FordWarmPoolCoordinator(exec);
            final Object surface = new Object();
            final CountDownLatch entered = new CountDownLatch(1);
            final List<String> events = Collections.synchronizedList(new ArrayList<String>());

            long g1 = coord.beginPrewarmInternal("video/avc/1920x546", surface, null);
            coord.submitPrewarmInternal(g1, "video/avc/1920x546", surface, new Runnable() {
                @Override
                public void run() {
                    entered.countDown();
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException ignored) {
                    }
                    boolean park = coord.shouldParkAfterStartInternal("video/avc/1920x546", surface, true);
                    events.add(park ? "park-546" : "discard-546");
                }
            });

            assertTrue(entered.await(2, TimeUnit.SECONDS), "546 prewarm entered");
            // Session now wants 1920x618 while 546 is still running!
            coord.awaitPrewarmForAdoptInternal("video/avc/1920x618", 2000L);
            assertTrue(!coord.isPrewarmBusyForTest(), "must wait until stale 546 prewarm finishes");
            assertEquals(Collections.singletonList("discard-546"), events,
                    "stale 546 prewarm must discard instead of parking");
        } finally {
            exec.shutdownNow();
        }
    }

    private static void testSameKeyDifferentSurfaceTriggersReprewarm() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            final FordWarmPoolCoordinator coord = new FordWarmPoolCoordinator(exec);
            final Object s1 = new Object();
            final Object s2 = new Object();
            final CountDownLatch done1 = new CountDownLatch(1);

            long g1 = coord.beginPrewarmInternal("video/avc/1920x618", s1, null);
            coord.submitPrewarmInternal(g1, "video/avc/1920x618", s1, new Runnable() {
                @Override
                public void run() {
                    assertTrue(coord.shouldParkAfterStartInternal("video/avc/1920x618", s1, true), "park s1");
                    done1.countDown();
                }
            });
            assertTrue(done1.await(2, TimeUnit.SECONDS), "done1");
            coord.awaitPrewarmForAdoptInternal("video/avc/1920x618", 1000L);

            // Same key + same surface -> skip
            assertEquals(-1L, coord.beginPrewarmInternal("video/avc/1920x618", s1, "video/avc/1920x618"),
                    "same key and same surface must skip");

            // Same key + DIFFERENT surface -> must allow re-prewarm
            long g2 = coord.beginPrewarmInternal("video/avc/1920x618", s2, "video/avc/1920x618");
            assertTrue(g2 > g1, "different surface must trigger re-prewarm");
        } finally {
            exec.shutdownNow();
        }
    }

    private static void testDiscardAllCancelsInFlightPrewarm() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            final FordWarmPoolCoordinator coord = new FordWarmPoolCoordinator(exec);
            final Object s1 = new Object();
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch finish = new CountDownLatch(1);
            final List<String> events = Collections.synchronizedList(new ArrayList<String>());

            long g1 = coord.beginPrewarmInternal("video/avc/1920x618", s1, null);
            coord.submitPrewarmInternal(g1, "video/avc/1920x618", s1, new Runnable() {
                @Override
                public void run() {
                    entered.countDown();
                    try {
                        finish.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    events.add(coord.shouldParkAfterStartInternal("video/avc/1920x618", s1, true)
                            ? "parked" : "cancelled");
                }
            });
            assertTrue(entered.await(2, TimeUnit.SECONDS), "entered");
            coord.onDiscardAllInternal();
            finish.countDown();
            coord.awaitPrewarmForAdoptInternal("video/avc/1920x618", 2000L);
            assertEquals(Collections.singletonList("cancelled"), events,
                    "discardAll must prevent in-flight prewarm from parking");
        } finally {
            exec.shutdownNow();
        }
    }

    private static class Arrays {
        static List<String> asList(String... items) {
            List<String> list = new ArrayList<String>();
            for (String s : items) {
                list.add(s);
            }
            return list;
        }
    }

    public static void main(String[] args) throws Exception {
        testResizeSupersedesAndSerializesSurfaceAccess();
        testAdoptWaitingCancelsAndWaitsForMismatchedPrewarm();
        testSameKeyDifferentSurfaceTriggersReprewarm();
        testDiscardAllCancelsInFlightPrewarm();
        System.out.println("FordWarmPoolCoordinatorTest: ALL PASSED");
    }
}
