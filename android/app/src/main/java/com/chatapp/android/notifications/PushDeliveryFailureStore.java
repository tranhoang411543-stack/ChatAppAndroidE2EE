package com.chatapp.android.notifications;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Keeps only message/account IDs for failures that could not be reported with an expired session. */
final class PushDeliveryFailureStore {
    private static final String PREFERENCES = "pending_push_delivery_failures";
    private static final String KEY = "entries";
    private static final int MAX_ENTRIES = 200;

    static final class Entry {
        final UUID messageId;
        final String accountId;

        Entry(UUID messageId, String accountId) {
            this.messageId = messageId;
            this.accountId = accountId;
        }
    }

    private PushDeliveryFailureStore() {}

    static synchronized void record(Context context, UUID messageId, String accountId) {
        JSONArray current = read(context);
        JSONArray next = new JSONArray();
        for (int index = 0; index < current.length(); index++) {
            JSONObject item = current.optJSONObject(index);
            if (item == null || messageId.toString().equals(item.optString("messageId"))) continue;
            next.put(item);
        }
        JSONObject entry = new JSONObject();
        try {
            entry.put("messageId", messageId.toString());
            entry.put("accountId", accountId);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        next.put(entry);
        while (next.length() > MAX_ENTRIES) {
            JSONArray bounded = new JSONArray();
            for (int index = 1; index < next.length(); index++) bounded.put(next.opt(index));
            next = bounded;
        }
        preferences(context).edit().putString(KEY, next.toString()).commit();
    }

    static synchronized List<Entry> forAccount(Context context, String accountId) {
        JSONArray current = read(context);
        List<Entry> entries = new ArrayList<>();
        for (int index = 0; index < current.length(); index++) {
            JSONObject item = current.optJSONObject(index);
            if (item == null || !accountId.equals(item.optString("accountId"))) continue;
            try {
                entries.add(new Entry(UUID.fromString(item.getString("messageId")), accountId));
            } catch (JSONException | IllegalArgumentException ignored) {
                // Skip malformed local state rather than sending untrusted values to the API.
            }
        }
        return entries;
    }

    static synchronized void remove(Context context, UUID messageId) {
        JSONArray current = read(context);
        JSONArray next = new JSONArray();
        for (int index = 0; index < current.length(); index++) {
            JSONObject item = current.optJSONObject(index);
            if (item != null && !messageId.toString().equals(item.optString("messageId"))) next.put(item);
        }
        preferences(context).edit().putString(KEY, next.toString()).commit();
    }

    private static JSONArray read(Context context) {
        try {
            return new JSONArray(preferences(context).getString(KEY, "[]"));
        } catch (JSONException ignored) {
            return new JSONArray();
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }
}
