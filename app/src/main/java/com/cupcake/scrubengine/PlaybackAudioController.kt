package com.cupcake.scrubengine

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.util.Log

/** Independent audio output for playback; scrubbing and frame stepping stay silent. */
internal class PlaybackAudioController(context: Context) {
    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private var activeKey: String? = null
    private var generation = 0
    private var prepared = false
    private var shouldPlay = false
    private var unavailableKey: String? = null
    private var pendingSourceMs = 0L
    private var lastSyncMs = 0L
    private var lastSyncedSourceMs = -1L
    private var seekInFlight = false

    fun play(key: String, uri: Uri, sourceMs: Long) {
        val target = sourceMs.coerceAtLeast(0L)
        if (unavailableKey == key) return
        shouldPlay = true
        if (activeKey != key || player == null) {
            open(key, uri, target)
            return
        }
        pendingSourceMs = target
        val current = player ?: return
        if (!prepared) return
        try {
            if (current.isPlaying) return
            if (seekInFlight) {
                // The settled-playhead seek is still completing; the seek
                // callback will start audio from the aligned position.
                return
            }
            if (lastSyncedSourceMs >= 0L && kotlin.math.abs(lastSyncedSourceMs - target) <= 45L) {
                current.start()
                lastSyncMs = SystemClock.elapsedRealtime()
            } else {
                seekInFlight = true
                current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_SYNC_FAILED key=" + key, e)
        }
    }

    /**
     * Align the paused audio decoder with the settled video playhead.
     * Scrubbing remains silent; playback will start from this aligned position.
     */
    fun syncPaused(key: String, uri: Uri, sourceMs: Long) {
        val target = sourceMs.coerceAtLeast(0L)
        shouldPlay = false
        pendingSourceMs = target
        if (unavailableKey == key) return

        if (activeKey != key || player == null) {
            open(key, uri, target, startWhenReady = false)
            return
        }

        val current = player ?: return
        if (!prepared) return
        try {
            if (current.isPlaying) current.pause()
            seekInFlight = true
            current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            lastSyncMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "AUDIO_SYNC_PAUSED key=" + key + " sourceMs=" + target)
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_SYNC_PAUSED_FAILED key=" + key, e)
        }
    }

    private fun open(key: String, uri: Uri, sourceMs: Long, startWhenReady: Boolean = true) {
        releasePlayer()
        val token = ++generation
        activeKey = key
        unavailableKey = null
        shouldPlay = startWhenReady
        pendingSourceMs = sourceMs
        prepared = false
        seekInFlight = false
        lastSyncedSourceMs = -1L
        try {
            val next = MediaPlayer()
            player = next
            next.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            next.setOnPreparedListener { ready ->
                if (token != generation || ready !== player) return@setOnPreparedListener
                prepared = true
                try {
                    val targetMs = pendingSourceMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    seekInFlight = true
                    ready.seekTo(targetMs)
                    lastSyncMs = SystemClock.elapsedRealtime()
                    Log.i(TAG, "AUDIO_SEEK_REQUESTED key=" + key + " sourceMs=" + pendingSourceMs)
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AUDIO_PREPARE_SYNC_FAILED key=" + key, e)
                    releasePlayer()
                }
            }
            next.setOnSeekCompleteListener { completed ->
                if (token != generation || completed !== player) return@setOnSeekCompleteListener
                seekInFlight = false
                lastSyncedSourceMs = pendingSourceMs
                lastSyncMs = SystemClock.elapsedRealtime()
                if (shouldPlay) {
                    try {
                        if (!completed.isPlaying) completed.start()
                        Log.i(TAG, "AUDIO_SEEK_ALIGNED_START key=" + key + " sourceMs=" + lastSyncedSourceMs)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "AUDIO_START_AFTER_SEEK_FAILED key=" + key, e)
                    }
                } else {
                    Log.i(TAG, "AUDIO_SEEK_ALIGNED key=" + key + " sourceMs=" + lastSyncedSourceMs)
                }
            }
            next.setOnErrorListener { failed, what, extra ->
                if (token == generation && failed === player) {
                    Log.i(TAG, "AUDIO_UNAVAILABLE key=" + key + " what=" + what + " extra=" + extra)
                    unavailableKey = key
                    releasePlayer()
                }
                true
            }
            next.setDataSource(appContext, uri)
            next.prepareAsync()
        } catch (e: Exception) {
            Log.i(TAG, "AUDIO_UNAVAILABLE key=" + key + " reason=" + e.message)
            unavailableKey = key
            releasePlayer()
        }
    }

    fun pause() {
        shouldPlay = false
        try {
            if (prepared && player?.isPlaying == true) player?.pause()
        } catch (_: IllegalStateException) {}
    }

    fun release() {
        generation++
        shouldPlay = false
        releasePlayer()
    }

    private fun releasePlayer() {
        val old = player
        player = null
        activeKey = null
        prepared = false
        seekInFlight = false
        lastSyncedSourceMs = -1L
        shouldPlay = false
        try {
            old?.setOnPreparedListener(null)
            old?.setOnErrorListener(null)
            old?.release()
        } catch (_: Exception) {}
    }

    private companion object {
        const val TAG = "CupcakePlaybackAudio"
    }
}
