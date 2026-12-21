package com.chatapp.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;

import java.util.UUID;
import java.util.function.Consumer;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

final class ImageAttachmentDialog {
    private final UUID messageId;
    private final Dialog dialog;
    private final ImageView image;
    private final ProgressBar loading;

    ImageAttachmentDialog(Activity activity, UUID messageId, String fileName, String senderName, View avatar,
            Consumer<Runnable> download) {
        this.messageId = messageId;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setTitle("Ảnh · " + senderName);
        dialog.setCanceledOnTouchOutside(false);

        LinearLayout page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.BLACK);
        LinearLayout header = MediaViewerHeader.create(activity, senderName, avatar, this::dismiss,
                "Tải xuống ảnh", download);
        page.addView(header, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        FrameLayout viewport = new FrameLayout(activity);
        page.addView(viewport, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        viewport.addView(scroll, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));

        FrameLayout imageArea = new FrameLayout(activity);
        scroll.addView(imageArea, new ScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        image = new ImageView(activity);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("Ảnh: " + fileName);
        imageArea.addView(image, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER));

        loading = new ProgressBar(activity);
        loading.setContentDescription("Đang tải ảnh");
        loading.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
        int loaderSize = dp(activity, 36);
        viewport.addView(loading, new FrameLayout.LayoutParams(loaderSize, loaderSize, Gravity.CENTER));

        dialog.setOnDismissListener(ignored -> image.setImageDrawable(null));
        dialog.setContentView(page);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            window.setLayout(MATCH_PARENT, MATCH_PARENT);
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController bars = window.getInsetsController();
            if (bars != null) {
                bars.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
            page.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
            page.requestApplyInsets();
        }
    }

    UUID messageId() {
        return messageId;
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    void showImage(Bitmap bitmap) {
        image.setImageBitmap(bitmap);
        loading.setVisibility(View.GONE);
    }

    void dismiss() {
        dialog.dismiss();
    }

    private static int dp(Activity activity, int value) {
        return Math.round(activity.getResources().getDisplayMetrics().density * value);
    }
}
