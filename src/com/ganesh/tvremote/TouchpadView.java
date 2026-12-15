package com.ganesh.tvremote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * Phone touchpad that drives the TV pointer/swipe surface.
 * Reports normalised coordinates (0..1 across the view) for tap/swipe;
 * the Activity maps them onto the TV's screen. MOVE events are
 * consumed (with live finger-dot feedback) so drags feel responsive.
 */
final class TouchpadView extends View {

    interface Listener {
        void onTap(float nx, float ny);
        void onSwipe(float x1, float y1, float x2, float y2, int durationMs);
    }

    private Listener listener;
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fingerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int downPtr = -1;
    private float downX, downY, fingerX, fingerY;
    private long downTime;
    private boolean down;

    TouchpadView(Context c) {
        super(c);
        dotPaint.setColor(0x26FFFFFF);
        hintPaint.setColor(0x88FFFFFF);
        hintPaint.setTextAlign(Paint.Align.CENTER);
        hintPaint.setTextSize(34f);
        fingerPaint.setColor(0x66FFFFFF);
        fingerPaint.setStyle(Paint.Style.STROKE);
        fingerPaint.setStrokeWidth(4f);
        setMinimumHeight(220);
    }

    void setListener(Listener l) {
        listener = l;
    }

    private void invalidateFinger(float px, float py) {
        int r = 32; // 26px circle + stroke
        int l = (int) Math.min(px, fingerX) - r;
        int t = (int) Math.min(py, fingerY) - r;
        int rr = (int) Math.max(px, fingerX) + r;
        int b = (int) Math.max(py, fingerY) + r;
        invalidate(Math.max(0, l), Math.max(0, t), Math.min(getWidth(), rr), Math.min(getHeight(), b));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        for (float fx = 0.16f; fx < 1f; fx += 0.17f) {
            for (float fy = 0.2f; fy < 1f; fy += 0.2f) {
                canvas.drawCircle(w * fx, h * fy, 4f, dotPaint);
            }
        }
        if (down) {
            canvas.drawCircle(fingerX, fingerY, 26f, fingerPaint);
        } else {
            canvas.drawText("Touchpad — swipe or tap", w / 2f, h / 2f + 12f, hintPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float w = Math.max(1, getWidth());
        float h = Math.max(1, getHeight());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // Stop the enclosing ScrollView from stealing this drag.
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                downPtr = e.getPointerId(0);
                down = true;
                downX = fingerX = e.getX();
                downY = fingerY = e.getY();
                downTime = System.currentTimeMillis();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float px = fingerX, py = fingerY;
                int idx = e.findPointerIndex(downPtr);
                if (idx >= 0) {
                    fingerX = e.getX(idx);
                    fingerY = e.getY(idx);
                }
                // Partial redraw: only old+new finger-circle bounds
                // (full invalidate repainted the whole pad per event).
                invalidateFinger(px, py);
                return true;
            }
            case MotionEvent.ACTION_UP: {
                int idx = e.findPointerIndex(downPtr);
                float x = idx >= 0 ? e.getX(idx) : fingerX;
                float y = idx >= 0 ? e.getY(idx) : fingerY;
                boolean wasDown = down;
                down = false;
                downPtr = -1;
                invalidate();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (listener == null || !wasDown) return true;
                float moved = (float) Math.hypot(x - downX, y - downY);
                long dt = System.currentTimeMillis() - downTime;
                if (moved < 18f && dt < 350) {
                    listener.onTap(x / w, y / h);
                } else {
                    int dur = (int) Math.max(120, Math.min(900, dt));
                    listener.onSwipe(downX / w, downY / h, x / w, y / h, dur);
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                down = false;
                downPtr = -1;
                invalidate();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            }
            default:
                return true;
        }
    }
}
