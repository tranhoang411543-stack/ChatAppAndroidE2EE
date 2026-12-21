package com.chatapp.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/** Plays verified attachment data on a protected surface. */
final class VideoAttachmentDialog {
    private static final long LOAD_TIMEOUT_MS = 60_000;

    private final UUID messageId;
    private final Dialog dialog;
    private final FrameLayout viewport;
    private final SurfaceView surface;
    private final LinearLayout loading;
    private final TextView loadingStatus;
    private final AttachmentProgress saveProgress;
    private final ImageButton openSavedVideo;
    private final ImageButton playbackButton;
    private final SeekBar timeline;
    private final TextView elapsed;
    private final TextView duration;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread playerThread = new HandlerThread("attachment-video");
    private final Handler playerHandler;
    private final Consumer<String> toast;
    private final Runnable updateTimeline = this::updateTimeline;
    private final Runnable loadingTimeout = () -> fail("Tải video quá lâu. Hãy thử lại.");
    // Only the player thread accesses MediaPlayer, including calls that may wait for a chunk.
    private MediaPlayer player;
    private MediaDataSource source;
    private SurfaceHolder display;
    private File decryptedFile;
    private volatile boolean closed;
    private boolean opening;
    private boolean prepared;
    private boolean playing;
    private boolean seeking;
    private boolean awaitingSeek;
    private boolean completed;
    private int videoWidth;
    private int videoHeight;

    VideoAttachmentDialog(Activity activity, UUID messageId, String conversationName, View avatar,
            Consumer<Runnable> download, Consumer<String> toast) {
        this.messageId = messageId;
        this.toast = toast;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setTitle("Video · " + conversationName);
        dialog.setCanceledOnTouchOutside(false);
        viewport = new FrameLayout(activity);
        viewport.setBackgroundColor(Color.BLACK);

        surface = new SurfaceView(activity);
        surface.setSecure(true);
        viewport.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        playerThread.start();
        playerHandler = new Handler(playerThread.getLooper());
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                display = holder;
                if (opening) withPlayer(media -> media.setDisplay(holder));
                else prepareWhenReady();
            }

            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                display = null;
                if (opening) withPlayer(media -> media.setDisplay(null));
            }
        });
        viewport.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> fitVideoToViewport());

        loading = new LinearLayout(activity);
        loading.setOrientation(LinearLayout.VERTICAL);
        loading.setGravity(Gravity.CENTER);
        ProgressBar progress = new ProgressBar(activity);
        progress.setContentDescription("Đang tải video");
        progress.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
        int loaderSize = dp(activity, 36);
        loading.addView(progress, new LinearLayout.LayoutParams(loaderSize, loaderSize));
        loadingStatus = label(activity, "Đang chuẩn bị video…", 13);
        loadingStatus.setGravity(Gravity.CENTER);
        loadingStatus.setPadding(0, dp(activity, 8), 0, 0);
        loading.addView(loadingStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams loadingBounds = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        loadingBounds.setMargins(dp(activity, 20), 0, dp(activity, 20), 0);
        viewport.addView(loading, loadingBounds);

        playbackButton = MediaViewerHeader.iconButton(activity, android.R.drawable.ic_media_play, "Phát video");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xB3000000);
        playbackButton.setBackground(circle);
        playbackButton.setVisibility(View.GONE);
        playbackButton.setOnClickListener(view -> togglePlayback());
        int playbackSize = dp(activity, 58);
        viewport.addView(playbackButton, new FrameLayout.LayoutParams(playbackSize, playbackSize, Gravity.CENTER));

        LinearLayout header = MediaViewerHeader.create(activity, conversationName, avatar, this::dismiss,
                "Tải xuống video", download);
        openSavedVideo = MediaViewerHeader.iconButton(activity, android.R.drawable.ic_menu_view, "Mở video đã lưu");
        openSavedVideo.setVisibility(View.GONE);
        header.addView(openSavedVideo, new LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 52)));
        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.VERTICAL);
        top.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        saveProgress = new AttachmentProgress(activity, "Đang lưu video");
        saveProgress.setVisibility(View.GONE);
        int progressSize = dp(activity, AttachmentProgress.DIAMETER_DP);
        LinearLayout.LayoutParams progressBounds = new LinearLayout.LayoutParams(progressSize, progressSize);
        progressBounds.gravity = Gravity.END;
        progressBounds.topMargin = dp(activity, 6);
        progressBounds.setMarginEnd(dp(activity, 12));
        top.addView(saveProgress, progressBounds);
        viewport.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout footer = footerBar(activity);
        elapsed = label(activity, formatTime(0), 13);
        duration = label(activity, formatTime(0), 13);
        footer.addView(elapsed);
        timeline = new SeekBar(activity);
        timeline.setContentDescription("Vị trí phát video");
        timeline.setEnabled(false);
        timeline.setProgressTintList(ColorStateList.valueOf(0xFF79D6AD));
        timeline.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        timeline.setProgressBackgroundTintList(ColorStateList.valueOf(0xAAFFFFFF));
        footer.addView(timeline, new LinearLayout.LayoutParams(0, dp(activity, 48), 1));
        footer.addView(duration);
        bindTimeline();

        int sidePadding = dp(activity, 12);
        int bottomPadding = dp(activity, 4);
        viewport.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            header.setPadding(sidePadding / 2 + safe.left, safe.top, sidePadding / 2 + safe.right, 0);
            footer.setPadding(sidePadding + safe.left, 0, sidePadding + safe.right, safe.bottom + bottomPadding);
            return insets;
        });

        dialog.setOnDismissListener(ignored -> release());
        dialog.setContentView(viewport);
        dialog.show();

        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        window.setDecorFitsSystemWindows(false);
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowInsetsController bars = window.getInsetsController();
        if (bars != null) {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.systemBars());
        }
        viewport.requestApplyInsets();
        expectLoadingProgress();
    }

    UUID messageId() {
        return messageId;
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    void play(File file) {
        if (closed || !isShowing() || opening) {
            file.delete();
            return;
        }
        decryptedFile = file;
        prepareWhenReady();
    }

    void play(MediaDataSource data) {
        if (closed || !isShowing() || opening) {
            closeSource(data);
            return;
        }
        source = data;
        prepareWhenReady();
    }

    void setDownloadProgress(int percent) {
        if (closed || opening) return;
        String status = "Đang tải video · " + percent + "%";
        if (!status.contentEquals(loadingStatus.getText())) loadingStatus.setText(status);
        expectLoadingProgress();
    }

    void setSaveProgress(int percent) {
        if (closed) return;
        if (percent >= 0) saveProgress.setPercent(percent);
        saveProgress.setVisibility(percent < 0 ? View.GONE : View.VISIBLE);
    }

    void showSavedVideoAction(Runnable open) {
        if (closed) return;
        openSavedVideo.setOnClickListener(view -> open.run());
        openSavedVideo.setVisibility(View.VISIBLE);
    }

    void dismiss() {
        dialog.dismiss();
        release();
    }

    private void prepareWhenReady() {
        if (closed || opening || display == null || (source == null && decryptedFile == null)) return;
        opening = true;
        loadingStatus.setText("Đang mở video…");
        showBuffering(true);
        SurfaceHolder holder = display;
        MediaDataSource data = source;
        File file = decryptedFile;
        playerHandler.post(() -> {
            if (closed) return;
            try {
                player = new MediaPlayer();
                player.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA).build());
                player.setDisplay(holder);
                bindPlayer(player);
                if (data != null) {
                    player.setDataSource(data);
                } else {
                    try (FileInputStream input = new FileInputStream(file)) {
                        player.setDataSource(input.getFD());
                    }
                }
                if (!closed) player.prepareAsync();
            } catch (IOException | RuntimeException failure) {
                onPlayerFailure();
            }
        });
    }

    private void bindPlayer(MediaPlayer media) {
        media.setOnPreparedListener(ready -> {
            if (closed) return;
            try {
                int length = Math.max(0, ready.getDuration());
                ready.start();
                onMain(() -> {
                    prepared = true;
                    playing = true;
                    timeline.setMax(length);
                    timeline.setEnabled(length > 0);
                    duration.setText(formatTime(length));
                    showBuffering(false);
                    updatePlaybackButton();
                    main.post(updateTimeline);
                });
            } catch (RuntimeException failure) {
                onPlayerFailure();
            }
        });
        media.setOnVideoSizeChangedListener((ready, width, height) -> onMain(() -> {
            videoWidth = width;
            videoHeight = height;
            fitVideoToViewport();
        }));
        media.setOnInfoListener((ready, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START || what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                onMain(() -> {
                    boolean buffering = what == MediaPlayer.MEDIA_INFO_BUFFERING_START;
                    if (prepared && buffering) loadingStatus.setText("Đang tải thêm video…");
                    showBuffering(buffering);
                });
                return true;
            }
            return false;
        });
        media.setOnSeekCompleteListener(ready -> onMain(() -> awaitingSeek = false));
        media.setOnCompletionListener(ready -> onMain(() -> {
            completed = true;
            playing = false;
            showBuffering(false);
            updatePlaybackButton();
            updatePosition(timeline.getMax());
        }));
        media.setOnErrorListener((ready, what, extra) -> {
            onPlayerFailure();
            return true;
        });
    }

    private void showBuffering(boolean buffering) {
        boolean visible = buffering || !prepared;
        loading.setVisibility(visible ? View.VISIBLE : View.GONE);
        playbackButton.setVisibility(visible ? View.GONE : View.VISIBLE);
        if (visible) expectLoadingProgress();
        else main.removeCallbacks(loadingTimeout);
    }

    private void expectLoadingProgress() {
        main.removeCallbacks(loadingTimeout);
        main.postDelayed(loadingTimeout, LOAD_TIMEOUT_MS);
    }

    private void fitVideoToViewport() {
        int width = viewport.getWidth();
        int height = viewport.getHeight();
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        double scale = Math.min((double) width / videoWidth, (double) height / videoHeight);
        width = Math.max(1, (int) Math.round(videoWidth * scale));
        height = Math.max(1, (int) Math.round(videoHeight * scale));
        ViewGroup.LayoutParams bounds = surface.getLayoutParams();
        if (bounds.width != width || bounds.height != height) {
            surface.setLayoutParams(new FrameLayout.LayoutParams(width, height, Gravity.CENTER));
        }
    }

    private void onMain(Runnable operation) {
        main.post(() -> {
            if (!closed) operation.run();
        });
    }

    private void withPlayer(Consumer<MediaPlayer> operation) {
        playerHandler.post(() -> {
            if (closed || player == null) return;
            try {
                operation.accept(player);
            } catch (RuntimeException failure) {
                onPlayerFailure();
            }
        });
    }

    private void onPlayerFailure() {
        onMain(() -> fail("Không thể phát video. Hãy thử lại."));
    }

    private void fail(String message) {
        if (!isShowing()) return;
        dismiss();
        toast.accept(message);
    }

    private void release() {
        if (closed) return;
        closed = true;
        main.removeCallbacksAndMessages(null);
        // Unblock a native read before asking the player thread to release.
        closeSource(source);
        source = null;
        File file = decryptedFile;
        decryptedFile = null;
        playerHandler.post(() -> {
            try {
                if (player != null) player.release();
            } finally {
                if (file != null) file.delete();
                playerThread.quitSafely();
            }
        });
    }

    private static void closeSource(MediaDataSource data) {
        if (data == null) return;
        try {
            data.close();
        } catch (IOException ignored) { }
    }

    private void bindTimeline() {
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) return;
                elapsed.setText(formatTime(progress));
                if (!seeking) seekTo(progress);
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
            }

            @Override public void onStopTrackingTouch(SeekBar bar) {
                seeking = false;
                seekTo(bar.getProgress());
            }
        });
    }

    private void seekTo(int position) {
        awaitingSeek = true;
        completed = false;
        withPlayer(media -> media.seekTo(position, MediaPlayer.SEEK_CLOSEST));
        updatePlaybackButton();
    }

    private void togglePlayback() {
        if (!prepared) return;
        if (playing) {
            withPlayer(MediaPlayer::pause);
        } else {
            if (completed) {
                seekTo(0);
                updatePosition(0);
            }
            withPlayer(MediaPlayer::start);
        }
        playing = !playing;
        updatePlaybackButton();
    }

    private void updatePlaybackButton() {
        playbackButton.setImageResource(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        playbackButton.setContentDescription(playing ? "Tạm dừng video" : completed ? "Phát lại video" : "Tiếp tục phát video");
    }

    private void updateTimeline() {
        withPlayer(media -> {
            int position = media.getCurrentPosition();
            onMain(() -> {
                if (!seeking && !awaitingSeek && !completed) updatePosition(position);
                main.postDelayed(updateTimeline, 250);
            });
        });
    }

    private void updatePosition(int position) {
        timeline.setProgress(position);
        String time = formatTime(position);
        if (!time.contentEquals(elapsed.getText())) elapsed.setText(time);
    }

    private LinearLayout footerBar(Activity activity) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[] {0xE6000000, 0x66000000}));
        viewport.addView(bar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        return bar;
    }

    private static TextView label(Activity activity, String text, float size) {
        TextView label = new TextView(activity);
        label.setText(text);
        label.setTextColor(Color.WHITE);
        label.setTextSize(size);
        return label;
    }

    static String formatTime(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        long hours = seconds / 3600;
        return hours > 0
                ? String.format(Locale.ROOT, "%d:%02d:%02d", hours, (seconds / 60) % 60, seconds % 60)
                : String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
