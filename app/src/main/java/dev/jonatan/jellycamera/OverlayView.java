package dev.jonatan.jellycamera;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.LinearInterpolator;

final class OverlayView extends View {
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focus = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float focusX = -1;
    private float focusY = -1;
    private float focusAlpha;
    private float focusScale = 1f;
    private boolean gridVisible = true;
    private ValueAnimator focusAnimator;
    private final float density;

    OverlayView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        grid.setColor(0x66FFFFFF);
        grid.setStrokeWidth(density);
        focus.setColor(0xFFFFE66D);
        focus.setStyle(Paint.Style.STROKE);
        focus.setStrokeWidth(2f * density);
        focus.setStrokeCap(Paint.Cap.SQUARE);
        setClickable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void showFocus(float x, float y) {
        float inset = 25f * density;
        focusX = Math.max(inset, Math.min(x, getWidth() - inset));
        focusY = Math.max(inset, Math.min(y, getHeight() - inset));
        if (focusAnimator != null) focusAnimator.cancel();
        focusAnimator = ValueAnimator.ofFloat(0f, 1f);
        focusAnimator.setDuration(1050);
        focusAnimator.setInterpolator(new LinearInterpolator());
        focusAnimator.addUpdateListener(animation -> {
            float progress = (float) animation.getAnimatedValue();
            if (progress < 0.18f) {
                focusScale = 1.25f - 0.25f * (progress / 0.18f);
                focusAlpha = 1f;
            } else if (progress < 0.74f) {
                focusScale = 1f;
                focusAlpha = 1f;
            } else {
                focusAlpha = 1f - (progress - 0.74f) / 0.26f;
            }
            if (progress >= 1f) focusX = -1f;
            invalidate();
        });
        focusAnimator.start();
    }

    void setGridVisible(boolean visible) {
        gridVisible = visible;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (gridVisible) {
            float thirdW = getWidth() / 3f;
            float thirdH = getHeight() / 3f;
            canvas.drawLine(thirdW, 0, thirdW, getHeight(), grid);
            canvas.drawLine(thirdW * 2, 0, thirdW * 2, getHeight(), grid);
            canvas.drawLine(0, thirdH, getWidth(), thirdH, grid);
            canvas.drawLine(0, thirdH * 2, getWidth(), thirdH * 2, grid);
        }
        if (focusX >= 0 && focusAlpha > 0f) drawFocusReticle(canvas);
    }

    private void drawFocusReticle(Canvas canvas) {
        float half = 22f * density * focusScale;
        float arm = 8f * density * focusScale;
        float left = focusX - half;
        float right = focusX + half;
        float top = focusY - half;
        float bottom = focusY + half;
        focus.setAlpha(Math.round(255 * focusAlpha));

        canvas.drawLine(left, top, left + arm, top, focus);
        canvas.drawLine(left, top, left, top + arm, focus);
        canvas.drawLine(right, top, right - arm, top, focus);
        canvas.drawLine(right, top, right, top + arm, focus);
        canvas.drawLine(left, bottom, left + arm, bottom, focus);
        canvas.drawLine(left, bottom, left, bottom - arm, focus);
        canvas.drawLine(right, bottom, right - arm, bottom, focus);
        canvas.drawLine(right, bottom, right, bottom - arm, focus);
    }

    @Override protected void onDetachedFromWindow() {
        if (focusAnimator != null) focusAnimator.cancel();
        super.onDetachedFromWindow();
    }
}
