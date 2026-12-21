package com.chatapp.android.model;

import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/** Optional context carried inside an authenticated companion packet. */
public record MessageContext(Quote quote, boolean forwarded) {
    private static final int MAX_AUTHOR = 160;
    private static final int MAX_EXCERPT = 500;

    public static MessageContext reply(String author, String excerpt) {
        return reply(author, excerpt, null);
    }

    public static MessageContext reply(String author, String excerpt, ReplyTarget target) {
        return new MessageContext(new Quote(shorten(author, MAX_AUTHOR), shorten(excerpt, MAX_EXCERPT), target), false);
    }

    public String encode() throws JSONException {
        JSONObject data = new JSONObject();
        if (quote != null) {
            JSONObject quoted = new JSONObject().put("author", quote.author()).put("excerpt", quote.excerpt());
            if (quote.target() != null) {
                quoted.put("target", new JSONObject().put("messageId", quote.target().messageId().toString())
                        .put("sequenceNumber", quote.target().sequenceNumber()));
            }
            data.put("quote", quoted);
        }
        if (forwarded) data.put("forwarded", true);
        return data.toString();
    }

    public static MessageContext decode(String plaintext) throws JSONException {
        JSONObject data = new JSONObject(plaintext);
        JSONObject quote = data.optJSONObject("quote");
        if (quote == null) return new MessageContext(null, data.optBoolean("forwarded"));
        return new MessageContext(new Quote(shorten(quote.getString("author"), MAX_AUTHOR),
                shorten(quote.getString("excerpt"), MAX_EXCERPT), readReplyTarget(quote.optJSONObject("target"))),
                data.optBoolean("forwarded"));
    }

    private static ReplyTarget readReplyTarget(JSONObject target) {
        if (target == null) return null;
        try {
            return new ReplyTarget(UUID.fromString(target.optString("messageId")), target.optLong("sequenceNumber", 0));
        } catch (IllegalArgumentException invalidTarget) {
            return null;
        }
    }

    private static String shorten(String text, int limit) {
        String clean = text.trim();
        if (clean.codePointCount(0, clean.length()) <= limit) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, limit - 1)) + "…";
    }

    public record Quote(String author, String excerpt, ReplyTarget target) {
        public Quote(String author, String excerpt) { this(author, excerpt, null); }
    }

    public record ReplyTarget(UUID messageId, long sequenceNumber) {
        public ReplyTarget {
            if (messageId == null || sequenceNumber < 1) throw new IllegalArgumentException("Invalid reply target.");
        }

        public boolean matches(Models.WireMessage message) {
            return sequenceNumber == message.sequenceNumber && messageId.equals(message.id);
        }
    }
}
