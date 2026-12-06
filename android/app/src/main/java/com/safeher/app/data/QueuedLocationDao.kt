package com.safeher.app.data

import androidx.room.*

@Dao
interface QueuedLocationDao {
    @Insert
    suspend fun insert(entity: QueuedLocationEntity): Long

    @Query("SELECT * FROM queued_locations ORDER BY capturedAtEpochMs ASC")
    suspend fun getAll(): List<QueuedLocationEntity>

    @Query("SELECT COUNT(*) FROM queued_locations")
    suspend fun count(): Int

    @Delete
    suspend fun delete(entity: QueuedLocationEntity)

    @Query("DELETE FROM queued_locations WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Int>)
}
