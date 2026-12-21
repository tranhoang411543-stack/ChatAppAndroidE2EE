package com.chatapp.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** Circular progress shown over an attachment being sent or saved. */
final class AttachmentProgress extends View {
    static final int DIAMETER_DP = 56;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF ring = new RectF();
    private final String action;
    private final float stroke;
    private int percent = -1;

    AttachmentProgress(Context context, String action) {
        super(context);
        this.action = action;
        stroke = 3 * getResources().getDisplayMetrics().density;
        paint.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity);
        paint.setTextAlign(Paint.Align.CENTER);
        setPercent(0);
    }

    void setPercent(int value) {
        if (value == percent) return;
        percent = value;
        setContentDescription(action + " " + value + "%");
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float x = getWidth() / 2f;
        float y = getHeight() / 2f;
        float radius = Math.min(x, y);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xBF000000);
        canvas.drawCircle(x, y, radius, paint);
        float inset = radius - stroke;
        ring.set(x - inset, y - inset, x + inset, y + inset);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setColor(0x55FFFFFF);
        canvas.drawOval(ring, paint);
        paint.setColor(Color.WHITE);
        canvas.drawArc(ring, -90, 3.6f * percent, false, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawText(percent + "%", x, y - (paint.ascent() + paint.descent()) / 2f, paint);
    }
}
