package com.safeher.app.data

import androidx.room.*

@Dao
interface QueuedSosDao {
    @Insert
    suspend fun insert(entity: QueuedSosEntity): Long

    @Query("SELECT * FROM queued_sos ORDER BY capturedAtEpochMs ASC")
    suspend fun getAll(): List<QueuedSosEntity>

    @Query("SELECT COUNT(*) FROM queued_sos")
    suspend fun count(): Int

    @Query("DELETE FROM queued_sos WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Int>)
}
