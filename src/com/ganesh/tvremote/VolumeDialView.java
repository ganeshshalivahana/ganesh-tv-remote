package com.ganesh.tvremote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Rotary volume dial: drag in a circle around the centre; every ~24 degrees
 * of rotation emits one volume step. Tap the centre for mute.
 */
final class VolumeDialView extends View {

    interface Listener {
        void onVolumeStep(int dir); // +1 up, -1 down
        void onMuteTap();
    }

    private Listener listener;
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float angleDeg = -90f; // knob angle, 0 at top
    private float lastTouchAngle = Float.NaN;
    private float accumulate = 0f;
    private float downX, downY;
    private long downTime;
    // Cached across draws (was: new RectF + setTextSize in every onDraw
    // during a 60 Hz drag — steady allocation churn/GC jank).
    private final RectF rect = new RectF();

    VolumeDialView(Context c) {
        super(c);
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(10f);
        trackPaint.setColor(0x33FFFFFF);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(10f);
        arcPaint.setColor(0xFF4DA3FF);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        knobPaint.setColor(0xFFFFFFFF);
        textPaint.setColor(0xCCFFFFFF);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(30f);
        setMinimumHeight(180);
    }

    void setListener(Listener l) {
        listener = l;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float cx = w / 2f;
        float cy = h / 2f;
        float r = Math.min(cx, cy) - 24f;
        rect.set(cx - r, cy - r, cx + r, cy + r);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float r = Math.min(cx, cy) - 24f;
        if (rect.isEmpty()) rect.set(cx - r, cy - r, cx + r, cy + r);
        canvas.drawArc(rect, 135f, 270f, false, trackPaint);
        float sweep = Math.max(-135f, Math.min(135f, angleDeg + 90f));
        canvas.drawArc(rect, 135f, sweep, false, arcPaint);
        double rad = Math.toRadians(angleDeg);
        float kx = cx + (float) (Math.sin(rad) * r);
        float ky = cy - (float) (Math.cos(rad) * r);
        canvas.drawCircle(kx, ky, 13f, knobPaint);
        canvas.drawCircle(cx, cy, 5f, textPaint);
        canvas.drawText("VOL", cx, cy + 48f, textPaint);
    }

    private float angleOf(float x, float y) {
        float dx = x - getWidth() / 2f;
        float dy = y - getHeight() / 2f;
        return (float) Math.toDegrees(Math.atan2(dx, -dy));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX();
        float y = e.getY();
        switch (e.getAction()) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                downX = x;
                downY = y;
                downTime = System.currentTimeMillis();
                lastTouchAngle = angleOf(x, y);
                accumulate = 0f;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float a = angleOf(x, y);
                if (!Float.isNaN(lastTouchAngle)) {
                    float d = a - lastTouchAngle;
                    while (d > 180) d -= 360;
                    while (d < -180) d += 360;
                    accumulate += d;
                    angleDeg += d;
                    if (angleDeg > 135) angleDeg = 135;
                    if (angleDeg < -135) angleDeg = -135;
                    while (Math.abs(accumulate) >= 24f) {
                        int dir = accumulate > 0 ? 1 : -1;
                        accumulate -= dir * 24f;
                        if (listener != null) listener.onVolumeStep(dir);
                    }
                    invalidate();
                }
                lastTouchAngle = a;
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                long dt = System.currentTimeMillis() - downTime;
                float moved = (float) Math.hypot(x - downX, y - downY);
                if (moved < 24f && dt < 300) {
                    float dc = (float) Math.hypot(x - getWidth() / 2f, y - getHeight() / 2f);
                    if (dc < getWidth() / 4f && listener != null) listener.onMuteTap();
                }
                lastTouchAngle = Float.NaN;
                return true;
            }
            default:
                return false;
        }
    }
}
