package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface FriendshipDao {
    @Query("SELECT * FROM friendships WHERE accountId = :accountId AND status = 'ACCEPTED' ORDER BY displayName COLLATE NOCASE, otherUserId")
    LiveData<List<FriendshipEntity>> observeFriends(String accountId);

    @Query("SELECT * FROM friendships WHERE accountId = :accountId AND status = 'PENDING' AND incomingRequest = 1 ORDER BY displayName COLLATE NOCASE, otherUserId")
    LiveData<List<FriendshipEntity>> observeIncomingRequests(String accountId);

    /** Synchronous query: call from a repository worker/executor, never from the UI thread. */
    @Query("SELECT * FROM friendships WHERE accountId = :accountId ORDER BY displayName COLLATE NOCASE, otherUserId")
    List<FriendshipEntity> getForAccount(String accountId);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertSnapshot(List<FriendshipEntity> friendships);

    @Query("DELETE FROM friendships WHERE accountId = :accountId")
    void deleteAllForAccount(String accountId);

    @Query("DELETE FROM friendships WHERE accountId = :accountId AND otherUserId = :friendId AND status = 'ACCEPTED'")
    void deleteAccepted(String accountId, String friendId);
}
