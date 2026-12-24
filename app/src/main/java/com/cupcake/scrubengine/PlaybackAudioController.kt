package com.cupcake.scrubengine

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.util.Log

/** Independent audio output; playback starts only after the settled seek is complete. */
internal class PlaybackAudioController(context: Context) {
    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private var activeKey: String? = null
    private var generation = 0
    private var prepared = false
    private var shouldPlay = false
    private var unavailableKey: String? = null
    private var pendingSourceMs = 0L
    private var seekTargetSourceMs = -1L
    private var lastSyncedSourceMs = -1L
    private var seekInFlight = false
    private var pendingStartCallback: (() -> Unit)? = null

    fun play(key: String, uri: Uri, sourceMs: Long, onStarted: (() -> Unit)? = null) {
        val target = sourceMs.coerceAtLeast(0L)
        pendingSourceMs = target
        pendingStartCallback = onStarted
        shouldPlay = true

        if (unavailableKey == key) {
            notifyPlaybackReady()
            return
        }
        if (activeKey != key || player == null) {
            open(key, uri, target, startWhenReady = true)
            return
        }

        val current = player ?: run { notifyPlaybackReady(); return }
        if (!prepared) return
        try {
            if (current.isPlaying) {
                notifyPlaybackReady()
                return
            }
            if (seekInFlight) {
                if (kotlin.math.abs(seekTargetSourceMs - target) > 45L) {
                    seekTargetSourceMs = target
                    current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
                return
            }
            if (lastSyncedSourceMs >= 0L &&
                kotlin.math.abs(lastSyncedSourceMs - target) <= 45L
            ) {
                current.start()
                notifyPlaybackReady()
            } else {
                seekTargetSourceMs = target
                seekInFlight = true
                current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_PLAY_SYNC_FAILED key=" + key, e)
            notifyPlaybackReady()
        }
    }

    /** Align audio while paused; playback remains silent until play() is called. */
    fun syncPaused(key: String, uri: Uri, sourceMs: Long) {
        val target = sourceMs.coerceAtLeast(0L)
        shouldPlay = false
        pendingStartCallback = null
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
            seekTargetSourceMs = target
            seekInFlight = true
            current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            Log.i(TAG, "AUDIO_SYNC_PAUSED key=" + key + " sourceMs=" + target)
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_SYNC_PAUSED_FAILED key=" + key, e)
        }
    }

    private fun open(key: String, uri: Uri, sourceMs: Long, startWhenReady: Boolean) {
        releasePlayer()
        val token = ++generation
        activeKey = key
        unavailableKey = null
        shouldPlay = startWhenReady
        pendingSourceMs = sourceMs
        seekTargetSourceMs = -1L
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
                    val target = pendingSourceMs.coerceAtLeast(0L)
                    seekTargetSourceMs = target
                    seekInFlight = true
                    ready.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    Log.i(TAG, "AUDIO_SEEK_REQUESTED key=" + key + " sourceMs=" + target)
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AUDIO_PREPARE_SYNC_FAILED key=" + key, e)
                    failAndContinue(key)
                }
            }
            next.setOnSeekCompleteListener { completed ->
                if (token != generation || completed !== player) return@setOnSeekCompleteListener
                seekInFlight = false
                lastSyncedSourceMs = seekTargetSourceMs
                if (shouldPlay) {
                    try {
                        if (!completed.isPlaying) completed.start()
                        Log.i(TAG, "AUDIO_SEEK_ALIGNED_START key=" + key +
                            " sourceMs=" + lastSyncedSourceMs)
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "AUDIO_START_AFTER_SEEK_FAILED key=" + key, e)
                    }
                    notifyPlaybackReady()
                } else {
                    Log.i(TAG, "AUDIO_SEEK_ALIGNED key=" + key +
                        " sourceMs=" + lastSyncedSourceMs)
                }
            }
            next.setOnErrorListener { failed, what, extra ->
                if (token == generation && failed === player) {
                    Log.i(TAG, "AUDIO_UNAVAILABLE key=" + key +
                        " what=" + what + " extra=" + extra)
                    failAndContinue(key)
                }
                true
            }
            next.setDataSource(appContext, uri)
            next.prepareAsync()
        } catch (e: Exception) {
            Log.i(TAG, "AUDIO_UNAVAILABLE key=" + key + " reason=" + e.message)
            failAndContinue(key)
        }
    }

    private fun failAndContinue(key: String) {
        unavailableKey = key
        val callback = pendingStartCallback
        pendingStartCallback = null
        releasePlayer()
        callback?.invoke()
    }

    private fun notifyPlaybackReady() {
        val callback = pendingStartCallback
        pendingStartCallback = null
        callback?.invoke()
    }

    fun pause() {
        shouldPlay = false
        pendingStartCallback = null
        try {
            if (prepared && player?.isPlaying == true) player?.pause()
        } catch (_: IllegalStateException) {}
    }

    fun release() {
        generation++
        shouldPlay = false
        pendingStartCallback = null
        releasePlayer()
    }

    private fun releasePlayer() {
        val old = player
        player = null
        activeKey = null
        prepared = false
        seekInFlight = false
        seekTargetSourceMs = -1L
        lastSyncedSourceMs = -1L
        shouldPlay = false
        try {
            old?.setOnPreparedListener(null)
            old?.setOnSeekCompleteListener(null)
            old?.setOnErrorListener(null)
            old?.release()
        } catch (_: Exception) {}
    }

    private companion object {
        const val TAG = "CupcakePlaybackAudio"
    }
}
