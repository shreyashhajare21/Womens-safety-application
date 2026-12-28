package com.safeher.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A GPS fix captured while there was no data connection to reach the
 * backend. GPS itself doesn't need internet — only the network call does
 * — so we keep logging fixes locally and drain this queue as soon as
 * connectivity returns (see LocationSyncWorker). In the meantime, the most
 * recent fixes are also sent directly to emergency contacts via SMS
 * (see SmsFallbackSender), which only needs cellular signal, not data.
 */
@Entity(tableName = "queued_locations")
data class QueuedLocationEntity(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val lat: Double,
    val lng: Double,
    val capturedAtEpochMs: Long,
    val sentViaSms: Boolean = false,
    val accuracyM: Float? = null,
    val speedMps: Double = 0.0,
    val clientId: String = "",
    val sharingSessionId: String? = null
)
