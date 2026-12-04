package com.example.crimsonvoice.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.core.content.ContextCompat

/**
 * Coordinates Android AudioManager focus changes and ACTION_AUDIO_BECOMING_NOISY
 * with Rust's `android_pause_requested` AtomicBool and Kotlin session transport state.
 */
class AndroidAudioFocusController(
    private val context: Context,
    private val engineBridge: VocalEngineBridge,
    private val onSystemPauseRequested: () -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    private var noisyReceiverRegistered = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                engineBridge.setAndroidPauseRequested(true)
                onSystemPauseRequested()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                engineBridge.setAndroidPauseRequested(false)
            }
        }
    }

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener(focusChangeListener)
        .build()

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                engineBridge.setAndroidPauseRequested(true)
                onSystemPauseRequested()
            }
        }
    }

    fun requestFocusForPlayback(): Boolean {
        registerNoisyReceiverIfNeeded()
        val result = audioManager.requestAudioFocus(focusRequest)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        engineBridge.setAndroidPauseRequested(!granted)
        return granted
    }

    fun abandonFocus() {
        engineBridge.setAndroidPauseRequested(true)
        audioManager.abandonAudioFocusRequest(focusRequest)
        unregisterNoisyReceiverIfNeeded()
    }

    private fun registerNoisyReceiverIfNeeded() {
        if (noisyReceiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(
            context,
            becomingNoisyReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiverIfNeeded() {
        if (!noisyReceiverRegistered) return
        runCatching { context.unregisterReceiver(becomingNoisyReceiver) }
        noisyReceiverRegistered = false
    }
}
