package com.shilapi.xcertplay;

public final class FloatingDotController {

    public enum VisualState {
        IDLE,
        HOLDING,
        DRAGGING,
        MENU_TRIGGERED
    }

    public interface Host {
        void onTap();
        void onLongPressMenu();
        void onPositionChanged(int x, int y);
        void onPositionSettled(int x, int y);
        void scheduleLongPress(long delayMs);
        void cancelLongPress();
        void onVisualStateChanged(VisualState state);
    }

    private final Host host;
    private int areaWidth;
    private int areaHeight;
    private int topInset;
    private int dotWindowSize;
    private final float dragSlopPx;
    private final long longPressMs;

    private int posX;
    private int posY;
    private int startPosX;
    private int startPosY;
    private float downRawX;
    private float downRawY;
    private double maxVisualMovePx;
    private boolean pointerDown;
    private boolean dragging;
    private boolean longPressTriggered;

    public FloatingDotController(
            Host host,
            int areaWidth,
            int areaHeight,
            int topInset,
            int dotWindowSize,
            float dragSlopPx,
            long longPressMs) {
        this.host = host;
        this.areaWidth = areaWidth;
        this.areaHeight = areaHeight;
        this.topInset = topInset;
        this.dotWindowSize = dotWindowSize;
        this.dragSlopPx = dragSlopPx;
        this.longPressMs = longPressMs;
    }

    public void updateViewport(int areaWidth, int areaHeight, int topInset, int dotWindowSize) {
        this.areaWidth = areaWidth;
        this.areaHeight = areaHeight;
        this.topInset = topInset;
        this.dotWindowSize = dotWindowSize;
        this.posX = clampX(this.posX);
        this.posY = clampY(this.posY);
    }

    public void setPosition(int x, int y) {
        this.posX = clampX(x);
        this.posY = clampY(y);
    }

    public int getPosX() {
        return posX;
    }

    public int getPosY() {
        return posY;
    }

    public int clampX(int x) {
        int maxX = Math.max(0, areaWidth - dotWindowSize);
        if (x < 0) {
            return 0;
        }
        return Math.min(x, maxX);
    }

    public int clampY(int y) {
        int minY = Math.max(0, topInset);
        int maxY = Math.max(minY, areaHeight - dotWindowSize);
        if (y < minY) {
            return minY;
        }
        return Math.min(y, maxY);
    }

    public void onDown(float rawX, float rawY) {
        pointerDown = true;
        dragging = false;
        longPressTriggered = false;
        downRawX = rawX;
        downRawY = rawY;
        startPosX = posX;
        startPosY = posY;
        maxVisualMovePx = 0.0;
        host.onVisualStateChanged(VisualState.HOLDING);
        host.scheduleLongPress(longPressMs);
    }

    public void onMove(float rawX, float rawY) {
        if (!pointerDown || longPressTriggered) {
            return;
        }
        float dx = rawX - downRawX;
        float dy = rawY - downRawY;
        if (!dragging) {
            if (Math.hypot(dx, dy) <= dragSlopPx) {
                return;
            }
            dragging = true;
            host.cancelLongPress();
            host.onVisualStateChanged(VisualState.DRAGGING);
        }
        int nextX = clampX(Math.round(startPosX + dx));
        int nextY = clampY(Math.round(startPosY + dy));
        posX = nextX;
        posY = nextY;
        double visualMove = Math.hypot(posX - startPosX, posY - startPosY);
        if (visualMove > maxVisualMovePx) {
            maxVisualMovePx = visualMove;
        }
        host.onPositionChanged(nextX, nextY);
    }

    public void onLongPressTimeout() {
        if (!pointerDown || dragging || longPressTriggered) {
            return;
        }
        longPressTriggered = true;
        host.onVisualStateChanged(VisualState.MENU_TRIGGERED);
        host.onLongPressMenu();
    }

    public void onUp(float rawX, float rawY) {
        if (!pointerDown) {
            return;
        }
        boolean wasDragging = dragging;
        boolean wasLongPress = longPressTriggered;
        double movedPx = maxVisualMovePx;
        pointerDown = false;
        dragging = false;
        longPressTriggered = false;
        maxVisualMovePx = 0.0;
        host.cancelLongPress();
        host.onVisualStateChanged(VisualState.IDLE);
        if (wasDragging) {
            // If finger drifted slightly past slop against a clamped screen edge and the dot
            // barely moved visually, treat it as a tap instead of silently swallowing it.
            if (movedPx < dragSlopPx * 0.5f) {
                if (posX != startPosX || posY != startPosY) {
                    posX = startPosX;
                    posY = startPosY;
                    host.onPositionChanged(posX, posY);
                }
                host.onTap();
            } else {
                host.onPositionSettled(posX, posY);
            }
        } else if (!wasLongPress) {
            host.onTap();
        }
    }

    public void onCancel() {
        if (!pointerDown) {
            return;
        }
        boolean wasDragging = dragging;
        double movedPx = maxVisualMovePx;
        pointerDown = false;
        dragging = false;
        longPressTriggered = false;
        maxVisualMovePx = 0.0;
        host.cancelLongPress();
        host.onVisualStateChanged(VisualState.IDLE);
        if (wasDragging && movedPx >= dragSlopPx * 0.5f) {
            host.onPositionSettled(posX, posY);
        }
    }

    public int[] computeMenuOrigin(int menuWidth, int menuHeight, int gapPx, int marginPx) {
        int dotCenterX = posX + (dotWindowSize / 2);
        int dotCenterY = posY + (dotWindowSize / 2);

        int preferredX;
        if (dotCenterX > areaWidth / 2) {
            preferredX = posX - gapPx - menuWidth;
        } else {
            preferredX = posX + dotWindowSize + gapPx;
        }
        int minX = marginPx;
        int maxX = Math.max(minX, areaWidth - menuWidth - marginPx);
        int clampedX = Math.max(minX, Math.min(preferredX, maxX));

        int preferredY = dotCenterY - (menuHeight / 2);
        int minY = topInset + marginPx;
        int maxY = Math.max(minY, areaHeight - menuHeight - marginPx);
        int clampedY = Math.max(minY, Math.min(preferredY, maxY));

        return new int[]{clampedX, clampedY};
    }
}
