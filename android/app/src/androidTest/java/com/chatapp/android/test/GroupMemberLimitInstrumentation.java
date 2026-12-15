package com.chatapp.android.test;

import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import com.chatapp.android.MainActivity;
import com.chatapp.android.R;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.DeviceIdentityManager;
import com.chatapp.android.crypto.HkdfSha256;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;
import com.chatapp.android.model.Session;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.KeyAgreement;

/** Exercises real group controls with synthetic people and no network requests. */
public final class GroupMemberLimitInstrumentation {
    private GroupMemberLimitInstrumentation() { }

    public static void run(Instrumentation instrumentation) throws Exception {
        verifyHundredDeviceKeys(instrumentation);
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
                new Intent(instrumentation.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        Method addScreen = MainActivity.class.getDeclaredMethod("showGroupMemberAdditionScreen", Models.Conversation.class, List.class);
        addScreen.setAccessible(true);
        ArrayList<Models.Friend> friends = new ArrayList<>();
        for (int i = 0; i < 12; i++) friends.add(new Models.Friend(UUID.randomUUID(), "test" + i, "Bạn thử " + i, "ACCEPTED", false));
        try {
            Models.Conversation group10 = conversation(10);
            onMain(instrumentation, () -> addScreen.invoke(activity, group10, friends));
            settle(instrumentation);
            onMain(instrumentation, () -> {
                View page = currentPage(activity);
                assertTitleCentered(activity, page, "Thêm thành viên", "Quay lại cuộc trò chuyện");
                clickDescription(page, "Chọn Bạn thử 0");
                clickDescription(page, "Chọn Bạn thử 1");
                require(findDescription(page, "Đã chọn Bạn thử 0") != null, "First friend was not selected.");
                require(findDescription(page, "Đã chọn Bạn thử 1") != null, "Second friend was blocked by the old limit.");
                Button add = findButton(page, "Thêm thành viên");
                require(add != null && add.isEnabled(), "Adding to a 10-person group is disabled.");
            });

            Models.Conversation group99 = conversation(99);
            onMain(instrumentation, () -> addScreen.invoke(activity, group99, friends));
            settle(instrumentation);
            onMain(instrumentation, () -> {
                View page = currentPage(activity);
                clickDescription(page, "Chọn Bạn thử 0");
                clickDescription(page, "Chọn Bạn thử 1");
                require(findDescription(page, "Đã chọn Bạn thử 0") != null, "The last free slot was unavailable.");
                require(findDescription(page, "Chọn Bạn thử 1") != null, "Selection exceeded 100 members.");
            });

            Models.Conversation group100 = conversation(100);
            onMain(instrumentation, () -> addScreen.invoke(activity, group100, friends));
            settle(instrumentation);
            onMain(instrumentation, () -> {
                View page = currentPage(activity);
                assertTitleCentered(activity, page, "Thêm thành viên", "Quay lại cuộc trò chuyện");
                require(findText(page, "Nhóm chỉ cho phép tối đa 100 thành viên", false) != null, "Full-group placeholder differs.");
                Button add = findButton(page, "Thêm thành viên");
                require(add != null && !add.isEnabled(), "Adding to a full group is enabled.");
                EditText search = findInput(page, "Tìm bạn bè");
                require(search != null, "Member search is missing.");
                search.setText("Bạn thử");
            });
            SystemClock.sleep(650);
            instrumentation.waitForIdleSync();
            onMain(instrumentation, () -> require(findText(currentPage(activity),
                    "Nhóm chỉ cho phép tối đa 100 thành viên", false) != null, "Full-group placeholder disappeared after search."));

            Class<?> tabClass = Class.forName(MainActivity.class.getName() + "$Tab");
            Object chatTab = enumValue(tabClass, "CHATS");
            Method createScreen = MainActivity.class.getDeclaredMethod("showGroupCreationScreen", List.class, tabClass);
            createScreen.setAccessible(true);
            List<Models.Friend> creationFriends = new ArrayList<>(friends);
            for (int i = creationFriends.size(); i < 100; i++) {
                creationFriends.add(new Models.Friend(UUID.randomUUID(), "test" + i, "Bạn thử " + i, "ACCEPTED", false));
            }
            onMain(instrumentation, () -> createScreen.invoke(activity, creationFriends, chatTab));
            settle(instrumentation);
            onMain(instrumentation, () -> assertTitleCentered(activity, currentPage(activity), "Tạo nhóm", "Quay lại"));
            for (int i = 0; i < 100; i++) {
                final int index = i;
                onMain(instrumentation, () -> clickDescription(currentPage(activity), "Chọn Bạn thử " + index));
            }
            onMain(instrumentation, () -> {
                View page = currentPage(activity);
                require(findDescription(page, "Đã chọn Bạn thử 98") != null, "Group creation cannot select 99 friends.");
                require(findDescription(page, "Chọn Bạn thử 99") != null, "Group creation selected more than 99 friends.");
            });

            UUID own = UUID.randomUUID();
            Session fake = new Session(own, UUID.randomUUID(), "synthetic-access", Instant.now().plusSeconds(3600),
                    "synthetic-refresh", Instant.now().plusSeconds(7200));
            onMain(instrumentation, () -> {
                Field session = MainActivity.class.getDeclaredField("session"); session.setAccessible(true); session.set(activity, fake);
                Field online = MainActivity.class.getDeclaredField("networkAvailable"); online.setAccessible(true); online.setBoolean(activity, false);
                Models.Conversation group = conversationWithOwnerAndMember(own);
                Method canAdd = MainActivity.class.getDeclaredMethod("canAddGroupMembers", Models.Conversation.class);
                canAdd.setAccessible(true);
                require(Boolean.TRUE.equals(canAdd.invoke(activity, group)), "A non-owner group member cannot add friends.");
                Method members = MainActivity.class.getDeclaredMethod("showGroupMembersScreen", Models.Conversation.class);
                members.setAccessible(true); members.invoke(activity, group);
            });
            settle(instrumentation);
            onMain(instrumentation, () -> assertTitleCentered(activity, currentPage(activity), "Thành viên nhóm (2)", "Quay lại cuộc trò chuyện"));
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static void verifyHundredDeviceKeys(Instrumentation instrumentation) throws Exception {
        DeviceIdentityManager identities = new DeviceIdentityManager(instrumentation.getTargetContext());
        DeviceIdentityManager.DeviceIdentity sender = identities.getOrCreate();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        List<KeyPair> recipients = new ArrayList<>();
        List<MessageCrypto.RecipientDevice> devices = new ArrayList<>();
        devices.add(new MessageCrypto.RecipientDevice(sender.deviceId(), sender.agreementPublicKey()));
        for (int index = 0; index < 99; index++) {
            KeyPair pair = generator.generateKeyPair(); recipients.add(pair);
            devices.add(new MessageCrypto.RecipientDevice(UUID.randomUUID(), pair.getPublic().getEncoded()));
        }
        byte[] root = new byte[16]; new SecureRandom().nextBytes(root);
        UUID conversation = UUID.randomUUID(), epoch = UUID.randomUUID();
        try {
            List<MessageCrypto.KeyEnvelope> created = MessageCrypto.wrapGroupKey(
                    root, identities, sender, conversation, epoch, devices);
            require(created.size() == 100, "Group creation did not generate 100 envelopes.");
            byte[] own = MessageCrypto.unwrapGroupKey(identities, sender.deviceId(), devices.get(0), conversation, epoch, created.get(0));
            require(Arrays.equals(root, own), "The creator cannot unwrap the group key."); Arrays.fill(own, (byte) 0);
            List<MessageCrypto.KeyEnvelope> added = MessageCrypto.wrapGroupKey(
                    root, identities, sender, conversation, epoch, devices.subList(1, devices.size()));
            require(added.size() == 99, "Member addition did not generate 99 envelopes.");
            for (int index = 0; index < recipients.size(); index++) {
                assertRecipientKey(root, recipients.get(index), devices.get(index + 1), created.get(index + 1), conversation, epoch, devices.get(0));
                assertRecipientKey(root, recipients.get(index), devices.get(index + 1), added.get(index), conversation, epoch, devices.get(0));
            }
        } finally { Arrays.fill(root, (byte) 0); }
    }

    private static void assertRecipientKey(byte[] root, KeyPair pair, MessageCrypto.RecipientDevice recipient,
            MessageCrypto.KeyEnvelope envelope, UUID conversation, UUID epoch, MessageCrypto.RecipientDevice sender) throws Exception {
        require(recipient.deviceId().equals(envelope.recipientDeviceId()), "A group envelope is for the wrong device.");
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH"); agreement.init(pair.getPrivate());
        agreement.doPhase(KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(sender.agreementPublicKey())), true);
        byte[] shared = agreement.generateSecret();
        byte[] label = "chatapp|group-envelope".getBytes(StandardCharsets.UTF_8);
        java.nio.ByteBuffer context = java.nio.ByteBuffer.allocate(label.length + 4 * 16).put(label);
        context.putLong(conversation.getMostSignificantBits()).putLong(conversation.getLeastSignificantBits());
        context.putLong(epoch.getMostSignificantBits()).putLong(epoch.getLeastSignificantBits());
        context.putLong(sender.deviceId().getMostSignificantBits()).putLong(sender.deviceId().getLeastSignificantBits());
        context.putLong(recipient.deviceId().getMostSignificantBits()).putLong(recipient.deviceId().getLeastSignificantBits());
        byte[] key = HkdfSha256.derive(shared, Base64Url.decode(envelope.hkdfSalt()), context.array(), 16);
        try {
            byte[] actual = MessageCrypto.aesGcmDecrypt(key, Base64Url.decode(envelope.nonce()),
                    context.array(), Base64Url.decode(envelope.encryptedContentKey()));
            require(Arrays.equals(root, actual), "A recipient could not decrypt the group key.");
            Arrays.fill(actual, (byte) 0);
        } finally { Arrays.fill(shared, (byte) 0); Arrays.fill(key, (byte) 0); }
    }

    private static Models.Conversation conversation(int count) {
        ArrayList<UUID> members = new ArrayList<>();
        for (int i = 0; i < count; i++) members.add(UUID.randomUUID());
        return new Models.Conversation(UUID.randomUUID(), "GROUP", "Nhóm thử", members.get(0), null,
                "ACTIVE", true, false, members, Map.of(), null);
    }

    private static Models.Conversation conversationWithOwnerAndMember(UUID member) {
        UUID owner = UUID.randomUUID();
        return new Models.Conversation(UUID.randomUUID(), "GROUP", "Nhóm thử", owner, null,
                "ACTIVE", true, false, List.of(owner, member), Map.of(), null);
    }

    private static void assertTitleCentered(MainActivity activity, View page, String text, String backDescription) {
        TextView title = findText(page, text, true);
        View back = findDescription(page, backDescription);
        require(title != null && back != null, "Toolbar title or back button is missing: " + text);
        require((title.getGravity() & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.CENTER_VERTICAL
                        || title.getHeight() < back.getHeight(), "Toolbar text is not centered in its fixed-height view.");
        int[] titlePosition = new int[2], backPosition = new int[2];
        title.getLocationOnScreen(titlePosition); back.getLocationOnScreen(backPosition);
        Paint.FontMetrics font = title.getPaint().getFontMetrics();
        float textCenter = titlePosition[1] + title.getBaseline() + (font.ascent + font.descent) / 2f;
        float buttonCenter = backPosition[1] + back.getHeight() / 2f;
        float tolerance = 3f * activity.getResources().getDisplayMetrics().density;
        require(title.getHeight() > 0 && back.getHeight() > 0 && Math.abs(textCenter - buttonCenter) <= tolerance,
                "Toolbar title is vertically misaligned: " + text);
    }

    private static View currentPage(MainActivity activity) { return ((ViewGroup) activity.findViewById(R.id.app_root)).getChildAt(0); }
    private static void settle(Instrumentation instrumentation) { SystemClock.sleep(350); instrumentation.waitForIdleSync(); }
    private static void clickDescription(View root, String description) {
        View item = findDescription(root, description);
        require(item != null && item.performClick(), "Cannot select " + description);
    }
    private static View findDescription(View root, String description) {
        if (description.contentEquals(root.getContentDescription() == null ? "" : root.getContentDescription())) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = findDescription(group.getChildAt(i), description); if (found != null) return found;
        }
        return null;
    }
    private static TextView findText(View root, String text, boolean excludeButton) {
        if (root instanceof TextView item && (!excludeButton || !(item instanceof Button)) && text.contentEquals(item.getText())) return item;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = findText(group.getChildAt(i), text, excludeButton); if (found != null) return found;
        }
        return null;
    }
    private static Button findButton(View root, String text) {
        if (root instanceof Button button && text.contentEquals(button.getText())) return button;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            Button found = findButton(group.getChildAt(i), text); if (found != null) return found;
        }
        return null;
    }
    private static EditText findInput(View root, String hint) {
        if (root instanceof EditText input && input.getHint() != null && hint.contentEquals(input.getHint())) return input;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            EditText found = findInput(group.getChildAt(i), hint); if (found != null) return found;
        }
        return null;
    }
    private static Object enumValue(Class<?> type, String name) {
        for (Object value : type.getEnumConstants()) if (((Enum<?>) value).name().equals(name)) return value;
        throw new AssertionError("Enum value not found: " + name);
    }
    private static void onMain(Instrumentation instrumentation, CheckedAction action) throws Exception {
        Throwable[] failure = {null};
        instrumentation.runOnMainSync(() -> { try { action.run(); } catch (Throwable error) { failure[0] = error; } });
        if (failure[0] != null) throw new AssertionError("Group UI check failed.", failure[0]);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private interface CheckedAction { void run() throws Exception; }
}
