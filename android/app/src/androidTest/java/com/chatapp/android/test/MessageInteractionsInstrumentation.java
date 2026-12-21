package com.chatapp.android.test;

import android.content.Context;
import androidx.room.Room;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.data.local.ChatLocalDatabase;
import com.chatapp.android.data.local.MessageEntity;
import com.chatapp.android.data.local.MessageOutboxEntity;
import com.chatapp.android.model.MessageContext;
import com.chatapp.android.model.Models;

import java.lang.reflect.Field;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.UUID;

final class MessageInteractionsInstrumentation {
    private MessageInteractionsInstrumentation() {}

    static void verify(Context app) throws Exception {
        UUID conversation = UUID.randomUUID(), keyId = UUID.randomUUID(), device = UUID.randomUUID();
        UUID clientMessage = UUID.randomUUID(), message = UUID.randomUUID(), user = UUID.randomUUID();
        byte[] key = MessageCrypto.newConversationKey();
        List<String> nonces = MessageCrypto.newNonces(4);
        MessageContext.ReplyTarget target = new MessageContext.ReplyTarget(UUID.randomUUID(), 17);
        MessageContext context = MessageContext.reply("Bảo An", "Ảnh buổi họp", target);
        String legacyQuote = "{\"quote\":{\"author\":\"Bảo An\",\"excerpt\":\"Ảnh buổi họp\"}}";
        require(MessageContext.reply("Bảo An", "Ảnh buổi họp").equals(MessageContext.decode(legacyQuote)),
                "A reply written before message links was not decoded correctly.");
        String body = "Mình đã xem rồi";
        MessageCrypto.EncryptedPacket packet = MessageCrypto.encrypt(conversation, keyId, device, clientMessage,
                null, body, nonces.get(0), key, nonces.get(1), context.encode());
        require(body.equals(MessageCrypto.decrypt(conversation, keyId, device, clientMessage, "TEXT", List.of(),
                packet.nonce(), packet.ciphertext(), key)), "The regular message packet no longer opens.");
        require(context.equals(MessageContext.decode(MessageCrypto.decryptContext(conversation, keyId, device,
                clientMessage, packet.nonce(), packet.contextNonce(), packet.contextCiphertext(), key))),
                "The quote and its original message link did not round-trip.");
        reject(() -> MessageCrypto.decryptContext(conversation, keyId, device, clientMessage, nonces.get(2),
                packet.contextNonce(), packet.contextCiphertext(), key));

        UUID operation = UUID.randomUUID();
        String heart = MessageCrypto.encryptReaction(conversation, keyId, device, operation, message, 1, nonces.get(2), key);
        require(MessageCrypto.decryptReaction(conversation, keyId, device, operation, message, nonces.get(2),
                heart, key) == 1, "The heart did not round-trip.");
        reject(() -> MessageCrypto.decryptReaction(conversation, keyId, device, operation, UUID.randomUUID(),
                nonces.get(2), heart, key));
        String removed = MessageCrypto.encryptReaction(conversation, keyId, device, operation, message, 0,
                nonces.get(3), key);
        require(MessageCrypto.decryptReaction(conversation, keyId, device, operation, message, nonces.get(3),
                removed, key) == 0, "The removed reaction did not round-trip.");

        Models.WireMessage wire = new Models.WireMessage(message, clientMessage, device, user, 1,
                keyId, "TEXT", packet.nonce(), packet.ciphertext(), "2026-01-01T00:00:00Z", List.of(),
                packet.contextNonce(), packet.contextCiphertext());
        verifyRoomUpgrade(app, conversation, wire, packet);
    }

    private static void verifyRoomUpgrade(Context app, UUID conversation, Models.WireMessage wire,
            MessageCrypto.EncryptedPacket packet) throws Exception {
        String databaseName = "chat-interactions-test-" + UUID.randomUUID() + ".db";
        String account = wire.senderUserId.toString();
        String conversationId = conversation.toString();
        String clientId = wire.clientMessageId.toString();
        try {
            ChatLocalDatabase before = Room.databaseBuilder(app, ChatLocalDatabase.class, databaseName).build();
            try {
                SupportSQLiteDatabase raw = before.getOpenHelper().getWritableDatabase();
                migration("MIGRATION_5_6").migrate(raw);
                raw.execSQL("DROP TABLE attachment_uploads");
                raw.execSQL("INSERT INTO messages(accountId,messageId,conversationId,clientMessageId,senderDeviceId," +
                        "senderUserId,sequenceNumber,keyId,packetKind,nonce,ciphertext,createdAt,attachmentIdsJson) " +
                        "VALUES(?,?,?,?,?,?,1,?,'TEXT',?,?,?,'[]')", new Object[] {account, wire.id.toString(),
                        conversationId, clientId, wire.senderDeviceId.toString(), account, wire.keyId.toString(),
                        wire.nonce, wire.ciphertext, wire.createdAt});
                raw.execSQL("INSERT INTO message_outbox(accountId,clientMessageId,conversationId,senderDeviceId,senderUserId," +
                        "keyId,packetKind,nonce,ciphertext,createdAt,state) VALUES(?,?,?,?,?,?,'TEXT',?,?,?,'PENDING')",
                        new Object[] {account, clientId, conversationId, wire.senderDeviceId.toString(), account,
                                wire.keyId.toString(), wire.nonce, wire.ciphertext, wire.createdAt});
                raw.setVersion(6);
            } finally {
                before.close();
            }
            ChatLocalDatabase after = Room.databaseBuilder(app, ChatLocalDatabase.class, databaseName)
                    .addMigrations(migration("MIGRATION_6_7"), migration("MIGRATION_7_8"),
                            migration("MIGRATION_8_9"), migration("MIGRATION_9_10"),
                            migration("MIGRATION_10_11"), migration("MIGRATION_11_12")).build();
            try {
                MessageEntity stored = after.messageDao().getBySequence(account, conversationId, 1);
                MessageOutboxEntity pending = after.messageOutboxDao().get(account, clientId);
                require(stored != null && wire.ciphertext.equals(stored.ciphertext) && stored.contextNonce == null,
                        "Migration lost the existing message.");
                require(pending != null && wire.ciphertext.equals(pending.ciphertext) && pending.contextNonce == null,
                        "Migration lost the existing outbox packet.");

                after.messageDao().upsertAll(List.of(MessageEntity.fromWireMessage(account, conversationId, wire)));
                require(wire.contextCiphertext.equals(
                        after.messageDao().getBySequence(account, conversationId, 1).toWireMessage().contextCiphertext),
                        "Room lost the encrypted quote.");
                after.messageOutboxDao().delete(account, clientId);
                after.messageOutboxDao().insert(MessageOutboxEntity.fromPacket(account, conversation, wire.senderDeviceId,
                        wire.senderUserId, packet, wire.createdAt));
                require(packet.equals(after.messageOutboxDao().get(account, clientId).toPacket()),
                        "Outbox retry changed the encrypted quote.");
            } finally {
                after.close();
            }
        } finally {
            app.deleteDatabase(databaseName);
        }
    }

    private static Migration migration(String name) throws Exception {
        Field field = ChatLocalDatabase.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Migration) field.get(null);
    }

    private static void reject(CryptoOperation operation) throws Exception {
        try {
            operation.run();
        } catch (GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("An encrypted packet opened in the wrong context.");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private interface CryptoOperation {
        void run() throws Exception;
    }
}
