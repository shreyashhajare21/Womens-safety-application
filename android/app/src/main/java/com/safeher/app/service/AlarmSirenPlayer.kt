package com.safeher.app.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.safeher.app.data.GuardianState

/**
 * Reliable alarm siren helper using USAGE_ALARM + ToneGenerator fallback so
 * emergency alerts remain audible even when ringtone/media volume is muted
 * or when running on emulators lacking default alarm ringtones.
 */
object AlarmSirenPlayer {

    private const val TAG = "AlarmSirenPlayer"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var toneGenerator: ToneGenerator? = null
    private var toneRunnable: Runnable? = null
    private var autoStopRunnable: Runnable? = null

    @Synchronized
    fun startSiren(context: Context, durationMs: Long = 12_000L) {
        stop()
        GuardianState.setSirenPlaying(true)

        var startedMedia = false
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

            if (uri != null) {
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(context.applicationContext, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                mediaPlayer = player
                startedMedia = true
                Log.i(TAG, "Started MediaPlayer alarm siren via USAGE_ALARM")
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaPlayer alarm failed, falling back to ToneGenerator: ${e.message}")
            runCatching { mediaPlayer?.release() }
            mediaPlayer = null
        }

        if (!startedMedia) {
            startToneLoop()
        }

        if (durationMs > 0L) {
            autoStopRunnable = Runnable { stop() }.also {
                mainHandler.postDelayed(it, durationMs)
            }
        }
    }

    /** Short audible cue played when a 15-second countdown begins. */
    @Synchronized
    fun playWarningCue() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 450)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 650L)
        }.onFailure {
            Log.w(TAG, "Warning cue failed: ${it.message}")
        }
    }

    private fun startToneLoop() {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            toneGenerator = tg
            val loop = object : Runnable {
                override fun run() {
                    if (toneGenerator == null) return
                    runCatching { tg.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 450) }
                    mainHandler.postDelayed(this, 650L)
                }
            }
            toneRunnable = loop
            mainHandler.post(loop)
            Log.i(TAG, "Started ToneGenerator STREAM_ALARM siren loop")
        }.onFailure {
            Log.e(TAG, "ToneGenerator fallback failed: ${it.message}")
            GuardianState.setSirenPlaying(false)
        }
    }

    @Synchronized
    fun stop() {
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        toneRunnable?.let { mainHandler.removeCallbacks(it) }
        toneRunnable = null

        runCatching {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        mediaPlayer = null

        runCatching {
            toneGenerator?.stopTone()
            toneGenerator?.release()
        }
        toneGenerator = null

        GuardianState.setSirenPlaying(false)
    }
}
