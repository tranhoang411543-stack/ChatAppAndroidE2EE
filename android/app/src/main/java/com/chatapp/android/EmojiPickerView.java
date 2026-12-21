package com.chatapp.android;

import android.app.Activity;
import android.os.Build;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.AbsListView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageButton;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/** A scrollable set of Unicode emoji for the current message draft. */
final class EmojiPickerView extends GridView {
    private static final String[] EMOJI = {
            "😀", "😃", "😄", "😁", "😆", "😅", "😂", "🤣",
            "🙂", "🙃", "😉", "😊", "😍", "🥰", "😘", "😋",
            "😜", "🤪", "🤔", "🤭", "🤫", "😐", "🙄", "😏",
            "😴", "😎", "🤩", "🥳", "😮", "😱", "😳", "🥺",
            "😢", "😭", "😤", "😠", "😡", "😔", "😕", "😬",
            "👍", "👎", "👏", "🙌", "🙏", "👋", "👌", "✌️",
            "🤝", "💪", "🤞", "✋", "❤️", "🧡", "💛", "💚",
            "💙", "💜", "🤍", "💔", "💕", "💖", "💯", "🔥",
            "✨", "🎉", "🎂", "🎁", "🌟", "🌈", "🌸", "☀️",
            "🐱", "🐶", "🍀", "☕", "🍕", "🎵", "✅", "❌"
    };

    private final Activity activity;
    private final EditText input;
    private final ImageButton toggle;
    private OnBackInvokedCallback backCallback;
    private boolean open;

    EmojiPickerView(Activity activity, EditText input, ImageButton toggle) {
        super(activity);
        this.activity = activity;
        this.input = input;
        this.toggle = toggle;
        int cellSize = dp(48);
        setNumColumns(AUTO_FIT);
        setColumnWidth(cellSize);
        setStretchMode(STRETCH_COLUMN_WIDTH);
        setPadding(dp(8), dp(8), dp(8), dp(8));
        setClipToPadding(false);
        setBackgroundColor(activity.getColor(R.color.canvas));
        setVisibility(View.GONE);
        setAdapter(new ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, EMOJI) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView cell = (TextView) super.getView(position, convertView, parent);
                cell.setTextSize(26);
                cell.setGravity(Gravity.CENTER);
                cell.setPadding(0, 0, 0, 0);
                cell.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellSize));
                return cell;
            }
        });
        setOnItemClickListener((parent, cell, position, id) -> insert(EMOJI[position]));
        toggle.setOnClickListener(view -> {
            if (!close()) open();
        });
    }

    private void open() {
        open = true;
        toggle.setSelected(true);
        toggle.setContentDescription("Đóng bảng emoji");
        input.setShowSoftInputOnFocus(false);
        input.requestFocus();
        WindowInsets insets = input.getRootWindowInsets();
        updateImeVisibility(insets != null && insets.isVisible(WindowInsets.Type.ime()));
        WindowInsetsController controller = input.getWindowInsetsController();
        if (controller != null) controller.hide(WindowInsets.Type.ime());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback = this::close;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
    }

    void updateImeVisibility(boolean keyboardVisible) {
        if (open) setVisibility(keyboardVisible ? View.GONE : View.VISIBLE);
    }

    boolean close() {
        if (!open) return false;
        open = false;
        setVisibility(View.GONE);
        toggle.setSelected(false);
        toggle.setContentDescription("Chèn emoji");
        input.setShowSoftInputOnFocus(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback != null) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        return true;
    }

    @Override protected void onDetachedFromWindow() {
        close();
        super.onDetachedFromWindow();
    }

    private void insert(String emoji) {
        input.clearComposingText();
        Editable draft = input.getText();
        int length = draft.length();
        int start = input.getSelectionStart();
        int end = input.getSelectionEnd();
        if (start < 0 || end < 0) start = end = length;
        int from = Math.min(start, end);
        int to = Math.max(start, end);
        draft.replace(from, to, emoji);
        input.setSelection(draft.length() - (length - to));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
