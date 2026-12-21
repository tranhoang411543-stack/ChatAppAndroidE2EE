package com.chatapp.android.test;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.DataSetObserver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.room.Room;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.chatapp.android.MainActivity;
import com.chatapp.android.data.MessageReactionClient;
import com.chatapp.android.data.local.ChatLocalDatabase;
import com.chatapp.android.data.local.ChatLocalStore;
import com.chatapp.android.data.local.ConversationEntity;
import com.chatapp.android.data.local.ConversationSyncStateEntity;
import com.chatapp.android.data.local.MessageEntity;
import com.chatapp.android.model.MessageContext;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;
import com.chatapp.android.storage.AttachmentDownloader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

final class MessageRecallInstrumentation {
    private static final String RECALLED = "Tin nhắn đã được thu hồi";
    private static final String SENT_AT = "2026-01-05T09:00:00Z";
    private static final String RECALLED_AT = "2026-01-05T09:30:00Z";
    private static final String SENT_TIME = DateTimeFormatter.ofPattern("HH:mm")
            .withZone(ZoneId.systemDefault()).format(Instant.parse(SENT_AT));

    private MessageRecallInstrumentation() {}

    static void verify(Instrumentation instrumentation) throws Exception {
        verifyStorage(instrumentation.getTargetContext());
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(new Intent(
                instrumentation.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        try {
            runOnMain(instrumentation, () -> verifyViewerDownloadControl(activity));
            runOnMain(instrumentation, () -> verifyMessageActions(activity));
            verifyForwardPicker(instrumentation, activity);
            verifyTimelineNavigation(instrumentation, activity);
            verifyForwardedPhotoKeepsScrollPosition(instrumentation, activity);
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    @FunctionalInterface
    private interface UiCheck {
        void run() throws Exception;
    }

    private static void runOnMain(Instrumentation instrumentation, UiCheck check) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                check.run();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) throw new AssertionError("Message action regression.", failure.get());
    }

    private static void verifyViewerDownloadControl(MainActivity activity) throws Exception {
        Method create = Class.forName("com.chatapp.android.MediaViewerHeader").getDeclaredMethod("create",
                android.app.Activity.class, String.class, View.class, Runnable.class, String.class, Consumer.class);
        create.setAccessible(true);
        AtomicReference<Runnable> finished = new AtomicReference<>();
        Consumer<Runnable> download = finished::set;
        ViewGroup header = (ViewGroup) create.invoke(null, activity, "Hội thoại thử", new View(activity),
                (Runnable) () -> { }, "Tải xuống video", download);
        View button = header.getChildAt(3);
        require(button.performClick() && !button.isEnabled() && finished.get() != null,
                "The shared media header did not request the download or mark it in progress.");
        finished.get().run();
        require(button.isEnabled(), "The shared media header did not re-enable its download button.");
    }

    @SuppressWarnings("unchecked")
    private static void verifyTimelineNavigation(Instrumentation instrumentation, MainActivity activity) throws Exception {
        UUID sender = UUID.randomUUID(), device = UUID.randomUUID();
        Models.WireMessage target = wire(sender, device, 11);
        Models.WireMessage original = wire(sender, device, 1);
        String repeatedText = "Nội dung giống nhau";
        String senderName = "Người gửi";
        MessageContext linkedReply = MessageContext.reply(senderName, repeatedText,
                new MessageContext.ReplyTarget(original.id, original.sequenceNumber));
        MessageContext legacyReply = MessageContext.reply(senderName, "Tin nhắn 4");
        MessageContext ambiguousReply = MessageContext.reply(senderName, repeatedText);
        Class<?> decrypted = Class.forName("com.chatapp.android.MainActivity$DecryptedMessage");
        Constructor<?> message = decrypted.getDeclaredConstructor(Models.WireMessage.class, String.class);
        message.setAccessible(true);
        Constructor<?> replyMessage = decrypted.getDeclaredConstructor(Models.WireMessage.class, String.class,
                boolean.class, String.class, boolean.class, MessageContext.class);
        replyMessage.setAccessible(true);
        List<Object> fixtures = new ArrayList<>();
        for (int sequence = 1; sequence <= 24; sequence++) {
            Models.WireMessage wire = sequence == target.sequenceNumber ? target : wire(sender, device, sequence);
            switch (sequence) {
                case 1 -> fixtures.add(message.newInstance(original, repeatedText));
                case 5 -> fixtures.add(message.newInstance(wire, repeatedText));
                case 16 -> fixtures.add(replyMessage.newInstance(wire, "Phản hồi có liên kết", false, null, false, linkedReply));
                case 19 -> fixtures.add(replyMessage.newInstance(wire, "Phản hồi cũ", false, null, false, legacyReply));
                case 22 -> fixtures.add(replyMessage.newInstance(wire, "Phản hồi cũ trùng nội dung", false, null, false, ambiguousReply));
                default -> fixtures.add(message.newInstance(wire, "Tin nhắn " + sequence));
            }
        }
        Constructor<?> adapter = Class.forName("com.chatapp.android.MainActivity$ConversationTimelineAdapter")
                .getDeclaredConstructor(MainActivity.class);
        adapter.setAccessible(true);
        Method render = MainActivity.class.getDeclaredMethod("renderConversationTimeline");
        render.setAccessible(true);
        Method merge = MainActivity.class.getDeclaredMethod("mergeMessageReactions", List.class);
        merge.setAccessible(true);
        AtomicReference<ListView> timeline = new AtomicReference<>();
        AtomicInteger topBeforeReaction = new AtomicInteger();
        int anchorPosition = 10;
        float density = activity.getResources().getDisplayMetrics().density;
        runOnMain(instrumentation, () -> {
            ListView list = new ListView(activity);
            list.setPadding(0, Math.round(8 * density), 0, Math.round(12 * density));
            list.setDivider(null);
            list.setSelector(android.R.color.transparent);
            list.setClipToPadding(false);
            BaseAdapter timelineAdapter = (BaseAdapter) adapter.newInstance(activity);
            list.setAdapter(timelineAdapter);
            FrameLayout root = (FrameLayout) field("root").get(activity);
            root.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(280 * density)));
            timeline.set(list);
            field("conversationTimelineView").set(activity, list);
            field("conversationTimelineAdapter").set(activity, timelineAdapter);
            field("selectedConversation").set(activity, new Models.Conversation(UUID.randomUUID(), "DIRECT", senderName,
                    sender, target.keyId, "ACTIVE", true, false, List.of(sender), Map.of(sender, senderName), target));
            List<Object> messages = (List<Object>) field("conversationMessages").get(activity);
            messages.clear();
            messages.addAll(fixtures);
            field("conversationInitialScrollPending").setBoolean(activity, false);
            field("lastRenderedLastSequence").setLong(activity, fixtures.size());
            render.invoke(activity);
            list.setSelectionFromTop(anchorPosition, -Math.round(18 * density));
        });

        instrumentation.waitForIdleSync();
        runOnMain(instrumentation, () -> {
            ListView list = timeline.get();
            list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
            require(list.getFirstVisiblePosition() == anchorPosition && list.getChildCount() > 1,
                    "The test did not start with a partially visible message in the middle of the conversation.");
            topBeforeReaction.set(list.getChildAt(0).getTop());
            merge.invoke(activity, List.of(reaction(target.id, sender, 1, 2)));
        });

        instrumentation.waitForIdleSync();
        runOnMain(instrumentation, () -> {
            ListView list = timeline.get();
            list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
            require(list.getFirstVisiblePosition() == anchorPosition, "Updating a reaction changed the first visible message.");
            int offset = list.getChildAt(0).getTop() - topBeforeReaction.get();
            require(offset == 0, "Updating a reaction moved the visible messages by " + offset + " pixels.");
            require(findText(list.getChildAt(1), "👍  1") != null, "The reaction badge was not refreshed in the visible row.");
        });

        verifyReplyJump(instrumentation, activity, timeline.get(), 16, repeatedText, 1);
        verifyReplyJump(instrumentation, activity, timeline.get(), 19, legacyReply.quote().excerpt(), 4);
        verifyReplyJump(instrumentation, activity, timeline.get(), 22, repeatedText, 0);
    }

    @SuppressWarnings("unchecked")
    private static void verifyForwardedPhotoKeepsScrollPosition(Instrumentation instrumentation, MainActivity activity) throws Exception {
        UUID sender = UUID.randomUUID(), device = UUID.randomUUID(), reader = UUID.randomUUID();
        UUID attachmentId = UUID.randomUUID(), keyId = UUID.randomUUID(), groupId = UUID.randomUUID();
        Session owner = new Session(reader, UUID.randomUUID(), "", Instant.MAX, "", Instant.MAX);
        Models.WireMessage photo = new Models.WireMessage(UUID.randomUUID(), UUID.randomUUID(), device, sender, 24,
                keyId, "ATTACHMENT", "fixture-nonce", "fixture-ciphertext", SENT_AT, List.of(attachmentId), null, null);
        String digest = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        Models.AttachmentReference attachment = new Models.AttachmentReference(attachmentId, keyId, device,
                "anh-chuyen-tiep.png", "image/png", 128, 1, digest);
        JSONObject file = new JSONObject().put("attachmentId", attachmentId.toString()).put("name", attachment.name())
                .put("mimeType", attachment.mimeType()).put("originalSize", attachment.originalSize())
                .put("chunkCount", attachment.chunkCount()).put("ciphertextSha256", digest);
        String plaintext = new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(file)).toString();
        Class<?> decrypted = Class.forName("com.chatapp.android.MainActivity$DecryptedMessage");
        Constructor<?> text = decrypted.getDeclaredConstructor(Models.WireMessage.class, String.class);
        text.setAccessible(true);
        Constructor<?> forwarded = decrypted.getDeclaredConstructor(Models.WireMessage.class, String.class,
                boolean.class, String.class, boolean.class, MessageContext.class);
        forwarded.setAccessible(true);
        Method render = MainActivity.class.getDeclaredMethod("renderConversationTimeline");
        render.setAccessible(true);
        Class<?> preview = Class.forName("com.chatapp.android.MainActivity$AttachmentPreview");
        Constructor<?> thumbnail = preview.getDeclaredConstructor(Bitmap.class, long.class);
        thumbnail.setAccessible(true);
        Method finish = MainActivity.class.getDeclaredMethod("finishAttachmentPreview", UUID.class, Session.class,
                Models.WireMessage.class, Models.AttachmentReference.class, preview, AttachmentDownloader.FailureReason.class);
        finish.setAccessible(true);

        ListView list = (ListView) field("conversationTimelineView").get(activity);
        BaseAdapter adapter = (BaseAdapter) field("conversationTimelineAdapter").get(activity);
        Object originalSession = field("session").get(activity);
        boolean originalNetwork = field("networkAvailable").getBoolean(activity);
        AtomicInteger refreshes = new AtomicInteger();
        DataSetObserver observer = new DataSetObserver() {
            @Override public void onChanged() { refreshes.incrementAndGet(); }
        };
        AtomicInteger firstVisible = new AtomicInteger();
        AtomicInteger topOffset = new AtomicInteger();
        String previewTag = "image-preview:" + photo.id;
        Bitmap bitmap = Bitmap.createBitmap(180, 720, Bitmap.Config.ARGB_8888);
        try {
            runOnMain(instrumentation, () -> {
                field("session").set(activity, owner);
                field("networkAvailable").setBoolean(activity, false);
                field("selectedConversation").set(activity, new Models.Conversation(groupId, "GROUP", "Nhóm Mới",
                        reader, keyId, "ACTIVE", true, false, List.of(reader, sender), Map.of(sender, "Người gửi"), photo));
                List<Object> messages = (List<Object>) field("conversationMessages").get(activity);
                messages.clear();
                for (int sequence = 1; sequence < photo.sequenceNumber; sequence++) {
                    messages.add(text.newInstance(wire(sender, device, sequence), "Tin nhắn " + sequence));
                }
                messages.add(forwarded.newInstance(photo, plaintext, false, null, false, new MessageContext(null, true)));
                field("conversationInitialScrollPending").setBoolean(activity, false);
                render.invoke(activity);
            });
            instrumentation.waitForIdleSync();
            runOnMain(instrumentation, () -> list.setSelection(list.getCount() - 1));
            instrumentation.waitForIdleSync();
            runOnMain(instrumentation, () -> {
                View before = list.findViewWithTag(previewTag);
                require(list.getFirstVisiblePosition() > 0 && before != null,
                        "The forwarded photo was not visible at the end of the group.");
                require(findText(list, "Đã chuyển tiếp") == null, "The forwarded photo showed a forwarding label.");
                firstVisible.set(list.getFirstVisiblePosition());
                topOffset.set(list.getChildAt(0).getTop());
                adapter.registerDataSetObserver(observer);
                finish.invoke(activity, groupId, owner, photo, attachment, thumbnail.newInstance(bitmap, 0L),
                        AttachmentDownloader.FailureReason.OTHER);
            });
            instrumentation.waitForIdleSync();
            runOnMain(instrumentation, () -> {
                ViewGroup after = list.findViewWithTag(previewTag);
                require(refreshes.get() == 0, "A photo preview refreshed the entire message list.");
                require(list.getFirstVisiblePosition() == firstVisible.get()
                                && list.getChildAt(0).getTop() == topOffset.get(),
                        "The timeline moved when a forwarded photo loaded.");
                require(after != null && after.getChildAt(0) instanceof ImageView image && image.getDrawable() != null,
                        "The forwarded photo did not stay visible when its preview loaded.");
                require(findText(list, "Đã chuyển tiếp") == null, "Loading the photo added a forwarding label.");
            });
        } finally {
            runOnMain(instrumentation, () -> {
                adapter.unregisterDataSetObserver(observer);
                ((LruCache<UUID, Object>) field("attachmentPreviews").get(activity)).remove(attachmentId);
                ViewGroup parent = (ViewGroup) list.getParent();
                if (parent != null) parent.removeView(list);
                field("session").set(activity, originalSession);
                field("networkAvailable").setBoolean(activity, originalNetwork);
            });
            bitmap.recycle();
        }
    }

    private static void verifyReplyJump(Instrumentation instrumentation, MainActivity activity, ListView list,
            int replyPosition, String excerpt, int originalPosition) {
        runOnMain(instrumentation, () -> list.setSelection(replyPosition));
        instrumentation.waitForIdleSync();
        runOnMain(instrumentation, () -> {
            list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
            View reply = list.getChildAt(replyPosition - list.getFirstVisiblePosition());
            TextView quoted = findText(reply, excerpt);
            require(quoted != null && ((View) quoted.getParent()).performClick(), "The displayed quote was not tappable.");
        });
        instrumentation.waitForIdleSync();
        runOnMain(instrumentation, () -> {
            list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
            if (originalPosition == 0) {
                require(field("replyJump").get(activity) == null,
                        "An ambiguous legacy quote jumped to one of the identical messages.");
                return;
            }
            View original = list.getChildAt(originalPosition - list.getFirstVisiblePosition());
            TextView originalText = findText(original, excerpt);
            require(originalText != null, "The timeline did not scroll to the exact original message.");
            View originalBubble = (View) originalText.getParent();
            require(originalBubble.getForeground() instanceof GradientDrawable, "The original message did not show a border.");

            long time = android.os.SystemClock.uptimeMillis();
            MotionEvent touch = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 1f, 1f, 0);
            MotionEvent cancel = MotionEvent.obtain(time, time, MotionEvent.ACTION_CANCEL, 1f, 1f, 0);
            try {
                activity.dispatchTouchEvent(touch);
                activity.dispatchTouchEvent(cancel);
            } finally {
                touch.recycle();
                cancel.recycle();
            }
            require(originalBubble.getForeground() == null, "The next interaction did not remove the original message border.");
        });
    }

    private static void verifyForwardPicker(Instrumentation instrumentation, MainActivity activity) throws Exception {
        Class<?> destinationClass = Class.forName("com.chatapp.android.MainActivity$ForwardDestination");
        Constructor<?> destination = destinationClass.getDeclaredConstructor(String.class, Models.Conversation.class, Models.Friend.class);
        destination.setAccessible(true);
        Models.Friend friend = new Models.Friend(UUID.randomUUID(), "dangngoc", "Đặng Ngọc", "ACCEPTED", false);
        Models.Conversation group = new Models.Conversation(UUID.randomUUID(), "GROUP", "Nhóm Kỹ thuật",
                UUID.randomUUID(), null, "ACTIVE", true, false, List.of(), Map.of(), null);
        Object friendTarget = destination.newInstance("Đặng Ngọc", null, friend);
        Object groupTarget = destination.newInstance("Nhóm Kỹ thuật · Nhóm", group, null);
        String preview = "Nội dung cần chuyển tiếp ".repeat(12).trim();
        Method showPicker = MainActivity.class.getDeclaredMethod("showForwardPicker", List.class, String.class, Predicate.class);
        showPicker.setAccessible(true);
        AtomicReference<Dialog> picker = new AtomicReference<>();
        AtomicReference<List<?>> submitted = new AtomicReference<>();
        AtomicInteger attempts = new AtomicInteger();
        Predicate<List<?>> submit = selected -> {
            if (attempts.incrementAndGet() == 1) return false;
            submitted.set(List.copyOf(selected));
            return true;
        };
        runOnMain(instrumentation, () -> picker.set((Dialog) showPicker.invoke(activity,
                List.of(friendTarget, groupTarget), preview, submit)));
        try {
            instrumentation.waitForIdleSync();
            runOnMain(instrumentation, () -> {
                View content = picker.get().getWindow().getDecorView();
                Button send = (Button) findText(content, "Gửi");
                TextView messagePreview = findText(content, preview);
                ListView list = findView(content, ListView.class);
                require(send != null && !send.isEnabled() && messagePreview != null
                                && findText(content, "Đã chọn 0") != null && list.getCount() == 4,
                        "The forwarding picker did not show its preview, targets, and initial selection state.");
                require(messagePreview.getMaxLines() == 1
                                && messagePreview.getEllipsize() == android.text.TextUtils.TruncateAt.END,
                        "The message preview was not limited to one line with an ellipsis.");
                TextView groups = findText(list.getChildAt(0), "Nhóm");
                TextView friends = findText(list.getChildAt(2), "Bạn bè");
                android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
                int headingPadding = Math.round(8 * metrics.density);
                float headingTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20, metrics);
                require(groups != null && friends != null
                                && groups.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT
                                && friends.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT
                                && groups.getPaddingTop() == headingPadding && groups.getPaddingBottom() == headingPadding
                                && friends.getPaddingTop() == headingPadding && friends.getPaddingBottom() == headingPadding
                                && groups.getTextSize() == headingTextSize && friends.getTextSize() == headingTextSize
                                && groups.getTypeface().isBold()
                                && friends.getTypeface().isBold() && !list.getAdapter().isEnabled(0)
                                && !list.getAdapter().isEnabled(2),
                        "The picker did not show separate, non-selectable group and friend headings.");
                TextView groupName = findText(list.getChildAt(1), "Nhóm Kỹ thuật · Nhóm");
                TextView friendName = findText(list.getChildAt(3), "Đặng Ngọc");
                require(groupName != null && friendName != null
                                && groups.getCurrentTextColor() == groupName.getCurrentTextColor()
                                && friends.getCurrentTextColor() == friendName.getCurrentTextColor(),
                        "The section headings did not match the recipient names' text color.");
                Rect listBounds = new Rect();
                Rect footerBounds = new Rect();
                require(list.getGlobalVisibleRect(listBounds) && messagePreview.getGlobalVisibleRect(footerBounds)
                                && listBounds.bottom <= footerBounds.top && send.getHeight() > 0,
                        "The forwarded message preview and Send button were not below the recipient list.");
                EditText search = findView(content, EditText.class);
                ViewGroup searchArea = (ViewGroup) search.getParent();
                View footer = (View) messagePreview.getParent();
                require(searchArea.getBackground() instanceof ColorDrawable searchBackground
                                && searchBackground.getColor() == android.graphics.Color.WHITE
                                && footer.getBackground() instanceof ColorDrawable footerBackground
                                && footerBackground.getColor() == android.graphics.Color.WHITE,
                        "The search area and footer did not have white backgrounds.");
                View searchDivider = searchArea.getChildAt(searchArea.indexOfChild(search) + 1);
                require(searchDivider != null && searchDivider.getHeight() == Math.round(metrics.density)
                                && searchDivider.getWidth() == searchArea.getWidth()
                                && searchDivider.getTop() - search.getBottom() == Math.round(12 * metrics.density),
                        "The search field did not have a full-width divider after its 12 dp margin.");
                View lastRecipient = list.getChildAt(3);
                require(lastRecipient != null && lastRecipient.getHeight() > 0, "The last recipient was not visible.");
                Bitmap rowEdge = Bitmap.createBitmap(1, lastRecipient.getHeight(), Bitmap.Config.ARGB_8888);
                try {
                    lastRecipient.draw(new android.graphics.Canvas(rowEdge));
                    require(rowEdge.getPixel(0, rowEdge.getHeight() / 2) == android.graphics.Color.WHITE
                                    && rowEdge.getPixel(0, rowEdge.getHeight() - 1)
                                            == activity.getColor(com.chatapp.android.R.color.chat_divider),
                            "The last recipient was missing its white surface or bottom divider.");
                } finally {
                    rowEdge.recycle();
                }
                search.setText("dang ngoc");
            });

            instrumentation.waitForIdleSync();
            runOnMain(instrumentation, () -> {
                View content = picker.get().getWindow().getDecorView();
                ListView list = findView(content, ListView.class);
                list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
                View row = list.getChildAt(1);
                require(list.getCount() == 2 && findText(list.getChildAt(0), "Bạn bè") != null
                                && row != null && "Đặng Ngọc".contentEquals(row.getContentDescription())
                                && row.performClick() && findText(content, "Đã chọn 1") != null,
                        "The picker did not select the friend from an unaccented name search.");
                findView(content, EditText.class).setText("ky thuat");
            });

            instrumentation.waitForIdleSync();
            runOnMain(instrumentation, () -> {
                View content = picker.get().getWindow().getDecorView();
                ListView list = findView(content, ListView.class);
                list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
                View row = list.getChildAt(1);
                require(list.getCount() == 2 && findText(list.getChildAt(0), "Nhóm") != null
                                && row != null && "Nhóm Kỹ thuật · Nhóm".contentEquals(row.getContentDescription())
                                && row.performClick() && findText(content, "Đã chọn 2") != null,
                        "Searching for a group did not preserve the previously selected friend.");
                findView(content, EditText.class).setText("không khớp");
                Button send = (Button) findText(content, "Gửi");
                require(list.getCount() == 0 && findText(content, "Không tìm thấy bạn bè hoặc nhóm phù hợp.") != null
                                && send.isEnabled() && send.performClick() && picker.get().isShowing(),
                        "A rejected submission did not keep the selected recipients available.");
                require(send.performClick() && attempts.get() == 2 && List.of(friendTarget, groupTarget).equals(submitted.get()),
                        "The Send button did not pass both selected recipients to the forwarding action.");
            });
        } finally {
            runOnMain(instrumentation, () -> picker.get().dismiss());
        }
    }

    private static void verifyStorage(Context app) throws Exception {
        String name = "chat-recall-test-" + UUID.randomUUID() + ".db";
        UUID sender = UUID.randomUUID();
        Models.WireMessage original = wire(sender, UUID.randomUUID(), 2);
        Models.WireMessage older = wire(sender, original.senderDeviceId, 1);
        String account = sender.toString();
        String conversation = UUID.randomUUID().toString();
        try {
            ChatLocalDatabase before = Room.databaseBuilder(app, ChatLocalDatabase.class, name).build();
            try {
                SupportSQLiteDatabase raw = before.getOpenHelper().getWritableDatabase();
                ConversationEntity direct = new ConversationEntity();
                direct.accountId = account;
                direct.conversationId = conversation;
                direct.type = "DIRECT";
                before.conversationDao().upsertAll(List.of(direct));
                migration("MIGRATION_5_6").migrate(raw);
                migration("MIGRATION_6_7").migrate(raw);
                ConversationSyncStateEntity state = new ConversationSyncStateEntity(account, conversation);
                state.lastSyncedSequence = 2;
                before.conversationSyncStateDao().upsert(state);
                raw.execSQL("DROP TABLE message_recalls");
                raw.execSQL("DROP TABLE attachment_uploads");
                raw.execSQL("INSERT INTO messages(accountId,messageId,conversationId,clientMessageId,senderDeviceId," +
                        "senderUserId,sequenceNumber,keyId,packetKind,nonce,ciphertext,createdAt,attachmentIdsJson," +
                        "contextNonce,contextCiphertext) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'[]',?,?)",
                        new Object[] {account, original.id.toString(), conversation, original.clientMessageId.toString(),
                                original.senderDeviceId.toString(), account, original.sequenceNumber, original.keyId.toString(),
                                original.packetKind, original.nonce, original.ciphertext, original.createdAt,
                                original.contextNonce, original.contextCiphertext});
                raw.setVersion(7);
            } finally {
                before.close();
            }

            ChatLocalDatabase after = Room.databaseBuilder(app, ChatLocalDatabase.class, name)
                    .addMigrations(migration("MIGRATION_7_8"), migration("MIGRATION_8_9"), migration("MIGRATION_9_10"),
                            migration("MIGRATION_10_11"), migration("MIGRATION_11_12")).build();
            try {
                ChatLocalStore store = new ChatLocalStore(after);
                MessageEntity existing = after.messageDao().getBySequence(account, conversation, 2);
                require(existing != null && existing.ciphertext.equals(original.ciphertext), "Room migration lost an existing packet.");
                require(after.conversationSyncStateDao().get(account, conversation).lastSyncedSequence == -1,
                        "An older client would skip call history it had not fetched.");
                Models.MessageRecall ownRecall = new Models.MessageRecall(original.id, RECALLED_AT, 2);
                store.recordMessageRecall(account, conversation, ownRecall);
                require(after.messageRecallDao().cursor(account, conversation) == 0, "A recall acknowledgment skipped the feed.");
                store.persistDeltaPage(account, conversation, List.of(original), 2, RECALLED_AT);
                requireRecalled(after.messageDao().getBySequence(account, conversation, 2));

                Models.MessageRecall olderRecall = new Models.MessageRecall(older.id, RECALLED_AT, 1);
                store.persistRecallPage(account, conversation, List.of(olderRecall, ownRecall));
                require(after.messageRecallDao().cursor(account, conversation) == 2, "The ordered recall cursor did not advance.");
                store.persistHistoryPage(account, conversation, List.of(older), true, RECALLED_AT);
                requireRecalled(after.messageDao().getBySequence(account, conversation, 1));
                String differentAccount = UUID.randomUUID().toString();
                store.persistDeltaPage(differentAccount, conversation, List.of(original), 2, RECALLED_AT);
                require(!after.messageDao().getBySequence(differentAccount, conversation, 2).toWireMessage().isRecalled(),
                        "A local recall escaped its account scope.");

                Models.CallHistory completed = new Models.CallHistory(Models.CallMedia.VIDEO, Models.CallOutcome.COMPLETED, 65);
                Models.WireMessage call = Models.WireMessage.fromCallHistory(original.clientMessageId, original.senderDeviceId,
                        sender, 3, RECALLED_AT, completed);
                store.persistDeltaPage(account, conversation, List.of(call), 3, RECALLED_AT);
                Models.WireMessage cached = after.messageDao().getBySequence(account, conversation, 3).toWireMessage();
                require(cached.callHistory.equals(completed) && cached.keyId == null && cached.ciphertext.isEmpty(),
                        "The cached timeline lost the call metadata.");
                Models.CallHistory busy = new Models.CallHistory(Models.CallMedia.VIDEO, Models.CallOutcome.BUSY, 0);
                Models.WireMessage busyCall = Models.WireMessage.fromCallHistory(UUID.randomUUID(), original.senderDeviceId,
                        sender, 4, RECALLED_AT, busy);
                store.persistDeltaPage(account, conversation, List.of(busyCall), 4, RECALLED_AT);
                require(after.messageDao().getBySequence(account, conversation, 4).toWireMessage().callHistory.equals(busy),
                        "The cached timeline lost the busy call outcome.");
                requireRecalled(after.messageDao().getBySequence(account, conversation, 2));
            } finally {
                after.close();
            }
        } finally {
            app.deleteDatabase(name);
        }
    }

    private static void verifyMessageActions(MainActivity activity) throws Exception {
        Field selected = field("selectedConversation");
        Field activeSession = field("session");
        Field network = field("networkAvailable");
        Field dialogField = field("messageActionsDialog");
        Field replyField = field("replyContext");
        FrameLayout root = (FrameLayout) field("root").get(activity);
        Object oldSelected = selected.get(activity), oldSession = activeSession.get(activity), oldNetwork = network.get(activity);
        UUID own = UUID.randomUUID(), device = UUID.randomUUID(), peer = UUID.randomUUID();
        Class<?> decrypted = Class.forName("com.chatapp.android.MainActivity$DecryptedMessage");
        Constructor<?> constructor = decrypted.getDeclaredConstructor(Models.WireMessage.class, String.class);
        constructor.setAccessible(true);
        Constructor<?> replyConstructor = decrypted.getDeclaredConstructor(Models.WireMessage.class, String.class,
                boolean.class, String.class, boolean.class, MessageContext.class);
        replyConstructor.setAccessible(true);
        Method bubble = MainActivity.class.getDeclaredMethod("messageBubble", decrypted);
        bubble.setAccessible(true);
        View row = null;
        try {
            activeSession.set(activity, new Session(own, device, "", Instant.MAX, "", Instant.MAX));
            network.set(activity, false);
            for (String type : List.of("DIRECT", "GROUP")) {
                Models.WireMessage sent = wire(own, device, 2);
                Models.Conversation conversation = new Models.Conversation(UUID.randomUUID(), type, "Hội thoại thử",
                        own, sent.keyId, "ACTIVE", true, false, List.of(own, peer),
                        Map.of(own, "Người gửi", peer, "Người nhận"), sent);
                selected.set(activity, conversation);

                row = (View) bubble.invoke(activity, constructor.newInstance(sent, "Nội dung của mình"));
                root.addView(row);
                requireTimeInsideBubble(row, "Nội dung của mình");
                longPress(findText(row, "Nội dung của mình"));
                Dialog action = (Dialog) dialogField.get(activity);
                View actions = action.getWindow().getDecorView();
                TextView heartReaction = findText(actions, "❤️");
                require(action.getWindow().getAttributes().dimAmount == 0.30f && heartReaction != null
                                && Color.alpha(heartReaction.getCurrentTextColor()) == 255,
                        "The message actions did not use a light backdrop and fully opaque emoji.");
                TextView reply = findText(actions, "Phản hồi");
                TextView forward = findText(actions, "Chuyển tiếp");
                require(reply != null && reply.hasOnClickListeners() && forward != null && forward.hasOnClickListeners()
                        && findText(actions, "Thu hồi") != null, "The sender's action menu is incomplete in " + type);
                require(findText(actions, "Lưu ảnh") == null && findText(actions, "Lưu video") == null,
                        "A text message incorrectly showed a media save action.");
                reply.performClick();
                MessageContext draft = (MessageContext) replyField.get(activity);
                require(draft != null && "Nội dung của mình".equals(draft.quote().excerpt()) && draft.quote().target().matches(sent),
                        "Replying to one's own message did not record its stable link.");
                root.removeView(row);

                row = (View) bubble.invoke(activity, constructor.newInstance(wire(peer, UUID.randomUUID(), 1), "Tin của bạn"));
                root.addView(row);
                requireTimeInsideBubble(row, "Tin của bạn");
                longPress(findText(row, "Tin của bạn"));
                action = (Dialog) dialogField.get(activity);
                require(findText(action.getWindow().getDecorView(), "Thu hồi") == null, "Another sender's menu exposed recall.");
                action.dismiss();
                root.removeView(row);

                row = (View) bubble.invoke(activity, constructor.newInstance(sent.recalled(RECALLED_AT), "Nội dung cũ"));
                TextView removed = findText(row, RECALLED);
                require(removed != null && removed.getTypeface().isItalic() && findText(row, "Nội dung cũ") == null,
                        "The recalled bubble did not render the italic placeholder in " + type);
                if ("DIRECT".equals(type)) {
                    for (Models.CallMedia media : List.of(Models.CallMedia.AUDIO, Models.CallMedia.VIDEO)) {
                        String typeLabel = media == Models.CallMedia.VIDEO ? "video" : "thoại";
                        Models.WireMessage outgoing = Models.WireMessage.fromCallHistory(UUID.randomUUID(), device, own, 3, SENT_AT,
                                new Models.CallHistory(media, Models.CallOutcome.COMPLETED, 65));
                        requireCallHistoryLayout((View) bubble.invoke(activity, constructor.newInstance(outgoing, "")),
                                "Cuộc gọi " + typeLabel + " đi", "1 phút 5 giây");
                        Models.WireMessage incoming = Models.WireMessage.fromCallHistory(UUID.randomUUID(), UUID.randomUUID(),
                                peer, 4, SENT_AT, new Models.CallHistory(media, Models.CallOutcome.MISSED, 0));
                        requireCallHistoryLayout((View) bubble.invoke(activity, constructor.newInstance(incoming, "")),
                                "Cuộc gọi " + typeLabel + " đến", "Không phản hồi");
                        for (UUID caller : List.of(own, peer)) {
                            Models.WireMessage busyCall = Models.WireMessage.fromCallHistory(UUID.randomUUID(), UUID.randomUUID(),
                                    caller, 5, SENT_AT, new Models.CallHistory(media, Models.CallOutcome.BUSY, 0));
                            requireCallHistoryLayout((View) bubble.invoke(activity, constructor.newInstance(busyCall, "")),
                                    "Cuộc gọi " + typeLabel + (caller.equals(own) ? " đi" : " đến"), "Người nhận bận");
                        }
                    }
                }
                for (String mime : List.of("image/png", "video/mp4")) {
                    boolean group = "GROUP".equals(type);
                    verifyMediaLayout(activity, bubble, constructor, own, device, mime, null,
                            group ? conversation.displayName() : "Người gửi");
                    verifyMediaLayout(activity, bubble, constructor, peer, UUID.randomUUID(), mime,
                            group ? "Người nhận" : null, group ? conversation.displayName() : "Người nhận");
                }
                Models.WireMessage received = wire(peer, UUID.randomUUID(), 1);
                verifyReplyQuoteLayout(activity, bubble, replyConstructor, sent);
                verifyReplyQuoteLayout(activity, bubble, replyConstructor, received);
                verifyRepeatedReactions(activity, bubble, constructor, sent, own, peer);
                verifyRepeatedReactions(activity, bubble, constructor, received, own, peer);
                row = null;
            }
        } finally {
            Dialog action = (Dialog) dialogField.get(activity);
            if (action != null) action.dismiss();
            if (row != null && row.getParent() == root) root.removeView(row);
            selected.set(activity, oldSelected);
            activeSession.set(activity, oldSession);
            network.set(activity, oldNetwork);
        }
    }

    private static void verifyReplyQuoteLayout(MainActivity activity, Method render, Constructor<?> constructor,
            Models.WireMessage message) throws Exception {
        for (boolean longerReply : List.of(true, false)) {
            String excerpt = longerReply ? "Tin trước" : "Mình vừa cập nhật xong";
            String reply = longerReply ? "Để mình kiểm tra lại bản mới" : "OK";
            MessageContext context = MessageContext.reply("John", excerpt);
            View row = (View) render.invoke(activity,
                    constructor.newInstance(message, reply, false, null, false, context));
            measureMessageRow(row);
            TextView replyText = findText(row, reply);
            TextView originalText = findText(row, excerpt);
            require(replyText != null && originalText != null, "The reply did not render both messages.");
            View quote = (View) originalText.getParent();
            ViewGroup bubble = (ViewGroup) replyText.getParent();
            require(quote.getParent() == bubble && quote.getLeft() == bubble.getPaddingLeft()
                            && quote.getRight() == bubble.getWidth() - bubble.getPaddingRight(),
                    "The quoted message did not fill the inner width of the reply bubble.");
            if (!longerReply) {
                require(originalText.getLineCount() == 1, "A short reply unnecessarily narrowed the quoted message.");
            }
        }
    }

    private static void requireCallHistoryLayout(View row, String title, String detail) {
        TextView heading = findText(row, title);
        TextView outcome = findText(row, detail);
        TextView time = findText(row, SENT_TIME);
        TextView redial = findText(row, "Gọi lại");
        require(heading != null && outcome != null && time != null && redial != null && redial.hasOnClickListeners(),
                "The call history lost the title, outcome, time, or redial action.");
        ViewGroup card = (ViewGroup) heading.getParent();
        measureMessageRow(row);
        DisplayMetrics metrics = row.getResources().getDisplayMetrics();
        float density = metrics.density;
        int gap = Math.round(4 * density);
        float textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16, metrics);
        require(heading.getTextSize() == textSize && outcome.getTextSize() == textSize && redial.getTextSize() == textSize,
                "The call history title, detail, and redial label did not all use 16 sp text.");
        ViewGroup detailRow = (ViewGroup) outcome.getParent();
        require(detailRow.getParent() == card && detailRow.getTop() == heading.getBottom() + gap,
                "The call outcome did not sit 4 dp below the title.");
        View icon = detailRow.getChildAt(0);
        int iconSize = Math.round(16 * density);
        require(icon.getWidth() == iconSize && icon.getHeight() == iconSize, "The call icon was not 16 dp square.");
        require(outcome.getLeft() - icon.getRight() == Math.round(outcome.getPaint().measureText(" ")),
                "The call icon was not one space away from the outcome.");
        View separator = card.getChildAt(card.indexOfChild(detailRow) + 1);
        require(separator.getHeight() == Math.round(density) && separator.getTop() == detailRow.getBottom() + gap,
                "The 1 dp separator did not sit 4 dp below the call outcome.");
        require(time.getParent() == card.getParent() && time.getLeft() == card.getLeft()
                        && time.getTop() == card.getBottom() + gap,
                "The call time badge did not sit below the bottom-left edge of the bubble.");
        require(time.getBackground() instanceof GradientDrawable && time.getCurrentTextColor() == Color.WHITE,
                "The call time did not use the same badge style as media messages.");
        int redialMinHeight = Math.round(48 * density);
        require(redial.getParent() == card && redial.getBottom() == card.getHeight()
                        && redial.getHeight() == Math.max(redialMinHeight, redial.getLayout().getHeight()),
                "The redial action did not match the 48 dp minimum at the bottom of the card.");
    }

    private static void requireTimeInsideBubble(View row, String messageLabel) {
        TextView message = findText(row, messageLabel);
        TextView time = findText(row, SENT_TIME);
        require(message != null && time != null && message.getParent() instanceof ViewGroup,
                "The message row did not show both content and time.");
        ViewGroup bubble = (ViewGroup) message.getParent();
        require(time.getParent() == bubble && bubble.getBackground() != null
                        && bubble.indexOfChild(time) == bubble.getChildCount() - 1,
                "The time was not inside the bubble after its content.");
        measureMessageRow(row);
        require(time.getLeft() == bubble.getPaddingLeft() && time.getTop() >= message.getBottom(),
                "The time was not at the bottom-left of the bubble.");
        TextView quick = findText(row, "♡");
        if (quick != null) requireCompactReactionLayout(bubble, time, quick);
    }

    private static void verifyMediaLayout(MainActivity activity, Method render, Constructor<?> constructor,
            UUID sender, UUID device, String mime, String expectedName, String viewerName) throws Exception {
        UUID attachmentId = UUID.randomUUID();
        Models.WireMessage wire = new Models.WireMessage(UUID.randomUUID(), UUID.randomUUID(), device, sender, 5,
                UUID.randomUUID(), "ATTACHMENT", "fixture-nonce", "fixture-ciphertext", SENT_AT,
                List.of(attachmentId), null, null);
        JSONObject file = new JSONObject().put("attachmentId", attachmentId.toString())
                .put("name", mime.equals("image/png") ? "anh-mau.png" : "video-mau.mp4")
                .put("mimeType", mime).put("originalSize", 128)
                .put("chunkCount", 1).put("ciphertextSha256", Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
        String message = new JSONObject().put("kind", "attachment").put("files", new JSONArray().put(file)).toString();
        ViewGroup row = (ViewGroup) render.invoke(activity, constructor.newInstance(wire, message));
        TextView time = findText(row, SENT_TIME);
        require(time != null && time.getParent() instanceof ViewGroup && time.getBackground() instanceof GradientDrawable,
                "The media message did not show a time badge.");
        GradientDrawable timeBackground = (GradientDrawable) time.getBackground();
        require(time.getCurrentTextColor() == Color.WHITE && timeBackground.getColor() != null
                        && timeBackground.getColor().getDefaultColor() == Color.rgb(164, 173, 169),
                "The time badge did not use the grey and white date badge colors.");
        ViewGroup mediaLayout = (ViewGroup) time.getParent();
        int mediaIndex = expectedName == null ? 0 : 1;
        require(mediaLayout.getBackground() == null && mediaLayout.getChildCount() == mediaIndex + 2
                        && mediaLayout.getChildAt(mediaIndex) instanceof ViewGroup
                        && mediaLayout.getChildAt(mediaIndex + 1) == time,
                "The media did not appear directly above its time badge with the expected sender label.");
        ViewGroup overlay = (ViewGroup) mediaLayout.getChildAt(mediaIndex);
        require(overlay.getChildCount() == 2 && overlay.getChildAt(0) instanceof FrameLayout
                        && findText(overlay.getChildAt(1), "♡") != null,
                "The media did not show a default quick-reaction button.");
        measureMessageRow(row);
        View photo = overlay.getChildAt(0), controls = overlay.getChildAt(1);
        require(Math.abs(controls.getTop() + controls.getHeight() / 2 - photo.getBottom()) <= 1
                        && controls.getRight() == photo.getRight(),
                "The reaction controls were not overlaid on the bottom-right media edge.");
        float density = row.getResources().getDisplayMetrics().density;
        int horizontalPadding = Math.round(8 * density);
        int verticalPadding = Math.round(2 * density);
        require(time.getPaddingLeft() == horizontalPadding && time.getPaddingRight() == horizontalPadding
                        && time.getPaddingTop() == verticalPadding && time.getPaddingBottom() == verticalPadding,
                "The media time badge did not have 8 dp horizontal and 2 dp vertical padding.");
        int gap = Math.round(4 * density);
        require(Math.abs(time.getTop() - overlay.getTop() - photo.getBottom() - gap) <= 1
                        && time.getLeft() == overlay.getLeft()
                        && time.getRight() <= overlay.getLeft() + controls.getLeft(),
                "The time badge did not sit directly below the media and beside the reaction controls.");
        if (expectedName != null) {
            TextView name = findText(row, expectedName);
            require(name != null && mediaLayout.getChildAt(0) == name && name.getLeft() == overlay.getLeft()
                            && overlay.getTop() - name.getBottom() == gap,
                    "The incoming group media did not show the sender badge above the media.");
            require(name.getTextSize() == time.getTextSize() && name.getCurrentTextColor() == time.getCurrentTextColor()
                            && name.getGravity() == time.getGravity() && name.getHeight() == time.getHeight()
                            && name.getPaddingLeft() == horizontalPadding && name.getPaddingRight() == horizontalPadding
                            && name.getPaddingTop() == verticalPadding && name.getPaddingBottom() == verticalPadding,
                    "The sender and time badges did not use the same text and spacing.");
            require(name.getBackground() instanceof GradientDrawable senderBackground
                            && senderBackground.getColor() != null
                            && senderBackground.getColor().getDefaultColor() == timeBackground.getColor().getDefaultColor()
                            && senderBackground.getCornerRadius() == timeBackground.getCornerRadius(),
                    "The sender and time badges did not use the same background.");
            View content = (View) mediaLayout.getParent();
            require(content.getTop() + mediaLayout.getTop() + name.getTop() == row.getChildAt(0).getTop(),
                    "The sender badge did not line up with the top of the avatar.");
        }
        boolean image = "image/png".equals(mime);
        if (!image) {
            View ring = photo.findViewWithTag("video-save-progress:" + wire.id);
            View play = photo.findViewWithTag("video-play:" + wire.id);
            require(ring != null && ring.getVisibility() == View.GONE && play != null && play.getVisibility() == View.VISIBLE,
                    "The video bubble did not show its normal play control before saving.");
            Method update = MainActivity.class.getDeclaredMethod("showVideoSaveProgress", View.class, UUID.class, int.class);
            update.setAccessible(true);
            update.invoke(null, row, wire.id, 42);
            measureMessageRow(row);
            require(ring.getVisibility() == View.VISIBLE && play.getVisibility() == View.GONE
                            && "Đang lưu video 42%".contentEquals(ring.getContentDescription())
                            && ring.getWidth() == Math.round(56 * density) && ring.getHeight() == ring.getWidth()
                            && Math.abs(ring.getLeft() * 2 + ring.getWidth() - photo.getWidth()) <= 1
                            && Math.abs(ring.getTop() * 2 + ring.getHeight() - photo.getHeight()) <= 1,
                    "Saving did not replace the play icon with the centered circular progress.");
            update.invoke(null, row, wire.id, -1);
            require(ring.getVisibility() == View.GONE && play.getVisibility() == View.VISIBLE,
                    "Finishing a save did not restore the play icon.");
        }
        longPress(photo);
        Dialog actions = (Dialog) field("messageActionsDialog").get(activity);
        try {
            View menu = actions.getWindow().getDecorView();
            require(findText(menu, "Chuyển tiếp") == null, "An image or video still exposed forwarding.");
            for (String label : List.of("Phản hồi", image ? "Lưu ảnh" : "Lưu video")) {
                TextView action = findText(menu, label);
                require(action != null && action.hasOnClickListeners(), "The media action is missing: " + label);
            }
        } finally {
            actions.dismiss();
        }
        if (image) {
            verifyImageViewer(activity, render, constructor, wire, message, attachmentId, expectedName != null, viewerName);
        }
    }

    @SuppressWarnings("unchecked")
    private static void verifyImageViewer(MainActivity activity, Method render, Constructor<?> constructor,
            Models.WireMessage wire, String plaintext, UUID attachmentId, boolean tallImage, String viewerName) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(tallImage ? 160 : 480, tallImage ? 480 : 160, Bitmap.Config.ARGB_8888);
        Constructor<?> preview = Class.forName("com.chatapp.android.MainActivity$AttachmentPreview")
                .getDeclaredConstructor(Bitmap.class, long.class);
        preview.setAccessible(true);
        LruCache<UUID, Object> cache = (LruCache<UUID, Object>) field("attachmentPreviews").get(activity);
        cache.put(attachmentId, preview.newInstance(bitmap, 0L));
        Dialog viewerDialog = null;
        try {
            View row = (View) render.invoke(activity, constructor.newInstance(wire, plaintext));
            TextView time = findText(row, SENT_TIME);
            ViewGroup media = (ViewGroup) time.getParent();
            ViewGroup overlay = (ViewGroup) media.getChildAt(media.indexOfChild(time) - 1);
            require(overlay.getChildAt(0).performClick(), "Tapping the chat image did not open the viewer.");
            Object viewer = field("imageAttachmentDialog").get(activity);
            require(viewer != null, "The image viewer was not opened from the conversation.");
            Field dialog = viewer.getClass().getDeclaredField("dialog");
            dialog.setAccessible(true);
            viewerDialog = (Dialog) dialog.get(viewer);
            View decor = viewerDialog.getWindow().getDecorView();
            TextView title = findText(decor, viewerName);
            require(title != null && title.getParent() instanceof ViewGroup, "The photo viewer did not show its sender or group.");
            ViewGroup header = (ViewGroup) title.getParent();
            View download = header.getChildAt(3);
            require(header.getChildAt(1).getClass().getSimpleName().equals("HomeListAvatar")
                            && download instanceof ImageButton && download.hasOnClickListeners()
                            && "Tải xuống ảnh".contentEquals(download.getContentDescription()),
                    "The photo viewer header did not expose an avatar and download action.");
            ScrollView scroll = findView(decor, ScrollView.class);
            ImageView image = findView(scroll, ImageView.class);
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            int height = width * 2;
            scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            scroll.layout(0, 0, width, height);
            int expectedHeight = Math.round((float) width * bitmap.getHeight() / bitmap.getWidth());
            require(viewerDialog.isShowing() && image.getWidth() == width && Math.abs(image.getHeight() - expectedHeight) <= 1,
                    "The chat image did not fit the viewer width at its original aspect ratio.");
            require(!tallImage || scroll.canScrollVertically(1), "The bottom of a tall chat image was not reachable.");
        } finally {
            if (viewerDialog != null) viewerDialog.dismiss();
            cache.remove(attachmentId);
        }
    }

    private static void verifyRepeatedReactions(MainActivity activity, Method render, Constructor<?> constructor,
            Models.WireMessage message, UUID own, UUID peer) throws Exception {
        UUID messageId = message.id;
        Object decrypted = constructor.newInstance(message, "lorem");
        int initialWidth = measureTextBubbleWidth((View) render.invoke(activity, decrypted));
        Method addQuickReaction = MainActivity.class.getDeclaredMethod("addQuickReaction",
                LinearLayout.class, UUID.class, IntConsumer.class);
        addQuickReaction.setAccessible(true);
        LinearLayout quickFooter = new LinearLayout(activity);
        List<Integer> quickCodes = new ArrayList<>();
        IntConsumer recordReaction = quickCodes::add;
        addQuickReaction.invoke(activity, quickFooter, messageId, recordReaction);
        TextView emptyHeart = findText(quickFooter, "♡");
        require(emptyHeart != null && emptyHeart.performClick() && quickCodes.equals(List.of(1)),
                "The empty heart did not dispatch a heart reaction.");
        MessageReactionClient.Reaction first = reaction(messageId, own, 1, 1);
        List<MessageReactionClient.Reaction> reactions = new ArrayList<>(List.of(first, first,
                reaction(messageId, own, 2, 1), reaction(messageId, own, 3, 2),
                reaction(messageId, peer, 1, 2), reaction(messageId, peer, 2, 3)));
        for (int revision = 3; revision <= 9; revision++) {
            reactions.add(reaction(messageId, peer, revision, revision % 2 == 0 ? 2 : 1));
        }
        Method merge = MainActivity.class.getDeclaredMethod("mergeMessageReactions", List.class);
        merge.setAccessible(true);
        merge.invoke(activity, List.of(first));
        View firstRow = (View) render.invoke(activity, decrypted);
        require(measureTextBubbleWidth(firstRow) == initialWidth,
                "Adding the first reaction changed the width of the text bubble.");
        TextView firstBadge = findText(firstRow, "❤️  1");
        TextView firstButton = findText(firstRow, "❤️");
        require(firstBadge != null && firstButton != null, "The first reaction lost its badge or button.");
        DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
        float textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, metrics);
        require(firstBadge.getTextSize() == textSize && firstButton.getTextSize() == textSize,
                "The reaction badge and quick reaction icon did not use the same 12 sp text size.");
        Rect insets = new Rect();
        firstButton.getBackground().getPadding(insets);
        int diameter = firstButton.getWidth() - insets.left - insets.right;
        int hitSize = Math.round(48 * metrics.density);
        require(firstButton.getWidth() == hitSize && firstButton.getHeight() == hitSize
                        && diameter == firstButton.getHeight() - insets.top - insets.bottom,
                "The quick reaction did not show a circle in a 48 dp touch target.");
        if (firstBadge.getLineCount() == 1) {
            require(Math.abs(diameter - firstBadge.getHeight()) <= Math.round(5 * metrics.density),
                    "The quick reaction circle did not match the height of the one-line badge closely.");
        }
        merge.invoke(activity, reactions);
        View row = (View) render.invoke(activity, decrypted);
        TextView summary = findText(row, "❤️ 👍  12");
        TextView quick = findText(row, "👍");
        require(summary != null && quick != null && quick.hasOnClickListeners(),
                "The most-used emoji, confirmed tap count, or current user's latest emoji was incorrect.");
        require(quick.getContentDescription().toString().contains("Thích"),
                "The quick reaction used another user's latest emoji.");
        quickFooter.removeAllViews();
        addQuickReaction.invoke(activity, quickFooter, messageId, recordReaction);
        TextView like = findText(quickFooter, "👍");
        require(like != null && like.performClick() && like.performClick() && quickCodes.equals(List.of(1, 2, 2)),
                "Repeated quick reactions did not dispatch the displayed emoji.");
        require(measureTextBubbleWidth(row) == initialWidth,
                "Displaying more reactions changed the width of the text bubble.");
        require(summary.getLineCount() == 1 && summary.getLayout().getEllipsisCount(0) == 0,
                "Two emoji and a two-digit reaction count did not fit on a single line.");
        TextView time = findText(row, SENT_TIME);
        require(time != null && time.getParent() instanceof ViewGroup, "The reacting bubble lost its time.");
        requireCompactReactionLayout((ViewGroup) time.getParent(), time, quick);
        ViewGroup footer = (ViewGroup) summary.getParent();
        ViewGroup content = (ViewGroup) footer.getParent();
        require(content.getLeft() + footer.getLeft() + summary.getLeft() >= 0,
                "The expanded reaction badge did not fit inside the conversation row.");
    }

    private static int measureTextBubbleWidth(View row) {
        measureMessageRow(row);
        TextView time = findText(row, SENT_TIME);
        require(time != null && time.getParent() instanceof ViewGroup, "The text bubble lost its time.");
        return ((ViewGroup) time.getParent()).getWidth();
    }

    private static void requireCompactReactionLayout(ViewGroup bubble, TextView time, TextView quick) {
        ViewGroup footer = (ViewGroup) quick.getParent();
        Rect backgroundPadding = new Rect();
        require(bubble.getBackground().getPadding(backgroundPadding), "The message bubble has no background padding.");
        int spaceBelowTime = bubble.getHeight() - time.getBottom();
        require(spaceBelowTime == backgroundPadding.bottom && bubble.getPaddingBottom() == backgroundPadding.bottom,
                "The reaction controls increased the space below the time from " + backgroundPadding.bottom
                        + " to " + spaceBelowTime + " pixels.");
        require(Math.abs(footer.getTop() + footer.getHeight() / 2 - bubble.getBottom()) <= 1
                        && footer.getLeft() + quick.getRight() == bubble.getRight()
                        && bubble.getLeft() + time.getRight() <= footer.getLeft() + quick.getLeft(),
                "The reaction button did not line up with the bottom-right edge beside the timestamp.");
        if (footer.getChildCount() > 1) {
            View summary = footer.getChildAt(0);
            require(footer.getTop() + summary.getY() >= bubble.getTop() + time.getBottom() - 1,
                    "The reaction summary overlapped the timestamp.");
        }
    }

    private static MessageReactionClient.Reaction reaction(UUID messageId, UUID userId, long revision, int code) {
        return new MessageReactionClient.Reaction(messageId, userId, UUID.randomUUID(), revision, code, true);
    }

    private static void measureMessageRow(View row) {
        int viewportWidth = row.getResources().getDisplayMetrics().widthPixels;
        row.measure(View.MeasureSpec.makeMeasureSpec(viewportWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        row.layout(0, 0, row.getMeasuredWidth(), row.getMeasuredHeight());
    }

    private static void requireRecalled(MessageEntity row) {
        require(row != null && row.toWireMessage().isRecalled() && row.ciphertext.isEmpty()
                && row.contextCiphertext == null, "A delayed history page restored a recalled packet.");
    }

    private static Models.WireMessage wire(UUID sender, UUID device, long sequence) {
        return new Models.WireMessage(UUID.randomUUID(), UUID.randomUUID(), device, sender, sequence,
                UUID.randomUUID(), "TEXT", "fixture-nonce", "fixture-ciphertext", SENT_AT, List.of(),
                "fixture-context-nonce", "fixture-context-ciphertext");
    }

    private static Field field(String name) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Migration migration(String name) throws Exception {
        Field field = ChatLocalDatabase.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Migration) field.get(null);
    }

    private static TextView findText(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findText(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static <T extends View> T findView(View view, Class<T> type) {
        if (type.isInstance(view)) return type.cast(view);
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                T found = findView(group.getChildAt(index), type);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void longPress(View view) {
        View candidate = view;
        while (candidate != null && !candidate.isLongClickable()) {
            candidate = candidate.getParent() instanceof View parent ? parent : null;
        }
        require(candidate != null && candidate.performLongClick(), "The message did not open its long-press menu.");
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
