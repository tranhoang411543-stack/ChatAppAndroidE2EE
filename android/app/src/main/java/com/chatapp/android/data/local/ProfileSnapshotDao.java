package com.chatapp.android.data.local;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Query;
import androidx.room.Upsert;

@Dao
public interface ProfileSnapshotDao {
    @Query("SELECT * FROM profile_cache WHERE accountId = :accountId LIMIT 1")
    LiveData<ProfileSnapshotEntity> observeForAccount(String accountId);

    /** Synchronous query: call from a repository worker/executor, never from the UI thread. */
    @Query("SELECT * FROM profile_cache WHERE accountId = :accountId LIMIT 1")
    ProfileSnapshotEntity getForAccount(String accountId);

    @Upsert
    void upsert(ProfileSnapshotEntity profile);

    @Query("DELETE FROM profile_cache WHERE accountId = :accountId")
    void deleteForAccount(String accountId);
}
