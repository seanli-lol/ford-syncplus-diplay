package com.shilapi.xcertplay;

import java.util.ArrayList;
import java.util.List;

public final class FloatingDotControllerTest {

    private static final class RecordingHost implements FloatingDotController.Host {
        final List<String> events = new ArrayList<String>();
        int lastX = -1;
        int lastY = -1;
        int settledX = -1;
        int settledY = -1;
        boolean longPressScheduled = false;
        long scheduledDelayMs = -1L;
        FloatingDotController.VisualState visualState = FloatingDotController.VisualState.IDLE;

        @Override
        public void onTap() {
            events.add("tap");
        }

        @Override
        public void onLongPressMenu() {
            events.add("menu");
        }

        @Override
        public void onPositionChanged(int x, int y) {
            lastX = x;
            lastY = y;
            events.add("move:" + x + "," + y);
        }

        @Override
        public void onPositionSettled(int x, int y) {
            settledX = x;
            settledY = y;
            events.add("settle:" + x + "," + y);
        }

        @Override
        public void scheduleLongPress(long delayMs) {
            longPressScheduled = true;
            scheduledDelayMs = delayMs;
        }

        @Override
        public void cancelLongPress() {
            longPressScheduled = false;
        }

        @Override
        public void onVisualStateChanged(FloatingDotController.VisualState state) {
            visualState = state;
        }
    }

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

    private static void testShortTapTriggersOnTap() {
        RecordingHost host = new RecordingHost();
        FloatingDotController controller = new FloatingDotController(
                host, 1920, 1080, 0, 56, 16.0f, 1500L);
        controller.setPosition(1800, 500);

        controller.onDown(1820f, 520f);
        assertTrue(host.longPressScheduled, "long press timer should be armed on down");
        assertEquals(1500L, host.scheduledDelayMs, "long press delay should be 1500ms");

        controller.onUp(1823f, 524f);
        assertTrue(!host.longPressScheduled, "long press timer should be cancelled on up");
        assertEquals(1, host.events.size(), "only one event should fire on short tap");
        assertEquals("tap", host.events.get(0), "short tap should trigger onTap");
    }

    private static void testLongPressOpensMenuAndSuppressesTap() {
        RecordingHost host = new RecordingHost();
        FloatingDotController controller = new FloatingDotController(
                host, 1920, 1080, 0, 56, 16.0f, 1500L);
        controller.setPosition(1800, 500);

        controller.onDown(1820f, 520f);
        // Finger wobbles slightly within 16px slop (hypot(8, 10) = 12.8 <= 16)
        controller.onMove(1828f, 530f);
        assertTrue(host.longPressScheduled, "minor wobble within slop must not cancel long press");

        controller.onLongPressTimeout();
        assertEquals(1, host.events.size(), "menu should open on long press timeout");
        assertEquals("menu", host.events.get(0), "timeout should trigger onLongPressMenu");
        assertEquals(FloatingDotController.VisualState.MENU_TRIGGERED, host.visualState,
                "visual state should reflect menu triggered");

        controller.onUp(1828f, 530f);
        assertEquals(1, host.events.size(), "release after long press must not trigger tap");
        assertEquals(FloatingDotController.VisualState.IDLE, host.visualState,
                "visual state returns to idle on release");
    }

    private static void testDragMovesFreelyClampedInBoundsAndSettlesWithoutSnap() {
        RecordingHost host = new RecordingHost();
        FloatingDotController controller = new FloatingDotController(
                host, 1920, 1080, 40, 56, 16.0f, 1500L);
        controller.setPosition(1000, 500);

        controller.onDown(1020f, 520f);
        // Drag to center-left (dx = -400, dy = -100) -> free float at (600, 400)
        controller.onMove(620f, 420f);
        assertTrue(!host.longPressScheduled, "dragging past slop must cancel long press");
        assertEquals(FloatingDotController.VisualState.DRAGGING, host.visualState, "state should be DRAGGING");
        assertEquals(600, host.lastX, "x should move freely by dx");
        assertEquals(400, host.lastY, "y should move freely by dy");

        // Stale timeout while dragging must not open menu
        controller.onLongPressTimeout();

        // Try dragging past top-left boundary -> clamped to (0, topInset=40)
        controller.onMove(-500f, -500f);
        assertEquals(0, host.lastX, "x must clamp at left edge 0");
        assertEquals(40, host.lastY, "y must clamp at topInset");

        // Drag back to middle (dx = -100, dy = +50 from down) -> (900, 550)
        controller.onMove(920f, 570f);
        controller.onUp(920f, 570f);

        assertEquals(900, host.settledX, "free-floating dot must settle at released x without snapping to edge");
        assertEquals(550, host.settledY, "free-floating dot must settle at released y");
        assertEquals(FloatingDotController.VisualState.IDLE, host.visualState, "state returns to IDLE after drag");
        assertTrue(!host.events.contains("tap"), "drag must not trigger tap");
        assertTrue(!host.events.contains("menu"), "drag must not trigger menu");
    }

    private static void testCancelClearsStateWithoutTap() {
        RecordingHost host = new RecordingHost();
        FloatingDotController controller = new FloatingDotController(
                host, 1920, 1080, 0, 56, 16.0f, 1500L);
        controller.setPosition(500, 500);

        controller.onDown(520f, 520f);
        controller.onCancel();
        assertTrue(!host.longPressScheduled, "cancel must disarm long press");
        assertEquals(FloatingDotController.VisualState.IDLE, host.visualState, "cancel returns to IDLE");
        assertEquals(0, host.events.size(), "cancel must not emit tap or menu");
    }

    private static void testMenuOriginOpensBesideFreeFloatingDotWithoutClipping() {
        RecordingHost host = new RecordingHost();
        FloatingDotController controller = new FloatingDotController(
                host, 1920, 1080, 40, 56, 16.0f, 1500L);

        // Dot near right-middle -> menu opens to the left of the dot
        controller.setPosition(1850, 500);
        int[] rightOrigin = controller.computeMenuOrigin(300, 200, 12, 12);
        assertEquals(1538, rightOrigin[0], "right-side dot should place menu to its left");
        assertEquals(428, rightOrigin[1], "menu should vertically center on dot center (528 - 100)");

        // Dot near left-top -> menu opens to the right of the dot and clamps to topInset + margin (52)
        controller.setPosition(20, 40);
        int[] leftTopOrigin = controller.computeMenuOrigin(300, 200, 12, 12);
        assertEquals(88, leftTopOrigin[0], "left-side dot should place menu to its right");
        assertEquals(52, leftTopOrigin[1], "menu y must clamp to topInset + margin");

        // Dot near bottom-right -> menu y clamps to areaHeight - menuHeight - margin (868)
        controller.setPosition(1850, 1024);
        int[] bottomRightOrigin = controller.computeMenuOrigin(300, 200, 12, 12);
        assertEquals(1538, bottomRightOrigin[0], "bottom-right dot opens menu to its left");
        assertEquals(868, bottomRightOrigin[1], "menu y must clamp inside bottom screen margin");
    }

    private static void testEdgeClampedDriftStillTriggersTap() {
        RecordingHost host = new RecordingHost();
        FloatingDotController controller = new FloatingDotController(
                host, 1920, 720, 0, 81, 24.0f, 1500L);
        // Dot parked at right edge (maxX = 1920 - 81 = 1839)
        controller.setPosition(1839, 320);

        controller.onDown(1870f, 360f);
        // Finger slips 30px to the right past dragSlopPx=24, but window stays clamped at x=1839 (0px visual movement)
        controller.onMove(1900f, 362f);
        controller.onUp(1900f, 362f);

        assertTrue(host.events.contains("tap"),
                "edge-clamped finger slip with minimal visual movement must still fire tap");
        assertEquals(1839, controller.getPosX(), "dot X should remain at start position");
        assertEquals(320, controller.getPosY(), "dot Y should snap back to start position");
    }

    public static void main(String[] args) {
        testShortTapTriggersOnTap();
        testLongPressOpensMenuAndSuppressesTap();
        testDragMovesFreelyClampedInBoundsAndSettlesWithoutSnap();
        testCancelClearsStateWithoutTap();
        testMenuOriginOpensBesideFreeFloatingDotWithoutClipping();
        testEdgeClampedDriftStillTriggersTap();
        System.out.println("FloatingDotControllerTest: ALL PASSED");
    }
}
