package com.chatapp.android.test;

import android.content.Context;
import com.chatapp.android.crypto.AttachmentCrypto;
import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.MessageCrypto;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.crypto.KeyAgreement;
import org.json.JSONArray;
import org.json.JSONObject;

/** Verifies the same public test vector as the Node demo client. */
final class UnifiedChatFixture {
    private UnifiedChatFixture() {}

    static void verify(Context testContext) throws Exception {
        JSONObject fixture;
        try (InputStream input = testContext.getAssets().open("unified_chat_fixture.json")) {
            fixture = new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        JSONObject a = fixture.getJSONObject("a"), b = fixture.getJSONObject("b");
        byte[] aPublic = read(a, "spki"), bPublic = read(b, "spki"), salt = read(fixture, "salt");
        UUID conversation = id(fixture, "conversation"), keyId = id(fixture, "keyId");
        UUID aId = id(fixture, "aId"), bId = id(fixture, "bId"), device = id(fixture, "deviceId");
        UUID message = id(fixture, "messageId"), attachment = id(fixture, "attachmentId");
        byte[] first = MessageCrypto.directKey(secret(a, bPublic), salt, conversation, keyId, aId, aPublic, bId, bPublic);
        byte[] second = MessageCrypto.directKey(secret(b, aPublic), salt, conversation, keyId, bId, bPublic, aId, aPublic);
        require(Arrays.equals(read(fixture, "key"), first) && Arrays.equals(first, second), "Direct ECDH/HKDF differs.");
        JSONObject text = fixture.getJSONObject("text");
        MessageCrypto.EncryptedPacket encrypted = MessageCrypto.encrypt(conversation, keyId, device, message,
                null, fixture.getString("plainText"), text.getString("nonce"), first);
        require(encrypted.ciphertext().equals(text.getString("ciphertext")), "Android/Node text encryption differs.");
        String plain = MessageCrypto.decrypt(conversation, keyId, device, message, "TEXT", List.of(),
                encrypted.nonce(), encrypted.ciphertext(), second);
        require(plain.equals(fixture.getString("plainText")), "Direct chat text failed to decrypt.");
        JSONArray chunks = fixture.getJSONArray("chunks");
        for (int index = 0; index < chunks.length(); index++) {
            JSONObject chunk = chunks.getJSONObject(index);
            byte[] wire = read(chunk, "wire");
            require(Arrays.equals(read(chunk, "plain"),
                    AttachmentCrypto.decryptChunk(second, conversation, keyId, device, attachment, index, wire)),
                    "Android could not authenticate a Node attachment chunk.");
            try {
                AttachmentCrypto.decryptChunk(second, conversation, keyId, device, attachment, index + 1, wire);
                throw new AssertionError("A chunk authenticated at the wrong index.");
            } catch (java.security.GeneralSecurityException expected) {
                // The index forms part of the authenticated data.
            }
        }
    }

    private static byte[] secret(JSONObject own, byte[] peer) throws Exception {
        KeyAgreement exchange = KeyAgreement.getInstance("ECDH");
        exchange.init(KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(read(own, "pkcs8"))));
        exchange.doPhase(MessageCrypto.decodeEcPublicKey(peer), true);
        return exchange.generateSecret();
    }

    private static byte[] read(JSONObject object, String field) throws Exception {
        return Base64Url.decode(object.getString(field));
    }

    private static UUID id(JSONObject object, String field) throws Exception {
        return UUID.fromString(object.getString(field));
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
