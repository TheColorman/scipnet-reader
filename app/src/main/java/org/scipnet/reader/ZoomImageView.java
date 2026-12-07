package org.scipnet.reader;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ImageView;

public final class ZoomImageView extends View {
    private static final float FIT = 1f;
    private static final float DOUBLE_TAP_ZOOM = 3f;
    private static final float MAX_ZOOM = 8f;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF destination = new RectF();
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    private Bitmap bitmap;
    private float fitScale;
    private float zoom = FIT;
    private float left;
    private float top;
    private Viewport pendingViewport;

    record Viewport(float zoom, float centerX, float centerY) {}

    public ZoomImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setClickable(true);
        setFocusable(true);

        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    private float lastFocusX;
                    private float lastFocusY;

                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        lastFocusX = detector.getFocusX();
                        lastFocusY = detector.getFocusY();
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float focusX = detector.getFocusX();
                        float focusY = detector.getFocusY();
                        zoomFromTo(zoom * detector.getScaleFactor(), lastFocusX, lastFocusY,
                                focusX, focusY);
                        lastFocusX = focusX;
                        lastFocusY = focusY;
                        return true;
                    }
                });
        scaleDetector.setQuickScaleEnabled(false);
        scaleDetector.setStylusScaleEnabled(false);

        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent event) {
                        return true;
                    }

                    @Override
                    public boolean onScroll(MotionEvent down, MotionEvent move,
                            float distanceX, float distanceY) {
                        if (move.getPointerCount() == 1 && !scaleDetector.isInProgress()) {
                            left -= distanceX;
                            top -= distanceY;
                            updateBounds();
                        }
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent event) {
                        toggleZoom(event.getX(), event.getY());
                        return true;
                    }
                });
        gestureDetector.setIsLongpressEnabled(false);
    }

    void setBitmap(Bitmap bitmap) {
        this.bitmap = bitmap;
        fitImage();
    }

    Viewport viewport() {
        if (pendingViewport != null) {
            return pendingViewport;
        }
        if (destination.isEmpty()) {
            return new Viewport(FIT, 0.5f, 0.5f);
        }
        return new Viewport(zoom, (getWidth() / 2f - left) / destination.width(),
                (getHeight() / 2f - top) / destination.height());
    }

    void restoreViewport(Viewport viewport) {
        pendingViewport = viewport;
        fitImage();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        fitImage();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bitmap != null) {
            canvas.drawBitmap(bitmap, null, destination, paint);
        }
    }

    @Override
    @SuppressLint("ClickableViewAccessibility") // Touch zooms on double tap; accessibility uses performClick.
    public boolean onTouchEvent(MotionEvent event) {
        if (bitmap == null) {
            return false;
        }
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        if (bitmap == null) {
            return false;
        }
        toggleZoom(getWidth() / 2f, getHeight() / 2f);
        return true;
    }

    @Override
    public CharSequence getAccessibilityClassName() {
        return ImageView.class.getName();
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_CLICK, getResources().getText(zoom == FIT
                        ? R.string.image_viewer_zoom_in : R.string.image_viewer_fit)));
    }

    private void fitImage() {
        zoom = FIT;
        if (bitmap == null || getWidth() == 0 || getHeight() == 0) {
            destination.setEmpty();
            invalidate();
            return;
        }
        fitScale = Math.min((float) getWidth() / bitmap.getWidth(),
                (float) getHeight() / bitmap.getHeight());
        if (pendingViewport != null) {
            zoom = pendingViewport.zoom();
            left = getWidth() / 2f - pendingViewport.centerX() * bitmap.getWidth() * fitScale * zoom;
            top = getHeight() / 2f - pendingViewport.centerY() * bitmap.getHeight() * fitScale * zoom;
            pendingViewport = null;
        }
        updateBounds();
    }

    private void toggleZoom(float x, float y) {
        zoomFromTo(zoom == FIT ? DOUBLE_TAP_ZOOM : FIT, x, y, x, y);
    }

    private void zoomFromTo(float requestedZoom, float fromX, float fromY, float toX, float toY) {
        float boundedZoom = Math.max(FIT, Math.min(MAX_ZOOM, requestedZoom));
        float factor = boundedZoom / zoom;

        // Keep the content under the old gesture focus under the new focus before clamping.
        left = toX - (fromX - left) * factor;
        top = toY - (fromY - top) * factor;
        zoom = boundedZoom;
        updateBounds();
    }

    private void updateBounds() {
        float width = bitmap.getWidth() * fitScale * zoom;
        float height = bitmap.getHeight() * fitScale * zoom;
        left = clampOffset(left, getWidth(), width);
        top = clampOffset(top, getHeight(), height);
        destination.set(left, top, left + width, top + height);
        invalidate();
    }

    private static float clampOffset(float offset, int viewport, float imageSize) {
        return imageSize <= viewport
                ? (viewport - imageSize) / 2f
                : Math.max(viewport - imageSize, Math.min(0f, offset));
    }
}
