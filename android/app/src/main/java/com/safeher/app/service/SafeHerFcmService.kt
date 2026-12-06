package com.safeher.app.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.safeher.app.MainActivity
import com.safeher.app.R
import com.safeher.app.SafeHerApp
import com.safeher.app.data.AuthTokenStore
import com.safeher.app.network.DeviceTokenRequest
import com.safeher.app.network.RetrofitClient
import com.safeher.app.network.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SafeHerFcmService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val title = message.notification?.title ?: message.data["title"] ?: "SafeHer+ Alert"
        val body = message.notification?.body ?: message.data["body"] ?: "New safety update received"
        val eventType = message.data["type"] ?: "DEFAULT"

        val channelId = when (eventType) {
            "EMERGENCY" -> SafeHerApp.CHANNEL_EMERGENCY
            "RISK_ALERT" -> SafeHerApp.CHANNEL_SAFETY
            "JOURNEY_DEVIATION" -> SafeHerApp.CHANNEL_JOURNEY
            else -> SafeHerApp.CHANNEL_SAFETY
        }

        // Tap opens MainActivity with deep-link extras
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("EXTRA_EVENT_TYPE", eventType)
            putExtra("EXTRA_ALERT_ID", message.data["alert_id"])
            putExtra("EXTRA_JOURNEY_ID", message.data["journey_id"])
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            System.currentTimeMillis().toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(if (eventType == "EMERGENCY") NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .build()

        runCatching {
            NotificationManagerCompat.from(this).notify(System.currentTimeMillis().toInt(), notification)
        }
    }

    override fun onNewToken(token: String) {
        Log.i("SafeHerFcmService", "New FCM token received: $token")
        // Cache token locally
        getSharedPreferences("fcm_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("fcm_token", token)
            .apply()

        // Register token with backend if authenticated
        CoroutineScope(Dispatchers.IO).launch {
            val bearer = Session.token ?: AuthTokenStore.load(applicationContext)
            if (!bearer.isNullOrBlank()) {
                runCatching {
                    RetrofitClient.api.registerDeviceToken("Bearer $bearer", DeviceTokenRequest(token))
                }.onFailure {
                    // Fallback to legacy endpoint if present
                    runCatching { RetrofitClient.api.registerDevice("Bearer $bearer", DeviceTokenRequest(token)) }
                }
            }
        }
    }
}
