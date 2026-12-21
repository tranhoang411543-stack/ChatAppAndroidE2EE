package com.chatapp.android;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

final class MediaViewerHeader {
    private MediaViewerHeader() {}

    static LinearLayout create(Activity activity, String name, View avatar, Runnable dismiss,
            String downloadDescription, Consumer<Runnable> download) {
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0xE6000000, 0x66000000}));
        header.setPadding(dp(activity, 6), 0, dp(activity, 6), 0);
        int buttonWidth = dp(activity, 48);
        int buttonHeight = dp(activity, 52);

        ImageButton back = iconButton(activity, R.drawable.ic_arrow_back, "Quay lại cuộc trò chuyện");
        back.setOnClickListener(view -> dismiss.run());
        header.addView(back, new LinearLayout.LayoutParams(buttonWidth, buttonHeight));
        header.addView(avatar, new LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36)));

        TextView title = new TextView(activity);
        title.setText(name);
        title.setTextColor(Color.WHITE);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPaddingRelative(dp(activity, 10), 0, dp(activity, 4), 0);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        ImageButton save = iconButton(activity, R.drawable.ic_chat_video_download, downloadDescription);
        save.setOnClickListener(view -> {
            save.setEnabled(false);
            save.setAlpha(0.5f);
            download.accept(() -> {
                save.setEnabled(true);
                save.setAlpha(1f);
            });
        });
        header.addView(save, new LinearLayout.LayoutParams(buttonWidth, buttonHeight));
        return header;
    }

    static ImageButton iconButton(Activity activity, int image, String description) {
        ImageButton button = new ImageButton(activity);
        button.setImageResource(image);
        button.setColorFilter(Color.WHITE);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
        int padding = dp(activity, 11);
        button.setPadding(padding, padding, padding, padding);
        button.setContentDescription(description);
        return button;
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
