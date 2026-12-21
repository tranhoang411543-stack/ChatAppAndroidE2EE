package com.chatapp.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.room.Room;

import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.data.local.AttachmentUploadEntity;
import com.chatapp.android.data.local.ChatLocalDatabase;
import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.storage.ForwardAttachmentInstrumentation;
import com.chatapp.android.storage.GalleryMediaInstrumentation;
import com.chatapp.android.storage.VerifiedVideoSource;
import com.chatapp.android.storage.VideoCacheInstrumentation;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

public final class ChatMediaInstrumentation {
    private ChatMediaInstrumentation() { }

    public static void verifyProgressiveVideo(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        File fixture = File.createTempFile("chat-progressive-", ".mp4", context.getCacheDir());
        byte[] key = MessageCrypto.newConversationKey();
        AttachmentCrypto.PreparedAttachment encrypted = null;
        try {
            makeLongVideo(fixture);
            int chunkSize = AttachmentCrypto.PLAINTEXT_CHUNK_BYTES;
            try (RandomAccessFile file = new RandomAccessFile(fixture, "rw")) {
                // Valid MP4 padding makes the fixture several chunks without a large test asset.
                int padding = 7 * chunkSize;
                file.seek(file.length());
                file.writeInt(padding + 8);
                file.writeBytes("free");
                file.setLength(file.getFilePointer() + padding);
            }
            UUID conversation = UUID.randomUUID(), keyId = UUID.randomUUID(), device = UUID.randomUUID();
            UUID attachment = UUID.randomUUID();
            int count = Math.toIntExact((fixture.length() + chunkSize - 1) / chunkSize);
            encrypted = AttachmentCrypto.encryptChunked(context, Uri.fromFile(fixture),
                    "fixture.mp4", "video/mp4", conversation, keyId, device, attachment,
                    MessageCrypto.newNonces(count)::get, key);
            List<String> hashes = new ArrayList<>(count);
            List<byte[]> chunks = new ArrayList<>(count);
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            for (int index = 0; index < count; index++) {
                byte[] chunk = encrypted.readChunk(index);
                chunks.add(chunk);
                hashes.add(Base64Url.encode(sha256.digest(chunk)));
            }
            Models.AttachmentReference reference = new Models.AttachmentReference(attachment, keyId, device,
                    "fixture.mp4", encrypted.mimeType(), encrypted.originalSize(),
                    encrypted.chunkCount(), encrypted.ciphertextSha256(), hashes);
            VideoCacheInstrumentation.verify(context, fixture, conversation, reference, key, chunks);
            ForwardAttachmentInstrumentation.verify(context, fixture, conversation, reference, key, chunks);
            GalleryMediaInstrumentation.verify(context, fixture);
            try (VerifiedVideoSource source = new VerifiedVideoSource(conversation, reference, key.clone(),
                    index -> readFixtureChunk(chunks, index, false, null));
                 RandomAccessFile original = new RandomAccessFile(fixture, "r")) {
                byte[] expected = new byte[40];
                byte[] decoded = new byte[40];
                original.seek(chunkSize - 16);
                original.readFully(expected);
                require(source.readAt(chunkSize - 16, decoded, 0, decoded.length) == decoded.length
                                && Arrays.equals(expected, decoded),
                        "A read spanning chunk boundaries did not reproduce the original bytes.");
                require(source.readAt(fixture.length() - 10, decoded, 0, decoded.length) == 10
                                && source.readAt(fixture.length(), decoded, 0, decoded.length) == -1,
                        "The progressive source did not respect the final chunk and EOF.");
            }
            try (VerifiedVideoSource source = new VerifiedVideoSource(conversation, reference, key.clone(),
                    index -> readFixtureChunk(chunks, index, true, null))) {
                try {
                    source.readAt(0, new byte[32], 0, 32);
                    throw new AssertionError("Corrupted ciphertext was passed to the player.");
                } catch (IOException expected) {
                    require("Attachment chunk verification failed.".equals(expected.getMessage()),
                            "The source did not reject the corrupted chunk at digest verification.");
                }
            }

            Set<Integer> requested = ConcurrentHashMap.newKeySet();
            Handler main = new Handler(Looper.getMainLooper());
            try (VerifiedVideoSource thumbnail = new VerifiedVideoSource(conversation, reference, key.clone(), index -> {
                requested.add(index);
                return readFixtureChunk(chunks, index, false, main);
            }); MediaMetadataRetriever retriever = new MediaMetadataRetriever()) {
                retriever.setDataSource(thumbnail);
                Bitmap frame = retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160);
                require(frame != null && requested.size() < count, "The thumbnail required the full video.");
                frame.recycle();
            }
            requested.clear();
            try (VerifiedVideoSource playback = new VerifiedVideoSource(conversation, reference, key.clone(), index -> {
                requested.add(index);
                return readFixtureChunk(chunks, index, false, main);
            })) {
                verifyStreamingPlayback(test, playback, requested, count);
            }
            verifyPickerAndPlayback(test, fixture);
        } finally {
            if (encrypted != null) encrypted.discardCiphertext();
            Arrays.fill(key, (byte) 0);
            fixture.delete();
        }
    }

    private static CompletableFuture<byte[]> readFixtureChunk(List<byte[]> chunks, int index,
            boolean damage, Handler deliverOn) {
        byte[] ciphertext = damage ? chunks.get(index).clone() : chunks.get(index);
        if (damage) ciphertext[ciphertext.length - 1] ^= 1;
        if (deliverOn == null) return CompletableFuture.completedFuture(ciphertext);
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        deliverOn.post(() -> result.complete(ciphertext));
        return result;
    }

    private static void verifyStreamingPlayback(Instrumentation test, VerifiedVideoSource source, Set<Integer> requested,
            int chunkCount) throws Exception {
        Activity activity = test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        AtomicReference<VideoAttachmentDialog> viewer = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> {
                VideoAttachmentDialog dialog = new VideoAttachmentDialog(activity, UUID.randomUUID(),
                        "Chat thử", new View(activity), Runnable::run, failure::set);
                viewer.set(dialog);
                dialog.play(source);
            });
            SeekBar timeline = (SeekBar) field(VideoAttachmentDialog.class, "timeline").get(viewer.get());
            require(awaitUi(test, () -> timeline.isEnabled() && timeline.getProgress() > 200 || failure.get() != null),
                    "The streamed video did not start.");
            require(failure.get() == null, "The streamed video failed. " + failure.get());
            require(!requested.isEmpty() && requested.size() < chunkCount,
                    "Playback began only after requesting the full attachment.");
            test.runOnMainSync(() -> {
                require(timeline.getMax() > 60_000, "The fixture video is shorter than one minute.");
                timeline.setKeyProgressIncrement(50_000);
                timeline.onKeyDown(android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_RIGHT));
            });
            Field awaitingSeek = field(VideoAttachmentDialog.class, "awaitingSeek");
            require(awaitUi(test, () -> {
                try {
                    return !awaitingSeek.getBoolean(viewer.get()) && timeline.getProgress() > 50_000;
                } catch (IllegalAccessException failureToInspect) {
                    throw new AssertionError(failureToInspect);
                }
            }), "Seeking did not reach the requested position.");
        } finally {
            test.runOnMainSync(() -> {
                if (viewer.get() != null) viewer.get().dismiss();
                activity.finish();
            });
        }
    }

    private static void makeLongVideo(File file) throws IOException {
        int width = 96;
        int height = 64;
        int frameCount = 128;
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 80_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 2);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaMuxer muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            byte[] frame = new byte[width * height * 3 / 2];
            Arrays.fill(frame, width * height, frame.length, (byte) 128);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int submitted = 0;
            int track = -1;
            boolean finished = false;
            long deadline = SystemClock.elapsedRealtime() + 30_000;
            while (!finished && SystemClock.elapsedRealtime() < deadline) {
                if (submitted <= frameCount) {
                    int input = encoder.dequeueInputBuffer(10_000);
                    if (input >= 0) {
                        if (submitted == frameCount) {
                            encoder.queueInputBuffer(input, 0, 0, submitted * 500_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        } else {
                            Arrays.fill(frame, 0, width * height, (byte) (submitted + 48));
                            ByteBuffer buffer = encoder.getInputBuffer(input);
                            buffer.clear();
                            buffer.put(frame);
                            encoder.queueInputBuffer(input, 0, frame.length, submitted * 500_000L, 0);
                        }
                        submitted++;
                    }
                }
                int output = encoder.dequeueOutputBuffer(info, 10_000);
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                } else if (output >= 0) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(output), info);
                    }
                    finished = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(output, false);
                }
            }
            require(finished, "The synthetic clip did not encode in time.");
            muxer.stop();
        } finally {
            encoder.release();
            muxer.release();
        }
    }

    private static boolean awaitUi(Instrumentation test, BooleanSupplier condition) {
        AtomicBoolean ready = new AtomicBoolean();
        long deadline = SystemClock.elapsedRealtime() + 12_000;
        while (!ready.get() && SystemClock.elapsedRealtime() < deadline) {
            test.runOnMainSync(() -> ready.set(condition.getAsBoolean()));
            if (!ready.get()) SystemClock.sleep(50);
        }
        return ready.get();
    }

    public static void verifyChunkedUpload(Instrumentation test) throws Exception {
        Context context = test.getTargetContext();
        int chunkBytes = AttachmentCrypto.MAX_CIPHERTEXT_CHUNK_BYTES - MessageCrypto.GCM_NONCE_BYTES - 16;
        long length = 101L * chunkBytes + 17;
        File video = File.createTempFile("chat-video-stream-", ".mp4", context.getCacheDir());
        UUID conversation = UUID.randomUUID(), keyId = UUID.randomUUID(), device = UUID.randomUUID();
        UUID attachment = UUID.randomUUID();
        byte[] key = MessageCrypto.newConversationKey();
        try (RandomAccessFile fixture = new RandomAccessFile(video, "rw")) {
            fixture.setLength(length);
            fixture.seek(length - 1);
            fixture.write(42);
            List<String> nonces = MessageCrypto.newNonces(102);
            AttachmentCrypto.PreparedAttachment prepared = AttachmentCrypto.encryptChunked(context, Uri.fromFile(video),
                    "fixture.mp4", "video/mp4", conversation, keyId, device, attachment, nonces::get, key);
            try {
                require(prepared.originalSize() == length && prepared.chunkCount() == 102,
                        "The video could not cross the previous 100-chunk boundary.");
                fixture.seek(0);
                for (int index = 0; index < prepared.chunkCount(); index++) {
                    byte[] plaintext = AttachmentCrypto.decryptChunk(key, conversation, keyId, device,
                            attachment, index, prepared.readChunk(index));
                    byte[] original = new byte[plaintext.length];
                    fixture.readFully(original);
                    require(Arrays.equals(original, plaintext), "Decoded video bytes differ at chunk " + index);
                }
                require(fixture.read() == -1, "The last part of the original video was omitted.");
            } finally {
                prepared.discardCiphertext();
            }
        } finally {
            Arrays.fill(key, (byte) 0);
            video.delete();
        }
        verifyInterruptedUpload(test);
    }

    private static void verifyInterruptedUpload(Instrumentation test) throws Exception {
        AttachmentUploadEntity row = new AttachmentUploadEntity();
        row.accountId = UUID.randomUUID().toString();
        row.conversationId = UUID.randomUUID().toString();
        row.senderDeviceId = UUID.randomUUID().toString();
        row.clientMessageId = UUID.randomUUID().toString();
        row.attachmentId = UUID.randomUUID().toString();
        row.createdAt = Instant.now().toString();
        Context context = test.getTargetContext();
        String databaseName = "attachment-upload-test-" + UUID.randomUUID();
        try {
            ChatLocalDatabase before = Room.databaseBuilder(context, ChatLocalDatabase.class, databaseName).build();
            try {
                before.attachmentUploadDao().insert(row);
            } finally {
                before.close();
            }
            ChatLocalDatabase after = Room.databaseBuilder(context, ChatLocalDatabase.class, databaseName).build();
            try {
                require(countPending(after) == 1, "An interrupted upload was lost after reopening the database.");
                Models.WireMessage ack = new Models.WireMessage(UUID.randomUUID(), UUID.fromString(row.clientMessageId),
                        UUID.fromString(row.senderDeviceId), UUID.fromString(row.accountId), 1, UUID.randomUUID(), "ATTACHMENT",
                        "fixture", "ciphertext", row.createdAt, List.of(UUID.randomUUID()), null, null);
                new ChatLocalStore(after).acknowledgeOutboxMessage(row.accountId, row.conversationId, row.clientMessageId, ack);
                require(countPending(after) == 0, "The local upload was left behind after a server acknowledgement.");
            } finally {
                after.close();
            }
        } finally {
            context.deleteDatabase(databaseName);
        }

        Activity activity = test.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                Class<?> messageType = Class.forName(MainActivity.class.getName() + "$DecryptedMessage");
                Method bubble = MainActivity.class.getDeclaredMethod("messageBubble", messageType);
                bubble.setAccessible(true);
                Method visibleMessages = MainActivity.class.getDeclaredMethod("visibleConversationMessages");
                visibleMessages.setAccessible(true);
                field(MainActivity.class, "conversationAttachmentUploads").set(activity, List.of(row));
                require(((List<?>) visibleMessages.invoke(activity)).isEmpty(),
                        "An upload left over from a previous launch appeared in the conversation.");
                Class<?> stateType = Class.forName(MainActivity.class.getName() + "$AttachmentUploadUi");
                Constructor<?> stateConstructor = stateType.getDeclaredConstructor();
                stateConstructor.setAccessible(true);
                Object state = stateConstructor.newInstance();
                field(stateType, "percent").setInt(state, 42);
                field(stateType, "video").setBoolean(state, true);
                @SuppressWarnings("unchecked")
                Map<String, Object> active = (Map<String, Object>) field(MainActivity.class, "activeAttachmentUploads").get(activity);
                active.put(row.clientMessageId, state);
                List<?> sending = (List<?>) visibleMessages.invoke(activity);
                require(sending.size() == 1, "The in-progress upload is missing from the timeline.");
                require(findControl((View) bubble.invoke(activity, sending.get(0)), "Đang gửi 42%") instanceof AttachmentProgress,
                        "The sending video is missing its circular percentage.");
                active.remove(row.clientMessageId);
                require(((List<?>) visibleMessages.invoke(activity)).isEmpty(),
                        "The interrupted upload left a bubble in the conversation.");
            } catch (Throwable error) {
                failure.set(error);
            } finally {
                activity.finish();
            }
        });
        if (failure.get() != null) throw new AssertionError("Attachment upload UI regression.", failure.get());
    }

    private static int countPending(ChatLocalDatabase database) {
        try (android.database.Cursor cursor = database.query("SELECT COUNT(*) FROM attachment_uploads", null)) {
            return cursor.moveToFirst() ? cursor.getInt(0) : -1;
        }
    }

    public static void verify(Instrumentation test, String videoFixture) throws Exception {
        if (videoFixture == null) throw new IllegalArgumentException("Provide a synthetic MP4 as videoFixture.");
        byte[] video = Base64.decode(videoFixture, Base64.DEFAULT);
        int padding = AttachmentCrypto.MAX_CIPHERTEXT_CHUNK_BYTES;
        // A free atom keeps the MP4 playable and forces two attachment chunks.
        byte[] expected = ByteBuffer.allocate(video.length + padding + 8)
                .put(video).putInt(padding + 8).put(new byte[] {'f', 'r', 'e', 'e'}).array();
        File decoded = File.createTempFile("chat-media-", ".preview", test.getTargetContext().getCacheDir());
        try {
            verifyVideoChunks(test.getTargetContext(), expected, decoded);
            verifyPickerAndPlayback(test, decoded);
        } finally {
            decoded.delete();
        }
    }

    private static void verifyVideoChunks(Context context, byte[] expected, File decoded) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "chatapp-video-check-" + UUID.randomUUID() + ".mp4");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri video = context.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        require(video != null, "Could not create the test video in MediaStore.");
        byte[] key = MessageCrypto.newConversationKey();
        AttachmentCrypto.PreparedAttachment encrypted = null;
        try {
            try (OutputStream out = context.getContentResolver().openOutputStream(video)) {
                require(out != null, "Could not write the test video.");
                out.write(expected);
            }
            UUID conversation = UUID.randomUUID(), keyId = UUID.randomUUID();
            UUID device = UUID.randomUUID(), attachment = UUID.randomUUID();
            encrypted = AttachmentCrypto.encrypt(context, video, conversation, keyId, device, attachment,
                    MessageCrypto.newNonces(AttachmentCrypto.LEGACY_CHUNK_COUNT + 1), key);
            require("video/mp4".equals(encrypted.mimeType()) && encrypted.chunkCount() == 2,
                    "The attachment lost its media type or failed to split into chunks.");
            try (FileOutputStream out = new FileOutputStream(decoded)) {
                for (int index = 0; index < encrypted.chunkCount(); index++) {
                    out.write(AttachmentCrypto.decryptChunk(key, conversation, keyId, device,
                            attachment, index, encrypted.readChunk(index)));
                }
            }
            require(Arrays.equals(expected, Files.readAllBytes(decoded.toPath())), "Decoded video bytes do not match.");
        } finally {
            if (encrypted != null) encrypted.discardCiphertext();
            Arrays.fill(key, (byte) 0);
            context.getContentResolver().delete(video, null, null);
        }
    }

    private static void verifyPickerAndPlayback(Instrumentation test, File decoded) throws Exception {
        Method thumbnailDecoder = MainActivity.class.getDeclaredMethod("decodeVideoThumbnail", File.class);
        thumbnailDecoder.setAccessible(true);
        Object thumbnail = thumbnailDecoder.invoke(null, decoded);
        require(thumbnail != null, "No thumbnail could be decoded from the verified video.");
        Bitmap frame = (Bitmap) field(thumbnail.getClass(), "bitmap").get(thumbnail);
        require(frame.getWidth() > 0 && frame.getWidth() <= 640 && frame.getHeight() <= 640,
                "Video thumbnail was not scaled to the preview bounds.");
        require(field(thumbnail.getClass(), "durationMs").getLong(thumbnail) > 0, "Video duration is missing.");
        frame.recycle();

        Activity activity = test.startActivitySync(new Intent(test.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        AtomicReference<Intent> pickerRequest = new AtomicReference<>();
        AtomicReference<Intent> savedPickerRequest = new AtomicReference<>();
        Instrumentation.ActivityMonitor picker = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (MediaStore.ACTION_PICK_IMAGES.equals(intent.getAction())) {
                    pickerRequest.set(intent);
                } else if (Intent.ACTION_OPEN_DOCUMENT.equals(intent.getAction())) {
                    savedPickerRequest.set(intent);
                } else {
                    return null;
                }
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        test.addMonitor(picker);
        AtomicReference<VideoAttachmentDialog> preview = new AtomicReference<>();
        AtomicReference<String> playbackError = new AtomicReference<>();
        AtomicReference<Throwable> setupError = new AtomicReference<>();
        AtomicBoolean downloadRequested = new AtomicBoolean();
        try {
            test.runOnMainSync(() -> {
                try {
                    Method gallery = MainActivity.class.getDeclaredMethod("openChatGallery");
                    gallery.setAccessible(true);
                    Field account = field(MainActivity.class, "session");
                    Field selected = field(MainActivity.class, "selectedConversation");
                    Object previousAccount = account.get(activity);
                    Object previousSelection = selected.get(activity);
                    UUID user = UUID.randomUUID(), device = UUID.randomUUID();
                    account.set(activity, new Session(user, device, "", Instant.MAX, "", Instant.MAX));
                    selected.set(activity, new Models.Conversation(UUID.randomUUID(), "DIRECT", "Chat thử",
                            user, null, "ACTIVE", true, false, List.of(user), Map.of(), null));
                    try {
                        gallery.invoke(activity);
                        Method savedMedia = MainActivity.class.getDeclaredMethod("openSavedChatMedia");
                        savedMedia.setAccessible(true);
                        savedMedia.invoke(activity);
                    } finally {
                        account.set(activity, previousAccount);
                        selected.set(activity, previousSelection);
                    }
                    VideoAttachmentDialog dialog = new VideoAttachmentDialog(activity, UUID.randomUUID(),
                            "Chat thử", new View(activity), finished -> {
                                downloadRequested.set(true);
                                finished.run();
                            }, playbackError::set);
                    preview.set(dialog);
                    dialog.setDownloadProgress(47);
                } catch (Throwable failure) {
                    setupError.set(failure);
                }
            });
            if (setupError.get() != null) throw new AssertionError("Could not open chat media.", setupError.get());
            Intent request = pickerRequest.get();
            require(request != null, "Chat did not launch Android Photo Picker.");
            require(request.getType() == null, "Photo Picker must show both images and videos.");
            Intent savedRequest = savedPickerRequest.get();
            require(savedRequest != null && picker.getHits() == 2, "Chat did not open the saved-media folder.");
            Uri folder = savedRequest.getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI);
            require(folder != null && "com.android.externalstorage.documents".equals(folder.getAuthority())
                            && "primary:Pictures".equals(DocumentsContract.getDocumentId(folder)),
                    "The saved-media shortcut did not open Pictures.");
            require(Arrays.equals(new String[] {"image/*", "video/*"},
                            savedRequest.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)),
                    "The saved-media shortcut must show both images and videos.");
            VideoAttachmentDialog viewer = preview.get();
            ImageButton playback = (ImageButton) field(VideoAttachmentDialog.class, "playbackButton").get(viewer);
            SeekBar timeline = (SeekBar) field(VideoAttachmentDialog.class, "timeline").get(viewer);
            ViewGroup root = (ViewGroup) field(VideoAttachmentDialog.class, "viewport").get(viewer);
            TextView progress = (TextView) field(VideoAttachmentDialog.class, "loadingStatus").get(viewer);
            AttachmentProgress saveProgress = (AttachmentProgress) field(VideoAttachmentDialog.class, "saveProgress").get(viewer);
            require(awaitUi(test, () -> progress.isShown() && progress.getLayout() != null),
                    "Video download progress did not appear.");
            test.runOnMainSync(() -> {
                String status = "Đang tải video · 47%";
                require(status.contentEquals(progress.getText())
                                && progress.getWidth() >= progress.getPaint().measureText(status)
                                && progress.getLayout().getEllipsisCount(0) == 0,
                        "The video download progress was clipped or missing its percentage.");
                viewer.play(decoded);
            });
            require(awaitUi(test, () -> ("Tạm dừng video".contentEquals(playback.getContentDescription())
                            && timeline.getMax() > 0) || playbackError.get() != null) && playbackError.get() == null,
                    "The private video did not play. " + playbackError.get());
            long expectedDuration = field(thumbnail.getClass(), "durationMs").getLong(thumbnail);
            test.runOnMainSync(() -> {
                require(root.getHeight() >= activity.getResources().getDisplayMetrics().heightPixels * 0.9f,
                        "Video viewer did not fill the screen.");
                require(timeline.isEnabled() && Math.abs(timeline.getMax() - expectedDuration) <= 1,
                        "The timeline did not track the video duration.");
                playback.performClick();
                require("Tiếp tục phát video".contentEquals(playback.getContentDescription()),
                        "The center control did not pause playback.");
                playback.performClick();
                View download = findControl(root, "Tải xuống video");
                require(download != null && download.performClick() && downloadRequested.get(),
                        "The header did not expose the download action.");
                viewer.setSaveProgress(36);
                require(saveProgress.isShown() && "Đang lưu video 36%".contentEquals(saveProgress.getContentDescription()),
                        "Saving did not show circular progress separately from playback.");
                viewer.setSaveProgress(-1);
                require(saveProgress.getVisibility() == View.GONE, "Completed save progress remained visible.");
                View openSaved = findControl(root, "Mở video đã lưu");
                require(openSaved != null && !openSaved.isShown(), "An unpublished video could be opened.");
                AtomicBoolean savedOpened = new AtomicBoolean();
                viewer.showSavedVideoAction(() -> savedOpened.set(true));
                require(openSaved.isShown() && openSaved.performClick() && savedOpened.get(),
                        "The video viewer did not expose the saved copy.");
            });
            require(awaitUi(test, () -> "Tạm dừng video".contentEquals(playback.getContentDescription())),
                    "The center control did not resume playback.");
            test.runOnMainSync(() -> {
                View back = findControl(root, "Quay lại cuộc trò chuyện");
                require(back != null && back.performClick(), "The header did not expose the back action.");
            });
        } finally {
            test.removeMonitor(picker);
            test.runOnMainSync(() -> {
                if (preview.get() != null) preview.get().dismiss();
                activity.finish();
            });
            test.waitForIdleSync();
        }
        long cleanupDeadline = SystemClock.elapsedRealtime() + 5_000;
        while (decoded.exists() && SystemClock.elapsedRealtime() < cleanupDeadline) SystemClock.sleep(25);
        require(!decoded.exists(), "Closing the player left the temporary plaintext video behind.");
    }

    private static View findControl(View view, String description) {
        if (description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) {
            return view;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = findControl(group.getChildAt(i), description);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void require(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }
}
