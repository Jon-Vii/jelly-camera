package dev.jonatan.jellycamera;

import android.content.Context;
import android.util.AttributeSet;
import android.view.TextureView;

final class AutoFitTextureView extends TextureView {
    private int ratioWidth;
    private int ratioHeight;

    AutoFitTextureView(Context context) {
        this(context, null);
    }

    AutoFitTextureView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    void setAspectRatio(int width, int height) {
        ratioWidth = width;
        ratioHeight = height;
        requestLayout();
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        if (ratioWidth == 0 || ratioHeight == 0) {
            setMeasuredDimension(width, height);
        } else if (width < height * ratioWidth / ratioHeight) {
            setMeasuredDimension(width, width * ratioHeight / ratioWidth);
        } else {
            setMeasuredDimension(height * ratioWidth / ratioHeight, height);
        }
    }
}
