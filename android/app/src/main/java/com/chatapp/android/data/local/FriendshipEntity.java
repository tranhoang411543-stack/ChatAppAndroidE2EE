package com.chatapp.android.data.local;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Index;

import com.chatapp.android.model.Models;

import java.util.UUID;

/** Cached friend or incoming request. The server snapshot remains authoritative. */
@Entity(
        tableName = "friendships",
        primaryKeys = {"accountId", "otherUserId"},
        indices = {
                @Index(value = {"accountId", "status", "incomingRequest"}),
                @Index(value = {"accountId", "handle"})
        })
public final class FriendshipEntity {
    @NonNull public String accountId = "";
    @NonNull public String otherUserId = "";
    @NonNull public String handle = "";
    @NonNull public String displayName = "";
    @NonNull public String status = "";
    public boolean incomingRequest;
    public String snapshotAt;

    public FriendshipEntity() {
    }

    public static FriendshipEntity fromFriend(String accountId, Models.Friend friend, String snapshotAt) {
        if (friend == null || friend.userId == null) throw new IllegalArgumentException("Friend ID is required.");
        FriendshipEntity entity = new FriendshipEntity();
        entity.accountId = required(accountId, "accountId");
        entity.otherUserId = friend.userId.toString();
        entity.handle = friend.handle == null ? "" : friend.handle;
        entity.displayName = friend.displayName == null ? "" : friend.displayName;
        entity.status = friend.status == null ? "" : friend.status;
        entity.incomingRequest = friend.incomingRequest;
        entity.snapshotAt = snapshotAt;
        return entity;
    }

    public Models.Friend toFriend() {
        return new Models.Friend(
                UUID.fromString(otherUserId), handle, displayName, status, incomingRequest);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required.");
        return value.trim();
    }
}
