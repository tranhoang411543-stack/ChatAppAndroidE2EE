package com.chatapp.android.call;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Chronometer;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chatapp.android.R;
import com.chatapp.android.model.Models;

import org.webrtc.SurfaceViewRenderer;

import java.util.Locale;

/** Full-screen caller and recipient controls in the app's own visual style. */
final class CallScreen {
    interface Actions {
        void accept();
        void end();
        void speaker();
        void microphone();
    }

    private static final int BACKGROUND = Color.rgb(8, 30, 25);
    private static final int PANEL = Color.rgb(20, 57, 45);
    private static final int SECONDARY_TEXT = Color.rgb(175, 208, 192);
    private static final int SELECTED = Color.rgb(51, 117, 88);
    private static final int END = Color.rgb(186, 47, 60);
    private static final int ACCEPT = Color.rgb(24, 126, 92);
    private static final int CONTROL_DIAMETER_DP = 64;

    private final Activity activity;
    private final Actions actions;
    private final Dialog dialog;
    private final LinearLayout header;
    private final LinearLayout controls;
    private final TextView status;
    private final Chronometer duration;
    private final FrameLayout avatarRing;
    private final SurfaceViewRenderer localVideo;
    private final SurfaceViewRenderer remoteVideo;
    private Control speaker;
    private Control mic;
    private Control accept;
    private Control end;
    private android.graphics.Insets safeArea = android.graphics.Insets.NONE;
    private boolean pictureInPicture;
    private long connectedAt;

    CallScreen(Activity activity, String peerName, Models.CallMedia media, boolean incoming, Actions actions) {
        this(activity, peerName, media, incoming, actions, null);
    }

    static CallScreen showRecipientBusy(Activity activity, String peerName, View avatar) {
        return new CallScreen(activity, peerName, null, false, null, avatar);
    }

    private CallScreen(Activity activity, String peerName, Models.CallMedia media, boolean incoming,
            Actions actions, View recipientAvatar) {
        this.activity = activity;
        this.actions = actions;
        boolean recipientBusy = recipientAvatar != null;
        boolean video = media == Models.CallMedia.VIDEO;
        dialog = video ? new Dialog(activity, android.R.style.Theme_Material_NoActionBar) : new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (!recipientBusy) dialog.setOnCancelListener(ignored -> actions.end());

        FrameLayout root = new FrameLayout(activity);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {Color.rgb(19, 66, 50), BACKGROUND, BACKGROUND}));
        if (video) {
            remoteVideo = new SurfaceViewRenderer(activity);
            localVideo = new SurfaceViewRenderer(activity);
            remoteVideo.setSecure(true);
            localVideo.setSecure(true);
            localVideo.setZOrderMediaOverlay(true);
            remoteVideo.setVisibility(View.GONE);
            localVideo.setVisibility(View.GONE);
            root.addView(remoteVideo, new FrameLayout.LayoutParams(-1, -1));
            root.addView(localVideo, new FrameLayout.LayoutParams(-1, -1));
        } else {
            remoteVideo = null;
            localVideo = null;
        }

        LinearLayout overlay = new LinearLayout(activity);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            safeArea = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            overlay.setPadding(dp(16) + safeArea.left, dp(12) + safeArea.top,
                    dp(16) + safeArea.right, dp(12) + safeArea.bottom);
            if (pictureInPicture) placeLocalPreview();
            return insets;
        });

        header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        overlay.addView(header, new LinearLayout.LayoutParams(-1, -2));
        TextView name = text(peerName, 32, Color.WHITE);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setTypeface(name.getTypeface(), Typeface.BOLD);
        name.setAccessibilityHeading(recipientBusy);
        LinearLayout.LayoutParams nameLayout = new LinearLayout.LayoutParams(-1, -2);
        nameLayout.topMargin = dp(32);
        header.addView(name, nameLayout);
        status = text(recipientBusy ? "Người nhận đang bận" : "", 16, SECONDARY_TEXT);
        LinearLayout.LayoutParams statusLayout = new LinearLayout.LayoutParams(-1, -2);
        statusLayout.topMargin = dp(16);
        header.addView(status, statusLayout);
        if (media == Models.CallMedia.AUDIO) {
            duration = new Chronometer(activity);
            duration.setGravity(Gravity.CENTER);
            duration.setTextColor(SECONDARY_TEXT);
            duration.setTextSize(16);
            duration.setVisibility(View.GONE);
            LinearLayout.LayoutParams durationLayout = new LinearLayout.LayoutParams(-1, -2);
            durationLayout.topMargin = dp(16);
            header.addView(duration, durationLayout);
        } else {
            duration = null;
        }

        FrameLayout center = new FrameLayout(activity);
        overlay.addView(center, new LinearLayout.LayoutParams(-1, 0, 1));
        View avatar = recipientAvatar;
        if (recipientBusy) {
            avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            avatar.setContentDescription(peerName);
        } else {
            TextView initials = text(initials(peerName), 48, Color.rgb(220, 247, 231));
            initials.setTypeface(initials.getTypeface(), Typeface.BOLD);
            initials.setBackground(shape(SELECTED, 52));
            avatar = initials;
        }
        avatarRing = new FrameLayout(activity);
        avatarRing.setBackground(shape(PANEL, 68));
        avatarRing.addView(avatar, new FrameLayout.LayoutParams(dp(104), dp(104), Gravity.CENTER));
        center.addView(avatarRing, new FrameLayout.LayoutParams(dp(136), dp(136), Gravity.CENTER));
        controls = new LinearLayout(activity);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(0, dp(12), 0, dp(8));
        overlay.addView(controls, new LinearLayout.LayoutParams(-1, -2));
        if (recipientBusy) {
            control(R.drawable.ic_call_close, "Đóng", PANEL, this::close);
        } else if (incoming) {
            control(R.drawable.ic_call_end, "Từ chối", END, actions::end);
            accept = control(video ? R.drawable.ic_call_video : R.drawable.ic_call_voice,
                    "Chấp nhận", ACCEPT, actions::accept);
            setStatus("Cuộc gọi đến");
        } else {
            showInCallControls(localVideo != null);
            setStatus("Đang chuẩn bị cuộc gọi…");
        }

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(BACKGROUND));
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_SECURE);
            window.setDecorFitsSystemWindows(false);
            if (video) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                window.setStatusBarColor(Color.TRANSPARENT);
                window.setNavigationBarColor(Color.TRANSPARENT);
                window.setNavigationBarDividerColor(Color.TRANSPARENT);
                window.setStatusBarContrastEnforced(false);
                window.setNavigationBarContrastEnforced(false);
                WindowManager.LayoutParams layout = window.getAttributes();
                layout.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                layout.setFitInsetsTypes(0);
                window.setAttributes(layout);
            }
            WindowInsetsController systemUi = window.getInsetsController();
            if (systemUi != null) systemUi.setSystemBarsAppearance(0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        dialog.show();
        if (window != null) window.setLayout(-1, -1);
    }

    void showInCallControls(boolean ringing) {
        controls.removeAllViews();
        accept = null;
        speaker = control(R.drawable.ic_call_speaker, "Loa", PANEL, actions::speaker);
        end = control(R.drawable.ic_call_end, ringing ? "Huỷ cuộc gọi" : "Kết thúc", END, actions::end);
        mic = control(R.drawable.ic_call_mic, "Mic", PANEL, actions::microphone);
    }

    void setAnswerEnabled(boolean enabled) {
        if (accept != null) accept.button().setEnabled(enabled);
    }

    void setStatus(String value) {
        if (header.getVisibility() != View.VISIBLE) return;
        status.setText(value);
        if (duration != null) duration.setVisibility(View.GONE);
        status.setVisibility(View.VISIBLE);
    }

    void accepted() {
        if (end != null) {
            end.label().setText("Kết thúc");
            end.button().setContentDescription("Kết thúc");
        }
        if (localVideo != null) {
            header.setVisibility(View.GONE);
            avatarRing.setVisibility(View.GONE);
            remoteVideo.setVisibility(View.VISIBLE);
            localVideo.setVisibility(View.VISIBLE);
        }
    }

    void showRemoteVideo() {
        if (localVideo == null || localVideo.getVisibility() != View.VISIBLE || pictureInPicture) return;
        pictureInPicture = true;
        placeLocalPreview();
    }

    private void placeLocalPreview() {
        FrameLayout.LayoutParams preview = new FrameLayout.LayoutParams(dp(104), dp(144), Gravity.TOP | Gravity.END);
        preview.topMargin = safeArea.top + dp(12);
        preview.setMarginEnd(safeArea.right + dp(16));
        localVideo.setLayoutParams(preview);
    }

    SurfaceViewRenderer localVideo() { return localVideo; }
    SurfaceViewRenderer remoteVideo() { return remoteVideo; }

    void connected() {
        if (duration == null) return;
        if (connectedAt == 0) connectedAt = SystemClock.elapsedRealtime();
        status.setVisibility(View.GONE);
        duration.setVisibility(View.VISIBLE);
        duration.setBase(connectedAt);
        duration.start();
    }

    void speakerSelected(boolean enabled) {
        if (speaker == null) return;
        speaker.button().setSelected(enabled);
        speaker.button().setBackground(buttonBackground(enabled ? SELECTED : PANEL));
        speaker.button().setContentDescription(enabled ? "Tắt loa ngoài" : "Bật loa ngoài");
    }

    void microphoneMuted(boolean muted) {
        if (mic == null) return;
        mic.button().setSelected(muted);
        mic.button().setBackground(buttonBackground(muted ? SELECTED : PANEL));
        mic.button().setImageResource(muted ? R.drawable.ic_call_mic_off : R.drawable.ic_call_mic);
        mic.label().setText(muted ? "Mic đã tắt" : "Mic");
        mic.button().setContentDescription(muted ? "Bật mic" : "Tắt mic");
    }

    void close() {
        if (duration != null) duration.stop();
        dialog.dismiss();
    }

    View avatar() { return avatarRing.getChildAt(0); }

    void onDismiss(Runnable listener) {
        dialog.setOnDismissListener(ignored -> listener.run());
    }

    private record Control(ImageButton button, TextView label) {}

    private Control control(int icon, String label, int fill, Runnable handler) {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageButton button = new ImageButton(activity);
        button.setImageResource(icon);
        button.setColorFilter(Color.WHITE);
        button.setBackground(buttonBackground(fill));
        button.setContentDescription(label);
        button.setOnClickListener(view -> handler.run());
        int buttonSize = dp(CONTROL_DIAMETER_DP);
        column.addView(button, new LinearLayout.LayoutParams(buttonSize, buttonSize));
        TextView caption = text(label, 16, Color.WHITE);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        column.addView(caption, new LinearLayout.LayoutParams(-1, dp(32)));
        controls.addView(column, new LinearLayout.LayoutParams(0, -2, 1));
        return new Control(button, caption);
    }

    private TextView text(String value, int size, int color) {
        TextView label = new TextView(activity);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setGravity(Gravity.CENTER);
        return label;
    }

    private RippleDrawable buttonBackground(int fill) {
        int radius = CONTROL_DIAMETER_DP / 2;
        return new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), shape(fill, radius), shape(Color.WHITE, radius));
    }

    private GradientDrawable shape(int fill, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private static String initials(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) return "?";
        int count = Math.min(clean.codePointCount(0, clean.length()), 2);
        return clean.substring(0, clean.offsetByCodePoints(0, count)).toUpperCase(Locale.forLanguageTag("vi"));
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}
