package com.chatapp.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.function.IntConsumer;

final class MessageActionsDialog {
    enum Reaction {
        HEART(1, "❤️", "Tim"), LIKE(2, "👍", "Thích"), LAUGH(3, "😂", "Haha"),
        SURPRISE(4, "😮", "Ngạc nhiên"), CRY(5, "😭", "Khóc"), ANGRY(6, "😠", "Giận");

        final int code;
        final String emoji;
        final String label;

        Reaction(int code, String emoji, String label) {
            this.code = code;
            this.emoji = emoji;
            this.label = label;
        }
    }

    record SaveOption(String label, Runnable action) {}

    private MessageActionsDialog() {}

    static Dialog show(Activity activity, View anchor, String messageDescription, int ownReaction,
            IntConsumer react, Runnable reply, Runnable forward, SaveOption save, Runnable recall) {
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout overlay = new FrameLayout(activity);
        overlay.setOnClickListener(view -> dialog.dismiss());

        int margin = dp(activity, 16);
        int gap = dp(activity, 10);
        Rect visible = new Rect();
        anchor.getWindowVisibleDisplayFrame(visible);
        int[] anchorLocation = new int[2];
        anchor.getLocationOnScreen(anchorLocation);

        LinearLayout stack = new LinearLayout(activity);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setClickable(true);
        FrameLayout.LayoutParams stackLayout = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        stackLayout.setMargins(margin, 0, margin, 0);
        overlay.addView(stack, stackLayout);

        int availableWidth = Math.max(1, visible.width() - margin * 2);
        int availableHeight = Math.max(dp(activity, 56), Math.min(dp(activity, 380), visible.height() - dp(activity, 168)));
        float scale = Math.min(1f, Math.min((float) availableWidth / Math.max(1, anchor.getWidth()),
                (float) availableHeight / Math.max(1, anchor.getHeight())));
        Bitmap preview = Bitmap.createBitmap(Math.max(1, (int) (anchor.getWidth() * scale)),
                Math.max(1, (int) (anchor.getHeight() * scale)), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(preview);
        canvas.scale(scale, scale);
        anchor.draw(canvas);
        ImageView selected = new ImageView(activity);
        selected.setImageBitmap(preview);
        selected.setContentDescription(messageDescription);
        selected.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout focusedRow = new FrameLayout(activity);
        FrameLayout.LayoutParams previewLayout = new FrameLayout.LayoutParams(preview.getWidth(), preview.getHeight());
        previewLayout.leftMargin = Math.max(0, Math.min(availableWidth - preview.getWidth(),
                anchorLocation[0] - visible.left - margin));
        focusedRow.addView(selected, previewLayout);
        stack.addView(focusedRow, new LinearLayout.LayoutParams(-1, -2));

        if (react != null) {
            LinearLayout reactions = surfaceRow(activity);
            reactions.setPadding(dp(activity, 4), dp(activity, 3), dp(activity, 4), dp(activity, 3));
            for (Reaction reaction : Reaction.values()) {
                TextView option = new TextView(activity);
                option.setGravity(Gravity.CENTER);
                option.setTextSize(24);
                option.setTextColor(activity.getColor(R.color.ink));
                option.setText(reaction.emoji);
                option.setContentDescription(ownReaction == reaction.code
                        ? "Bỏ cảm xúc " + reaction.label : "Thả " + reaction.label);
                int fill = ownReaction == reaction.code ? activity.getColor(R.color.primary_soft) : Color.TRANSPARENT;
                option.setBackground(new RippleDrawable(ColorStateList.valueOf(activity.getColor(R.color.primary_soft)),
                        rounded(activity, fill, 24), rounded(activity, Color.WHITE, 24)));
                option.setOnClickListener(view -> {
                    dialog.dismiss();
                    react.accept(reaction.code);
                });
                reactions.addView(option, new LinearLayout.LayoutParams(0, dp(activity, 48), 1));
            }
            appendRow(stack, reactions, gap);
        }
        LinearLayout actions = surfaceRow(activity);
        if (reply != null) addAction(activity, actions, dialog, R.drawable.ic_chat_reply, "Phản hồi", R.color.primary_dark, reply);
        if (forward != null) addAction(activity, actions, dialog, R.drawable.ic_chat_forward, "Chuyển tiếp", R.color.primary_dark, forward);
        if (save != null) addAction(activity, actions, dialog, R.drawable.ic_chat_video_download, save.label(), R.color.primary_dark, save.action());
        if (recall != null) addAction(activity, actions, dialog, R.drawable.ic_chat_recall, "Thu hồi", R.color.danger, recall);
        appendRow(stack, actions, gap);

        dialog.setContentView(overlay);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            window.setDimAmount(0.30f);
        }
        dialog.setOnDismissListener(ignored -> selected.setImageDrawable(null));
        dialog.show();
        if (window != null) window.setLayout(-1, -1);
        overlay.post(() -> {
            int[] overlayLocation = new int[2];
            overlay.getLocationOnScreen(overlayLocation);
            int bottom = Math.max(margin, overlay.getHeight() - stack.getHeight() - margin);
            stack.setTranslationY(Math.max(margin, Math.min(bottom, anchorLocation[1] - overlayLocation[1])));
        });
        return dialog;
    }

    private static LinearLayout surfaceRow(Activity activity) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER);
        row.setBackground(rounded(activity, activity.getColor(R.color.surface), 18));
        row.setElevation(dp(activity, 4));
        return row;
    }

    private static void appendRow(LinearLayout stack, View row, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = gap;
        stack.addView(row, params);
    }

    private static void addAction(Activity activity, LinearLayout row, Dialog dialog, int icon, String label,
            int colorResource, Runnable action) {
        TextView item = new TextView(activity);
        item.setGravity(Gravity.CENTER);
        item.setText(label);
        item.setTextColor(activity.getColor(colorResource));
        item.setTextSize(14);
        item.setMinHeight(dp(activity, 64));
        item.setCompoundDrawablePadding(dp(activity, 4));
        android.graphics.drawable.Drawable drawable = activity.getDrawable(icon);
        if (drawable != null) {
            drawable.setTint(activity.getColor(colorResource));
            item.setCompoundDrawablesWithIntrinsicBounds(null, drawable, null, null);
        }
        item.setPadding(dp(activity, 5), dp(activity, 10), dp(activity, 5), dp(activity, 5));
        item.setBackground(new RippleDrawable(ColorStateList.valueOf(activity.getColor(R.color.primary_soft)),
                null, rounded(activity, Color.WHITE, 14)));
        item.setOnClickListener(view -> {
            dialog.dismiss();
            action.run();
        });
        row.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    }

    private static GradientDrawable rounded(Activity activity, int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(activity, radius));
        return background;
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
