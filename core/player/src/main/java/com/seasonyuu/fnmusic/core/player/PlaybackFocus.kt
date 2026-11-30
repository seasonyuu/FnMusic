package com.seasonyuu.fnmusic.core.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/** The mixed player owns focus once; neither decode slot participates in platform focus. */
internal class PlaybackFocus(
    private val context: Context,
    private val pause: () -> Unit,
    private val onSuppressionChanged: (Boolean) -> Unit,
) : AutoCloseable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var held = false
    var suppressed = false
        private set
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change ->
            if (held) when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> suppress(true)
                AudioManager.AUDIOFOCUS_GAIN -> suppress(false)
            }
        }, Handler(Looper.getMainLooper()))
        .build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (held && intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }
    init {
        ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    fun acquire(): Boolean {
        if (!held) held = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return held
    }
    private fun suppress(value: Boolean) {
        if (suppressed != value) { suppressed = value; onSuppressionChanged(value) }
    }
    fun abandon() {
        val wasHeld = held
        held = false; suppressed = false
        if (wasHeld) audio.abandonAudioFocusRequest(request)
    }
    override fun close() { abandon(); context.unregisterReceiver(noisy) }
}
