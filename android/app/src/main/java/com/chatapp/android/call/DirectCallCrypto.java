package com.chatapp.android.call;

import com.chatapp.android.crypto.Base64Url;
import com.chatapp.android.crypto.HkdfSha256;
import com.chatapp.android.crypto.MessageCrypto;
import com.chatapp.android.model.Models;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;

/** Authenticates the SDP, including its DTLS fingerprint and ICE candidates, with the verified direct-chat key. */
public final class DirectCallCrypto {
    public enum Signal { OFFER, ANSWER }

    public record Binding(UUID callId, UUID conversationId, UUID keyId, UUID caller, UUID callee, Models.CallMedia media) {
        static Binding forInvitation(Models.DirectCall call) {
            return new Binding(call.id(), call.conversationId(), call.keyId(),
                    call.callerUserId(), call.calleeUserId(), call.media());
        }
    }

    private static final byte[] DOMAIN = "chatapp|direct-call|1".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_SIGNAL_BYTES = 49152;
    private static final int NONCE_BYTES = MessageCrypto.GCM_NONCE_BYTES;
    private static final int TAG_BYTES = MessageCrypto.GCM_TAG_BITS / 8;

    private DirectCallCrypto() {}

    public static String seal(Binding binding, Signal signal, UUID senderDevice, String sdp, byte[] chatKey)
            throws GeneralSecurityException {
        byte[] payload = sdp.getBytes(StandardCharsets.UTF_8);
        if (payload.length == 0 || payload.length > MAX_SIGNAL_BYTES - NONCE_BYTES - TAG_BYTES) {
            throw new GeneralSecurityException("Invalid SDP size.");
        }
        byte[] aad = associatedData(binding, signal, senderDevice);
        byte[] key = derive(chatKey, binding.callId(), aad);
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            byte[] encrypted = MessageCrypto.aesGcmEncrypt(key, nonce, aad, payload);
            return Base64Url.encode(ByteBuffer.allocate(NONCE_BYTES + encrypted.length).put(nonce).put(encrypted).array());
        } finally {
            Arrays.fill(key, (byte) 0);
            Arrays.fill(payload, (byte) 0);
        }
    }

    public static String open(Binding binding, Signal signal, UUID senderDevice, String envelope, byte[] chatKey)
            throws GeneralSecurityException {
        if (envelope == null || envelope.length() > 65536) throw new GeneralSecurityException("Invalid call signal.");
        byte[] packet = Base64Url.decode(envelope);
        if (packet.length <= NONCE_BYTES + TAG_BYTES || packet.length > MAX_SIGNAL_BYTES) {
            throw new GeneralSecurityException("Invalid call signal size.");
        }
        byte[] aad = associatedData(binding, signal, senderDevice);
        byte[] key = derive(chatKey, binding.callId(), aad);
        try {
            byte[] decrypted = MessageCrypto.aesGcmDecrypt(key, Arrays.copyOf(packet, NONCE_BYTES), aad,
                    Arrays.copyOfRange(packet, NONCE_BYTES, packet.length));
            try {
                return new String(decrypted, StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(decrypted, (byte) 0);
            }
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static byte[] derive(byte[] chatKey, UUID callId, byte[] aad) throws GeneralSecurityException {
        return HkdfSha256.derive(chatKey, appendUuid(ByteBuffer.allocate(16), callId).array(),
                aad, MessageCrypto.AES_KEY_BYTES);
    }

    private static byte[] associatedData(Binding binding, Signal signal, UUID senderDevice) {
        ByteBuffer aad = ByteBuffer.allocate(DOMAIN.length + 2 + 6 * 16).put(DOMAIN)
                .put((byte) (binding.media() == Models.CallMedia.VIDEO ? 2 : 1))
                .put((byte) (signal == Signal.OFFER ? 1 : 2));
        appendUuid(aad, binding.callId());
        appendUuid(aad, binding.conversationId());
        appendUuid(aad, binding.keyId());
        appendUuid(aad, binding.caller());
        appendUuid(aad, binding.callee());
        return appendUuid(aad, senderDevice).array();
    }

    private static ByteBuffer appendUuid(ByteBuffer buffer, UUID id) {
        return buffer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }
}
