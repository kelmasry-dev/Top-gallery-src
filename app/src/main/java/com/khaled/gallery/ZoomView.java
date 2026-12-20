package com.khaled.gallery;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * Full-screen image surface: pinch to zoom, double tap to zoom, drag when zoomed,
 * quick horizontal swipe to change photo, quick swipe up to send it to the bin.
 * No dependency beyond the platform, so it always compiles.
 */
public class ZoomView extends View {

    public interface Listener {
        void swipe(int step);
        void tap();
        void up();
    }

    private final Matrix matrix = new Matrix();
    private final float[] values = new float[9];
    private Drawable drawable;
    private Listener listener;
    private float scale = 1f, baseX, baseY, downX, downY;
    private long downAt;
    private boolean moved;

    private final ScaleGestureDetector pinch;
    private final GestureDetector gestures;

    public ZoomView(Context c, Listener l) {
        super(c);
        listener = l;
        setLayerType(LAYER_TYPE_HARDWARE, null);
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                float next = Math.max(1f, Math.min(6f, scale * d.getScaleFactor()));
                if (next == scale) return true;
                float cx = d.getFocusX(), cy = d.getFocusY();
                matrix.postScale(next / scale, next / scale, cx, cy);
                scale = next;
                clamp();
                invalidate();
                return true;
            }
        });
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (scale > 1.05f) {
                    scale = 1f;
                    matrix.reset();
                    apply();
                } else {
                    scale = 2.5f;
                    matrix.postScale(scale, scale, e.getX(), e.getY());
                    clamp();
                }
                invalidate();
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listener != null) listener.tap();
                return true;
            }
        });
    }

    public void show(Drawable d) {
        drawable = d;
        scale = 1f;
        matrix.reset();
        apply();
        invalidate();
    }

    private void apply() {
        if (drawable == null) return;
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float dw = drawable.getIntrinsicWidth(), dh = drawable.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;
        float fit = Math.min(w / dw, h / dh);
        matrix.reset();
        matrix.postScale(fit, fit);
        matrix.postTranslate((w - dw * fit) / 2f, (h - dh * fit) / 2f);
        matrix.postScale(scale, scale, w / 2f, h / 2f);
        clamp();
    }

    private void clamp() {
        matrix.getValues(values);
        baseX = values[Matrix.MTRANS_X];
        baseY = values[Matrix.MTRANS_Y];
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        apply();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        pinch.onTouchEvent(e);
        gestures.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                downAt = System.currentTimeMillis();
                moved = false;
                matrix.getValues(values);
                baseX = values[Matrix.MTRANS_X];
                baseY = values[Matrix.MTRANS_Y];
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true;
                if (scale > 1.05f && !pinch.isInProgress()) {
                    matrix.getValues(values);
                    matrix.postTranslate(dx - (values[Matrix.MTRANS_X] - baseX),
                            dy - (values[Matrix.MTRANS_Y] - baseY));
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                float ux = e.getX() - downX, uy = e.getY() - downY;
                long dt = System.currentTimeMillis() - downAt;
                if (dt < 420 && Math.abs(ux) > getWidth() * 0.22f && Math.abs(ux) > Math.abs(uy)) {
                    if (listener != null) listener.swipe(ux > 0 ? -1 : 1);
                } else if (dt < 420 && uy < -getHeight() * 0.18f && Math.abs(uy) > Math.abs(ux)) {
                    if (listener != null) listener.up();
                } else if (moved && scale > 1.05f) {
                    clamp();
                }
                return true;
            default:
                return true;
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (drawable == null) return;
        int save = canvas.save();
        canvas.concat(matrix);
        drawable.setBounds(0, 0, drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
        drawable.draw(canvas);
        canvas.restoreToCount(save);
    }
}
