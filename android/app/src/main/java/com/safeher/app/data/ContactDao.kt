package com.safeher.app.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts WHERE pendingDelete = 0 ORDER BY priority ASC, id ASC")
    fun observeAll(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts WHERE pendingDelete = 0 ORDER BY priority ASC, id ASC")
    suspend fun getAllActive(): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE pendingDelete = 0 AND isSelected = 1 ORDER BY priority ASC, id ASC")
    suspend fun getSelectedActive(): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE normalizedPhone = :normalized AND pendingDelete = 0 LIMIT 1")
    suspend fun findByNormalizedPhone(normalized: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE remoteId = :remoteId LIMIT 1")
    suspend fun findByRemoteId(remoteId: Int): ContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(contact: ContactEntity): Long

    @Update
    suspend fun update(contact: ContactEntity)

    @Query("UPDATE contacts SET isSelected = :selected, isSynced = 0, updatedAtEpochMs = :ts WHERE id = :id")
    suspend fun updateSelection(id: Int, selected: Boolean, ts: Long = System.currentTimeMillis())

    @Query("UPDATE contacts SET isSelected = :selected, isSynced = 0, updatedAtEpochMs = :ts WHERE pendingDelete = 0")
    suspend fun updateAllSelection(selected: Boolean, ts: Long = System.currentTimeMillis())

    @Query("SELECT * FROM contacts WHERE isSynced = 0 AND pendingDelete = 0")
    suspend fun getUnsynced(): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE pendingDelete = 1")
    suspend fun getPendingDeletes(): List<ContactEntity>

    @Delete
    suspend fun delete(contact: ContactEntity)

    @Query("DELETE FROM contacts")
    suspend fun clearAll()
}
