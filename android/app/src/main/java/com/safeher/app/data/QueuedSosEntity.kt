package com.safeher.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * An auto-SOS the risk engine raised while there was no data connection.
 * It has already gone out via SMS to emergency contacts in the moment
 * (see SmsFallbackSender) — this row exists so the *backend* also learns
 * about it (for the incident history / admin dashboard / model
 * retraining) once connectivity returns (see LocationSyncWorker).
 */
@Entity(tableName = "queued_sos")
data class QueuedSosEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val lat: Double?,
    val lng: Double?,
    val reason: String,
    val riskScore: Double,
    val capturedAtEpochMs: Long
)
