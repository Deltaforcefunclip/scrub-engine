package com.cupcake.scrubengine

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Independent audio output; video starts only after audio seek and playback progress. */
internal class PlaybackAudioController(
    context: Context,
    private val onDiagnostic: (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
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
    private var audioStartRequestedAtMs = 0L
    private var audioStartTargetMs = 0L
    private var audioStartPolls = 0
    private var lastDriftCheckWallMs = 0L
    private var lastDriftResyncWallMs = 0L
    private var driftCandidateSign = 0
    private var driftCandidateCount = 0

    private val audioStartPoll = object : Runnable {
        override fun run() {
            if (!shouldPlay) return
            val current = player
            if (!prepared || current == null) { notifyPlaybackReady(); return }
            val now = SystemClock.elapsedRealtime()
            val position = try { current.currentPosition.toLong() } catch (_: Exception) { -1L }
            val advanced = position >= audioStartTargetMs + AUDIO_PROGRESS_CONFIRM_MS
            val timedOut = now - audioStartRequestedAtMs >= AUDIO_START_TIMEOUT_MS
            audioStartPolls++
            if (advanced || timedOut) {
                diagnostic("AUDIO_START_" + (if (advanced) "CONFIRMED" else "TIMEOUT") +
                    " target=" + audioStartTargetMs + "ms position=" + position +
                    "ms delta=" + (position - audioStartTargetMs) + "ms wait=" +
                    (now - audioStartRequestedAtMs) + "ms polls=" + audioStartPolls)
                notifyPlaybackReady()
            } else {
                handler.postDelayed(this, AUDIO_POLL_INTERVAL_MS)
            }
        }
    }

    fun play(key: String, uri: Uri, sourceMs: Long, onStarted: (() -> Unit)? = null) {
        val target = sourceMs.coerceAtLeast(0L)
        pendingSourceMs = target
        pendingStartCallback = onStarted
        shouldPlay = true
        handler.removeCallbacks(audioStartPoll)
        audioStartPolls = 0
        diagnostic("AUDIO_PLAY_REQUEST key=" + key + " target=" + target + "ms")
        if (unavailableKey == key) { notifyPlaybackReady(); return }
        if (activeKey != key || player == null) { open(key, uri, target, startWhenReady = true); return }
        val current = player ?: run { notifyPlaybackReady(); return }
        if (!prepared) return
        try {
            if (current.isPlaying) current.pause()
            if (seekInFlight && kotlin.math.abs(seekTargetSourceMs - target) <= 45L) return
            seekTargetSourceMs = target
            seekInFlight = true
            current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            diagnostic("AUDIO_SEEK_REQUEST key=" + key + " target=" + target + "ms reason=play")
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_PLAY_SYNC_FAILED key=" + key, e)
            diagnostic("AUDIO_PLAY_SYNC_FAILED target=" + target + "ms")
            notifyPlaybackReady()
        }
    }

    /**
     * Reconcile the independent MediaPlayer clock with the source PTS of each
     * presented video frame. MediaPlayer can drift after a long playback run;
     * without periodic correction that offset persists until the next restart.
     */
    fun syncToVideoPosition(key: String, sourceMs: Long) {
        if (!shouldPlay || !prepared || activeKey != key || seekInFlight) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDriftCheckWallMs < AUDIO_DRIFT_CHECK_INTERVAL_MS) return
        lastDriftCheckWallMs = now
        val current = player ?: return
        if (!current.isPlaying) return
        val audioPosition = try { current.currentPosition.toLong() } catch (_: Exception) { -1L }
        if (audioPosition < 0L) return
        val target = sourceMs.coerceAtLeast(0L)
        val drift = audioPosition - target
        val sign = if (drift > 0L) 1 else -1
        if (kotlin.math.abs(drift) < AUDIO_DRIFT_THRESHOLD_MS) {
            driftCandidateSign = 0
            driftCandidateCount = 0
            return
        }
        if (sign == driftCandidateSign) driftCandidateCount++ else {
            driftCandidateSign = sign
            driftCandidateCount = 1
        }
        if (driftCandidateCount < AUDIO_DRIFT_CONFIRM_SAMPLES) return
        if (now - lastDriftResyncWallMs < AUDIO_DRIFT_RESYNC_COOLDOWN_MS) return
        try {
            seekTargetSourceMs = target
            seekInFlight = true
            lastDriftResyncWallMs = now
            driftCandidateSign = 0
            driftCandidateCount = 0
            diagnostic("AUDIO_DRIFT_RESYNC_REQUEST target=" + target + "ms audio=" +
                audioPosition + "ms drift=" + drift + "ms confirmed=" + AUDIO_DRIFT_CONFIRM_SAMPLES)
            current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_DRIFT_RESYNC_FAILED key=" + key, e)
            diagnostic("AUDIO_DRIFT_RESYNC_FAILED target=" + target + "ms")
        }
    }

    fun syncPaused(key: String, uri: Uri, sourceMs: Long) {
        val target = sourceMs.coerceAtLeast(0L)
        shouldPlay = false
        pendingStartCallback = null
        handler.removeCallbacks(audioStartPoll)
        pendingSourceMs = target
        if (unavailableKey == key) return
        if (activeKey != key || player == null) { open(key, uri, target, startWhenReady = false); return }
        val current = player ?: return
        if (!prepared) return
        try {
            if (current.isPlaying) current.pause()
            seekTargetSourceMs = target
            seekInFlight = true
            current.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            diagnostic("AUDIO_SYNC_PAUSED key=" + key + " target=" + target + "ms")
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_SYNC_PAUSED_FAILED key=" + key, e)
            diagnostic("AUDIO_SYNC_PAUSED_FAILED target=" + target + "ms")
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
        lastDriftCheckWallMs = 0L
        lastDriftResyncWallMs = 0L
        driftCandidateSign = 0
        driftCandidateCount = 0
        try {
            val next = MediaPlayer()
            player = next
            next.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
            next.setOnPreparedListener { ready ->
                if (token != generation || ready !== player) return@setOnPreparedListener
                prepared = true
                try {
                    val target = pendingSourceMs.coerceAtLeast(0L)
                    seekTargetSourceMs = target
                    seekInFlight = true
                    ready.seekTo(target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    diagnostic("AUDIO_SEEK_REQUEST key=" + key + " target=" + target + "ms reason=prepared")
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AUDIO_PREPARE_SYNC_FAILED key=" + key, e)
                    failAndContinue(key)
                }
            }
            next.setOnSeekCompleteListener { completed ->
                if (token != generation || completed !== player) return@setOnSeekCompleteListener
                seekInFlight = false
                lastSyncedSourceMs = seekTargetSourceMs
                val position = try { completed.currentPosition.toLong() } catch (_: Exception) { -1L }
                diagnostic("AUDIO_SEEK_COMPLETE target=" + lastSyncedSourceMs + "ms position=" +
                    position + "ms shouldPlay=" + shouldPlay)
                if (shouldPlay) {
                    if (completed.isPlaying) {
                        diagnostic("AUDIO_RESYNC_COMPLETE target=" + lastSyncedSourceMs +
                            "ms position=" + position + "ms")
                    } else {
                        startAudioAndWaitForProgress(key, completed)
                    }
                }
            }
            next.setOnErrorListener { failed, what, extra ->
                if (token == generation && failed === player) {
                    diagnostic("AUDIO_UNAVAILABLE key=" + key + " what=" + what + " extra=" + extra)
                    failAndContinue(key)
                }
                true
            }
            next.setDataSource(appContext, uri)
            next.prepareAsync()
        } catch (e: Exception) {
            diagnostic("AUDIO_UNAVAILABLE key=" + key + " reason=" + e.message)
            failAndContinue(key)
        }
    }

    private fun startAudioAndWaitForProgress(key: String, current: MediaPlayer) {
        try {
            if (!current.isPlaying) current.start()
            audioStartTargetMs = seekTargetSourceMs.coerceAtLeast(0L)
            audioStartRequestedAtMs = SystemClock.elapsedRealtime()
            audioStartPolls = 0
            diagnostic("AUDIO_START_REQUEST key=" + key + " target=" + audioStartTargetMs +
                "ms position=" + current.currentPosition + "ms")
            // MediaPlayer.start() is the audio clock hand-off. Waiting for
            // currentPosition to advance by 120ms makes video visibly trail
            // audio, and currentPosition updates are coarse/device-dependent.
            handler.removeCallbacks(audioStartPoll)
            notifyPlaybackReady()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AUDIO_START_AFTER_SEEK_FAILED key=" + key, e)
            diagnostic("AUDIO_START_FAILED key=" + key + " reason=" + e.message)
            notifyPlaybackReady()
        }
    }

    private fun failAndContinue(key: String) {
        unavailableKey = key
        val callback = pendingStartCallback
        pendingStartCallback = null
        handler.removeCallbacks(audioStartPoll)
        releasePlayer()
        callback?.invoke()
    }

    private fun diagnostic(message: String) {
        Log.i(TAG, message)
        onDiagnostic(message)
    }

    private fun notifyPlaybackReady() {
        handler.removeCallbacks(audioStartPoll)
        val callback = pendingStartCallback
        pendingStartCallback = null
        callback?.invoke()
    }

    fun pause() {
        shouldPlay = false
        pendingStartCallback = null
        handler.removeCallbacks(audioStartPoll)
        try { if (prepared && player?.isPlaying == true) player?.pause() }
        catch (_: IllegalStateException) {}
    }

    fun release() {
        generation++
        shouldPlay = false
        pendingStartCallback = null
        handler.removeCallbacks(audioStartPoll)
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
        lastDriftCheckWallMs = 0L
        lastDriftResyncWallMs = 0L
        driftCandidateSign = 0
        driftCandidateCount = 0
        shouldPlay = false
        handler.removeCallbacks(audioStartPoll)
        try {
            old?.setOnPreparedListener(null)
            old?.setOnSeekCompleteListener(null)
            old?.setOnErrorListener(null)
            old?.release()
        } catch (_: Exception) {}
    }

    private companion object {
        const val TAG = "CupcakePlaybackAudio"
        const val AUDIO_PROGRESS_CONFIRM_MS = 0L
        const val AUDIO_START_TIMEOUT_MS = 0L
        const val AUDIO_POLL_INTERVAL_MS = 25L
        const val AUDIO_DRIFT_CHECK_INTERVAL_MS = 500L
        const val AUDIO_DRIFT_THRESHOLD_MS = 450L
        const val AUDIO_DRIFT_CONFIRM_SAMPLES = 3
        const val AUDIO_DRIFT_RESYNC_COOLDOWN_MS = 4000L
    }
}
