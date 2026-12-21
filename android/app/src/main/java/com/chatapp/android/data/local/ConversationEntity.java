package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

import com.chatapp.android.model.Models;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Account-scoped server snapshot metadata for one conversation. Contains no decrypted message text. */
@Entity(
        tableName = "conversations",
        primaryKeys = {"accountId", "conversationId"},
        indices = {@Index(value = {"accountId", "latestActivityAt"})})
public final class ConversationEntity {
    @NonNull public String accountId = "";
    @NonNull public String conversationId = "";
    @NonNull public String type = "";
    public String title;
    public String groupAvatarId;
    public String ownerUserId;
    public String keyId;
    @NonNull public String status = "";
    public boolean keyReady;
    public boolean keySetupRequired;
    @NonNull public String memberUserIdsJson = "[]";
    @NonNull public String memberDisplayNamesJson = "{}";
    public long latestSequence;
    @ColumnInfo(defaultValue = "0") public boolean notificationsMuted;
    public Long clearedThroughSequence;
    @ColumnInfo(defaultValue = "0") public long settingsVersion;
    @ColumnInfo(defaultValue = "0") public long readThroughSequence;
    @ColumnInfo(defaultValue = "0") public long pendingReadThroughSequence;
    @ColumnInfo(defaultValue = "0") public long unreadCount;
    public String latestActivityAt;
    public String snapshotAt;

    public ConversationEntity() {
    }

    public static ConversationEntity fromConversation(
            String accountId, Models.Conversation conversation, String snapshotAt) {
        if (conversation == null || conversation.id == null) {
            throw new IllegalArgumentException("Conversation and ID are required.");
        }
        ConversationEntity entity = new ConversationEntity();
        entity.accountId = required(accountId, "accountId");
        entity.conversationId = conversation.id.toString();
        entity.type = conversation.type == null ? "" : conversation.type;
        entity.title = conversation.title;
        entity.groupAvatarId = conversation.groupAvatarId;
        entity.ownerUserId = conversation.ownerUserId == null ? null : conversation.ownerUserId.toString();
        entity.keyId = conversation.keyId == null ? null : conversation.keyId.toString();
        entity.status = conversation.status == null ? "" : conversation.status;
        entity.keyReady = conversation.keyReady;
        entity.keySetupRequired = conversation.keySetupRequired;
        entity.memberUserIdsJson = encodeIds(conversation.memberUserIds);
        entity.memberDisplayNamesJson = encodeNames(conversation.memberDisplayNames);
        entity.latestSequence = conversation.latestMessage == null
                ? conversation.latestSequence : conversation.latestMessage.sequenceNumber;
        entity.latestActivityAt = conversation.latestMessage == null
                ? snapshotAt
                : conversation.latestMessage.createdAt;
        entity.snapshotAt = snapshotAt;
        entity.applySettings(conversation.settings);
        entity.unreadCount = conversation.unreadCount;
        return entity;
    }

    /** Combines this cached metadata row with the separately cached encrypted latest wire message. */
    public Models.Conversation toConversation(Models.WireMessage latestMessage) {
        return new Models.Conversation(
                UUID.fromString(conversationId),
                type,
                title,
                ownerUserId == null ? null : UUID.fromString(ownerUserId),
                keyId == null ? null : UUID.fromString(keyId),
                status,
                keyReady,
                keySetupRequired,
                decodeIds(memberUserIdsJson),
                decodeNames(memberDisplayNamesJson),
                latestSequence,
                latestMessage,
                groupAvatarId,
                settings(),
                effectiveReadThroughSequence() >= latestSequence ? 0 : unreadCount);
    }

    public Models.ConversationSettings settings() {
        return new Models.ConversationSettings(notificationsMuted, clearedThroughSequence, settingsVersion,
                readThroughSequence);
    }

    public void applySettings(Models.ConversationSettings settings) {
        notificationsMuted = settings.notificationsMuted();
        clearedThroughSequence = settings.clearedThroughSequence();
        settingsVersion = settings.version();
        readThroughSequence = Math.max(readThroughSequence, settings.readThroughSequence());
    }

    public long acknowledgedReadThroughSequence() {
        return Math.max(readThroughSequence, clearedThroughSequence == null ? 0 : clearedThroughSequence);
    }

    long effectiveReadThroughSequence() {
        return Math.max(acknowledgedReadThroughSequence(), pendingReadThroughSequence);
    }

    private static String encodeIds(List<UUID> ids) {
        JSONArray array = new JSONArray();
        if (ids != null) {
            for (UUID id : ids) if (id != null) array.put(id.toString());
        }
        return array.toString();
    }

    private static String encodeNames(Map<UUID, String> names) {
        JSONObject object = new JSONObject();
        if (names != null) {
            for (Map.Entry<UUID, String> entry : names.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                try {
                    object.put(entry.getKey().toString(), entry.getValue());
                } catch (JSONException exception) {
                    throw new IllegalArgumentException("Could not encode conversation member names.", exception);
                }
            }
        }
        return object.toString();
    }

    private static List<UUID> decodeIds(String json) {
        ArrayList<UUID> ids = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < array.length(); i++) ids.add(UUID.fromString(array.getString(i)));
            return ids;
        } catch (JSONException | IllegalArgumentException exception) {
            return List.of();
        }
    }

    private static Map<UUID, String> decodeNames(String json) {
        LinkedHashMap<UUID, String> names = new LinkedHashMap<>();
        try {
            JSONObject object = new JSONObject(json == null ? "{}" : json);
            var keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = object.optString(key, null);
                if (value != null) names.put(UUID.fromString(key), value);
            }
            return names;
        } catch (JSONException | IllegalArgumentException exception) {
            return Map.of();
        }
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }
}
