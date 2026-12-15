package com.ganesh.tvremote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * Phone mouse-pad. Dragging emits relative pixel deltas (the Activity
 * coalesces them into daemon mouse-move commands); a tap is a left
 * click, a long-press a right click. When the TV-side mouse device is
 * unavailable the Activity falls back using the reported fractions.
 */
final class MousePadView extends View {

    interface Listener {
        void onMouseMove(float dxPx, float dyPx);
        void onTap(float nx, float ny, boolean longPress);
        void onDragEnd(float nx1, float ny1, float nx2, float ny2);
    }

    private Listener listener;
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fingerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int downPtr = -1;
    private float downX, downY, lastX, lastY, fingerX, fingerY;
    private long downTime;
    private boolean down;
    private boolean moved;

    MousePadView(Context c) {
        super(c);
        dotPaint.setColor(0x26FFFFFF);
        hintPaint.setColor(0x88FFFFFF);
        hintPaint.setTextAlign(Paint.Align.CENTER);
        hintPaint.setTextSize(30f);
        fingerPaint.setColor(0x66FFFFFF);
        fingerPaint.setStyle(Paint.Style.STROKE);
        fingerPaint.setStrokeWidth(4f);
        setMinimumHeight(200);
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
            canvas.drawText("Mouse pad — drag to move cursor", w / 2f, h / 2f - 8f, hintPaint);
            canvas.drawText("tap = click · hold = right-click", w / 2f, h / 2f + 30f, hintPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float w = Math.max(1, getWidth());
        float h = Math.max(1, getHeight());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // Stop the enclosing ScrollView from stealing this drag
                // (otherwise the page scrolls instead of the cursor moving).
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                downPtr = e.getPointerId(0);
                down = true;
                moved = false;
                downX = lastX = fingerX = e.getX();
                downY = lastY = fingerY = e.getY();
                downTime = System.currentTimeMillis();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                int idx = e.findPointerIndex(downPtr);
                if (idx < 0) return true;
                float prevFingerX = fingerX, prevFingerY = fingerY;
                float x = e.getX(idx);
                float y = e.getY(idx);
                // Float deltas: rounding per-event here would lose slow-drag
                // movement (sub-pixel steps rounding to 0 forever).
                float dx = x - lastX;
                float dy = y - lastY;
                lastX = x;
                lastY = y;
                fingerX = x;
                fingerY = y;
                if (Math.hypot(x - downX, y - downY) > 18f) moved = true;
                if (listener != null && (dx != 0f || dy != 0f)) {
                    listener.onMouseMove(dx, dy);
                }
                invalidateFinger(prevFingerX, prevFingerY);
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
                if (!moved && Math.hypot(x - downX, y - downY) < 18f) {
                    boolean longPress = System.currentTimeMillis() - downTime >= 600;
                    listener.onTap(x / w, y / h, longPress);
                } else {
                    listener.onDragEnd(downX / w, downY / h, x / w, y / h);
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
