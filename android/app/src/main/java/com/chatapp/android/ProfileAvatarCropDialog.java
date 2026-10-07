package com.chatapp.android;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Full-screen editor for positioning a square avatar crop inside a circular guide. */
public final class ProfileAvatarCropDialog extends Dialog {
    public interface OnCropCompleteListener {
        void onCropComplete(Bitmap croppedBitmap);
    }

    private final Activity activity;
    private final Bitmap source;
    private final OnCropCompleteListener listener;
    private CropImageView cropImageView;
    private LinearLayout root;

    public ProfileAvatarCropDialog(Activity activity, Bitmap source, OnCropCompleteListener listener) {
        super(activity);
        this.activity = activity;
        this.source = source;
        this.listener = listener;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCancelable(true);
        setCanceledOnTouchOutside(false);
        setContentView(createContent());
    }

    @Override
    public void show() {
        super.show();
        Window window = getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        window.setGravity(Gravity.CENTER);
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
        window.setDecorFitsSystemWindows(false);
        window.getDecorView().setSystemUiVisibility(0);
        root.requestApplyInsets();
    }

    private View createContent() {
        root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int safeTypes = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            android.graphics.Insets safe = insets.getInsets(safeTypes);
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });

        LinearLayout toolbar = new LinearLayout(activity);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(4), 0, dp(16), 0);
        toolbar.setBackgroundColor(Color.rgb(32, 32, 32));
        ImageButton back = new ImageButton(activity);
        back.setImageResource(R.drawable.ic_arrow_back);
        back.setColorFilter(Color.WHITE);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription("Quay lại");
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(56)));
        back.setOnClickListener(view -> dismiss());
        TextView title = new TextView(activity);
        title.setText("Cắt ảnh đại diện");
        title.setTextColor(Color.WHITE);
        title.setTextSize(20);
        title.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        toolbar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        TextView instructions = new TextView(activity);
        instructions.setText("Kéo ảnh để di chuyển · Chụm hoặc mở hai ngón để zoom");
        instructions.setTextColor(Color.LTGRAY);
        instructions.setTextSize(16);
        instructions.setGravity(Gravity.CENTER);
        instructions.setPadding(dp(16), 0, dp(16), 0);
        instructions.setBackgroundColor(Color.rgb(24, 24, 24));
        root.addView(instructions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        cropImageView = new CropImageView(activity, source);
        cropImageView.setContentDescription(
                "Vùng căn ảnh đại diện. Kéo để di chuyển; chụm hoặc mở hai ngón để phóng to, thu nhỏ.");
        root.addView(cropImageView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout footer = new LinearLayout(activity);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(20), dp(8), dp(20), dp(8));
        TextView cancel = new TextView(activity);
        cancel.setText("Hủy");
        cancel.setTextColor(Color.WHITE);
        cancel.setTextSize(16);
        cancel.setGravity(Gravity.CENTER);
        cancel.setMinWidth(dp(72));
        cancel.setMinHeight(dp(48));
        cancel.setFocusable(true);
        cancel.setContentDescription("Hủy cắt ảnh đại diện");
        cancel.setOnClickListener(view -> dismiss());
        footer.addView(cancel, new LinearLayout.LayoutParams(0, dp(52), 1));

        TextView done = new TextView(activity);
        done.setText("XONG");
        done.setTextColor(Color.WHITE);
        done.setTextSize(16);
        done.setTypeface(android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.NORMAL));
        done.setGravity(Gravity.CENTER);
        done.setMinWidth(dp(108));
        done.setFocusable(true);
        done.setPadding(dp(24), 0, dp(24), 0);
        done.setBackground(roundBackground(Color.rgb(23, 107, 71), dp(28)));
        done.setContentDescription("Lưu ảnh đại diện đã căn chỉnh");
        done.setOnClickListener(view -> {
            Bitmap cropped = cropImageView.createCroppedBitmap();
            if (cropped == null) return;
            listener.onCropComplete(cropped);
            dismiss();
        });
        footer.addView(done, new LinearLayout.LayoutParams(dp(112), dp(48)));
        root.addView(footer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(68)));
        return root;
    }

    private GradientDrawable roundBackground(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(radius);
        return background;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private final class CropImageView extends View {
        private final Bitmap bitmap;
        private final Matrix matrix = new Matrix();
        private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path outsideCrop = new Path();
        private final RectF imageBounds = new RectF();
        private final ScaleGestureDetector scaleDetector;
        private float centerX;
        private float centerY;
        private float radius;
        private float baseScale;
        private float currentScale;
        private float lastX;
        private float lastY;
        private boolean initialized;

        CropImageView(Activity context, Bitmap bitmap) {
            super(context);
            this.bitmap = bitmap;
            setBackgroundColor(Color.BLACK);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            dimPaint.setColor(0x99000000);
            outlinePaint.setStyle(Paint.Style.STROKE);
            outlinePaint.setStrokeWidth(dp(4));
            outlinePaint.setColor(Color.WHITE);
            scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                    if (!initialized) return false;
                    float targetScale = Math.max(baseScale, Math.min(baseScale * 5f,
                            currentScale * detector.getScaleFactor()));
                    float ratio = targetScale / currentScale;
                    matrix.postScale(ratio, ratio, detector.getFocusX(), detector.getFocusY());
                    currentScale = targetScale;
                    constrainImageToCrop();
                    invalidate();
                    return true;
                }
            });
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            float diameter = Math.max(dp(4), Math.min(width - dp(28), height - dp(28)));
            centerX = width / 2f;
            centerY = height / 2f;
            radius = diameter / 2f;
            initializeTransform();
        }

        private void initializeTransform() {
            if (bitmap == null || bitmap.isRecycled() || radius <= 0) return;
            float diameter = radius * 2f;
            baseScale = Math.max(diameter / bitmap.getWidth(), diameter / bitmap.getHeight());
            currentScale = baseScale;
            matrix.setScale(baseScale, baseScale);
            matrix.postTranslate(centerX - bitmap.getWidth() * baseScale / 2f,
                    centerY - bitmap.getHeight() * baseScale / 2f);
            initialized = true;
            constrainImageToCrop();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(Color.BLACK);
            if (bitmap == null || bitmap.isRecycled()) return;
            if (!initialized) initializeTransform();
            if (!initialized) return;
            canvas.drawBitmap(bitmap, matrix, imagePaint);
            outsideCrop.reset();
            outsideCrop.setFillType(Path.FillType.EVEN_ODD);
            outsideCrop.addRect(0, 0, getWidth(), getHeight(), Path.Direction.CW);
            outsideCrop.addCircle(centerX, centerY, radius, Path.Direction.CW);
            canvas.drawPath(outsideCrop, dimPaint);
            canvas.drawCircle(centerX, centerY, radius, outlinePaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            scaleDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    lastX = event.getX();
                    lastY = event.getY();
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (initialized && event.getPointerCount() == 1 && !scaleDetector.isInProgress()) {
                        float x = event.getX();
                        float y = event.getY();
                        matrix.postTranslate(x - lastX, y - lastY);
                        lastX = x;
                        lastY = y;
                        constrainImageToCrop();
                        invalidate();
                    }
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP -> {
                    int remaining = event.getActionIndex() == 0 ? 1 : 0;
                    if (remaining < event.getPointerCount()) {
                        lastX = event.getX(remaining);
                        lastY = event.getY(remaining);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    performClick();
                    return true;
                }
                default -> {
                    return true;
                }
            }
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }

        private void constrainImageToCrop() {
            if (!initialized) return;
            imageBounds.set(0, 0, bitmap.getWidth(), bitmap.getHeight());
            matrix.mapRect(imageBounds);
            float cropLeft = centerX - radius;
            float cropRight = centerX + radius;
            float cropTop = centerY - radius;
            float cropBottom = centerY + radius;
            float dx = imageBounds.left > cropLeft ? cropLeft - imageBounds.left
                    : imageBounds.right < cropRight ? cropRight - imageBounds.right : 0;
            float dy = imageBounds.top > cropTop ? cropTop - imageBounds.top
                    : imageBounds.bottom < cropBottom ? cropBottom - imageBounds.bottom : 0;
            if (dx != 0 || dy != 0) {
                matrix.postTranslate(dx, dy);
            }
        }

        Bitmap createCroppedBitmap() {
            if (!initialized || bitmap == null || bitmap.isRecycled()) return null;
            Matrix inverse = new Matrix();
            if (!matrix.invert(inverse)) return null;
            RectF sourceCrop = new RectF(centerX - radius, centerY - radius,
                    centerX + radius, centerY + radius);
            inverse.mapRect(sourceCrop);
            int left = Math.max(0, (int) Math.floor(sourceCrop.left));
            int top = Math.max(0, (int) Math.floor(sourceCrop.top));
            int right = Math.min(bitmap.getWidth(), (int) Math.ceil(sourceCrop.right));
            int bottom = Math.min(bitmap.getHeight(), (int) Math.ceil(sourceCrop.bottom));
            int side = Math.min(right - left, bottom - top);
            if (side <= 0) return null;
            left = Math.max(0, Math.min(bitmap.getWidth() - side, left + (right - left - side) / 2));
            top = Math.max(0, Math.min(bitmap.getHeight() - side, top + (bottom - top - side) / 2));
            return Bitmap.createBitmap(bitmap, left, top, side, side);
        }

        private int dp(int value) {
            return Math.round(value * getResources().getDisplayMetrics().density);
        }
    }
}
