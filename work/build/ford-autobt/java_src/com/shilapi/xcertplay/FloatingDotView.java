package com.shilapi.xcertplay;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

public final class FloatingDotView extends View {
    private final float density;
    private final Paint outerFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outerBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringProgress = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();

    private FloatingDotController.VisualState visualState = FloatingDotController.VisualState.IDLE;
    private float holdProgress = 0f; // 0..1

    public FloatingDotView(Context context) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;

        outerFill.setStyle(Paint.Style.FILL);
        outerFill.setColor(Color.argb(148, 28, 32, 40));

        outerBorder.setStyle(Paint.Style.STROKE);
        outerBorder.setStrokeWidth(dp(1.8f));
        outerBorder.setColor(Color.argb(165, 255, 255, 255));

        innerDot.setStyle(Paint.Style.FILL);
        innerDot.setColor(Color.argb(238, 255, 255, 255));

        ringTrack.setStyle(Paint.Style.STROKE);
        ringTrack.setStrokeWidth(dp(3.9f));
        ringTrack.setColor(Color.argb(75, 255, 255, 255));

        ringProgress.setStyle(Paint.Style.STROKE);
        ringProgress.setStrokeWidth(dp(4.2f));
        ringProgress.setStrokeCap(Paint.Cap.ROUND);
        ringProgress.setColor(Color.argb(245, 90, 200, 250));
    }

    private float dp(float v) {
        return v * density;
    }

    public void setVisualState(FloatingDotController.VisualState state) {
        this.visualState = state != null ? state : FloatingDotController.VisualState.IDLE;
        if (this.visualState != FloatingDotController.VisualState.HOLDING
                && this.visualState != FloatingDotController.VisualState.MENU_TRIGGERED) {
            this.holdProgress = 0f;
        }
        invalidate();
    }

    public void setHoldProgress(float progress) {
        float clamped = Math.max(0f, Math.min(1f, progress));
        if (clamped != this.holdProgress) {
            this.holdProgress = clamped;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() * 0.5f;
        float cy = getHeight() * 0.5f;
        // 54dp visual dot (+50% from 36dp) centered inside an 81dp touch target window
        float outerRadius = dp(27f);
        float innerRadius = dp(10.2f);

        if (visualState == FloatingDotController.VisualState.DRAGGING) {
            outerFill.setColor(Color.argb(196, 36, 44, 58));
            outerBorder.setColor(Color.argb(235, 255, 255, 255));
            innerDot.setColor(Color.WHITE);
            outerRadius = dp(29.25f);
            innerRadius = dp(11.4f);
        } else if (visualState == FloatingDotController.VisualState.MENU_TRIGGERED) {
            outerFill.setColor(Color.argb(215, 22, 68, 96));
            outerBorder.setColor(Color.argb(255, 110, 220, 255));
            innerDot.setColor(Color.WHITE);
            outerRadius = dp(29.25f);
            innerRadius = dp(12.0f);
        } else if (visualState == FloatingDotController.VisualState.HOLDING) {
            outerFill.setColor(Color.argb(185, 28, 34, 46));
            outerBorder.setColor(Color.argb(200, 255, 255, 255));
            innerDot.setColor(Color.WHITE);
            outerRadius = dp(27.9f);
            innerRadius = dp(10.8f);
        } else {
            outerFill.setColor(Color.argb(148, 28, 32, 40));
            outerBorder.setColor(Color.argb(165, 255, 255, 255));
            innerDot.setColor(Color.argb(238, 255, 255, 255));
        }

        // Frosted circle background + soft border
        canvas.drawCircle(cx, cy, outerRadius, outerFill);
        canvas.drawCircle(cx, cy, outerRadius - dp(0.9f), outerBorder);

        // Soft white center dot
        canvas.drawCircle(cx, cy, innerRadius, innerDot);

        // Circular progress ring during 1.5s long-press hold (clear visual feedback for no-vibrator headunit)
        if (visualState == FloatingDotController.VisualState.HOLDING && holdProgress > 0.02f) {
            float ringRadius = outerRadius + dp(5.25f);
            arcBounds.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius);
            canvas.drawCircle(cx, cy, ringRadius, ringTrack);
            ringProgress.setColor(Color.argb(245, 90, 200, 250));
            canvas.drawArc(arcBounds, -90f, 360f * holdProgress, false, ringProgress);
        } else if (visualState == FloatingDotController.VisualState.MENU_TRIGGERED) {
            float ringRadius = outerRadius + dp(5.25f);
            arcBounds.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius);
            ringProgress.setColor(Color.argb(255, 110, 235, 180));
            canvas.drawArc(arcBounds, -90f, 360f, false, ringProgress);
        }
    }
}
