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
    private var seekCorrectionAttempts = 0
    private var audioStartBaselineMs = -1L
    private var pendingStartCallback: (() -> Unit)? = null
    private var audioStartRequestedAtMs = 0L
    private var audioStartTargetMs = 0L
    private var audioStartPolls = 0
    private var lastDriftCheckWallMs = 0L
    // MediaPlayer.currentPosition is millisecond-valued and may update in coarse
    // bursts. Extrapolate between observations using the monotonic clock so the
    // video scheduler does not wait for a quantized position jump on every frame.
    private var audioClockBasePositionMs = -1L
    private var audioClockBaseNs = 0L
    private var audioClockAwaitingFirstAdvance = false
    private var audioClockStartPositionMs = -1L
    private var lastClockDiagnosticWallMs = 0L
    private var clockSampleCalls = 0L
    private var clockRawUpdates = 0L
    private var clockCapHits = 0L
    private var lastClockRawMs = -1L

    private val audioStartPoll = object : Runnable {
        override fun run() {
            if (!shouldPlay) return
            val current = player
            if (!prepared || current == null) { notifyPlaybackReady(); return }
            val now = SystemClock.elapsedRealtime()
            val position = try { current.currentPosition.toLong() } catch (_: Exception) { -1L }
            audioStartPolls++

            // Never seek a running MediaPlayer to repair a startup lag.
            // On the test device, seekTo() while audio is playing can replay a
            // short segment even when seek-complete reports the requested target.
            // Keep the audio stream continuous and let the existing audio gate
            // wait for its clock to catch up; record the anomaly for diagnosis.
            val startLag = audioStartTargetMs - position
            if (position >= 0L &&
                startLag > AUDIO_SEEK_CORRECTION_THRESHOLD_MS &&
                now - audioStartRequestedAtMs >= AUDIO_START_CORRECTION_GRACE_MS &&
                audioStartPolls == 1) {
                diagnostic("AUDIO_START_LAG_OBSERVED target=" + audioStartTargetMs +
                    "ms position=" + position + "ms lag=" + startLag +
                    "ms action=keep_audio_continuous")
            }

            val advanced = audioStartBaselineMs >= 0L &&
                position >= audioStartBaselineMs + AUDIO_PROGRESS_CONFIRM_MS
            val timedOut = now - audioStartRequestedAtMs >= AUDIO_START_TIMEOUT_MS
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
            if (seekInFlight && kotlin.math.abs(seekTargetSourceMs - target) <= 45L) {
                diagnostic("AUDIO_START_WAIT_EXISTING_SEEK target=" + target + "ms")
                return
            }

            val currentPosition = current.currentPosition.toLong()
            val positionDelta = currentPosition - target

            // syncPaused() already seeks to the exact landing position after a
            // scrub/step, or deliberately retains a paused head within tolerance.
            // Repeating that seek at Play creates a second decoder reposition on
            // some devices; seek-complete can report the target, then start()
            // exposes the older decoder head. Reuse the verified paused position
            // instead of issuing a redundant play_rearm seek.
            if (!seekInFlight && lastSyncedSourceMs == target &&
                currentPosition >= 0L &&
                kotlin.math.abs(positionDelta) <= AUDIO_REUSE_POSITION_TOLERANCE_MS) {
                diagnostic("AUDIO_PLAY_REUSE_PAUSED target=" + target +
                    "ms position=" + currentPosition + "ms delta=" +
                    positionDelta + "ms action=start_without_reseek")
                startAudioAndWaitForProgress(key, current)
                return
            }

            seekTargetSourceMs = target
            seekCorrectionAttempts = 0
            seekInFlight = true
            seekClosest(current, target)
            diagnostic("AUDIO_SEEK_REQUEST key=" + key + " target=" + target +
                "ms reason=play_rearm delta=" + positionDelta + "ms")
        } catch (e: IllegalStateException) {
            seekInFlight = false
            Log.w(TAG, "AUDIO_PLAY_SYNC_FAILED key=" + key, e)
            diagnostic("AUDIO_PLAY_SYNC_FAILED target=" + target + "ms")
            notifyPlaybackReady()
        }
    }

    /**
     * Observe audio/video clock drift without seeking the audio stream.
     * Playback audio is continuous: correcting small timing differences with
     * MediaPlayer.seekTo() can create audible repeated fragments.
     *
     * The next playback pacing stage will use the audio clock to schedule video
     * frames; this observer is intentionally diagnostic-only.
     */
    /** Current MediaPlayer position is the master; interpolate at most 30ms. */
    fun clockPositionMs(): Long {
        if (!shouldPlay || !prepared) return -1L
        val current = player ?: return -1L
        return try {
            if (!current.isPlaying) return -1L
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val rawMs = current.currentPosition.toLong().coerceAtLeast(0L)
            clockSampleCalls++
            if (rawMs != lastClockRawMs) { clockRawUpdates++; lastClockRawMs = rawMs }
            // Wait for actual MediaPlayer movement; never extrapolate from the Play tap.
            if (audioClockAwaitingFirstAdvance) {
                if (audioClockStartPositionMs >= 0L && rawMs > audioClockStartPositionMs) {
                    audioClockAwaitingFirstAdvance = false
                    audioClockBasePositionMs = rawMs
                    audioClockBaseNs = nowNs
                    diagnostic("AUDIO_CLOCK_ANCHORED raw=" + rawMs + "ms startBaseline=" + audioClockStartPositionMs + "ms")
                } else {
                    val wall = SystemClock.elapsedRealtime()
                    if (wall - lastClockDiagnosticWallMs >= AUDIO_CLOCK_DIAGNOSTIC_INTERVAL_MS) {
                        lastClockDiagnosticWallMs = wall
                        diagnostic("AUDIO_CLOCK_STATS calls=" + clockSampleCalls + " rawUpdates=" + clockRawUpdates +
                            " rawLagHits=" + clockCapHits + " raw=" + rawMs + "ms estimated=" + rawMs +
                            "ms used=" + rawMs + "ms lead=0ms mode=waiting_audio_motion")
                    }
                    return rawMs
                }
            }
            // Raw position remains authoritative; interpolate only a tiny window
            // between MediaPlayer millisecond updates.
            if (audioClockBasePositionMs < 0L || audioClockBaseNs == 0L || rawMs != audioClockBasePositionMs) {
                audioClockBasePositionMs = rawMs
                audioClockBaseNs = nowNs
            }
            val estimatedMs = audioClockBasePositionMs + ((nowNs - audioClockBaseNs).coerceAtLeast(0L) / 1_000_000L)
            val clockMs = maxOf(rawMs, minOf(estimatedMs, rawMs + AUDIO_CLOCK_MAX_LEAD_MS))
            val leadMs = (clockMs - rawMs).coerceAtLeast(0L)
            if (leadMs >= AUDIO_CLOCK_MAX_LEAD_MS) clockCapHits++
            val wall = SystemClock.elapsedRealtime()
            if (wall - lastClockDiagnosticWallMs >= AUDIO_CLOCK_DIAGNOSTIC_INTERVAL_MS) {
                lastClockDiagnosticWallMs = wall
                diagnostic("AUDIO_CLOCK_STATS calls=" + clockSampleCalls + " rawUpdates=" + clockRawUpdates +
                    " rawLagHits=" + clockCapHits + " raw=" + rawMs + "ms estimated=" + estimatedMs +
                    "ms used=" + clockMs + "ms lead=" + leadMs + "ms mode=raw_audio_capped")
            }
            clockMs
        } catch (_: IllegalStateException) { -1L }
    }

    fun syncToVideoPosition(key: String, sourceMs: Long) {
        if (!shouldPlay || !prepared || activeKey != key || seekInFlight) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDriftCheckWallMs < AUDIO_DRIFT_CHECK_INTERVAL_MS) return
        lastDriftCheckWallMs = now
        val current = player ?: return
        if (!current.isPlaying) return
        val audioPosition = try { current.currentPosition.toLong() } catch (_: Exception) { -1L }
        if (audioPosition < 0L) return
        val drift = audioPosition - sourceMs.coerceAtLeast(0L)
        diagnostic("AUDIO_VIDEO_CLOCK drift=" + drift + "ms audio=" + audioPosition +
            "ms video=" + sourceMs + "ms action=observe_only")
    }

    fun syncPaused(key: String, uri: Uri, sourceMs: Long) {
        val target = sourceMs.coerceAtLeast(0L)
        shouldPlay = false
        audioClockBasePositionMs = -1L
        audioClockBaseNs = 0L
        audioClockAwaitingFirstAdvance = false
        audioClockStartPositionMs = -1L
        audioStartBaselineMs = -1L
        pendingStartCallback = null
        handler.removeCallbacks(audioStartPoll)
        pendingSourceMs = target
        if (unavailableKey == key) return
        if (activeKey != key || player == null) { open(key, uri, target, startWhenReady = false); return }
        val current = player ?: return
        if (!prepared) return
        try {
            if (current.isPlaying) current.pause()
            val currentPosition = current.currentPosition.toLong().coerceAtLeast(0L)
            val positionDelta = kotlin.math.abs(currentPosition - target)

            // A pause commonly leaves the audio head a fraction of a frame ahead
            // of the last video PTS. Rewinding MediaPlayer to that older PTS can
            // replay a tiny audio fragment on the next Resume. Retain the paused
            // audio head when it is already close; only seek for a real mismatch
            // (for example, after an exact scrub landing).
            if (positionDelta <= AUDIO_REUSE_POSITION_TOLERANCE_MS) {
                seekTargetSourceMs = target
                seekInFlight = false
                lastSyncedSourceMs = target
                diagnostic("AUDIO_SYNC_PAUSED_RETAIN key=" + key + " target=" + target +
                    "ms position=" + currentPosition + "ms delta=" + positionDelta +
                    "ms action=retain_no_seek")
                return
            }

            seekTargetSourceMs = target
            seekInFlight = true
            seekClosest(current, target)
            diagnostic("AUDIO_SYNC_PAUSED_SEEK key=" + key + " target=" + target +
                "ms position=" + currentPosition + "ms delta=" + positionDelta +
                "ms action=seek")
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
                    seekCorrectionAttempts = 0
                    seekInFlight = true
                    seekClosest(ready, target)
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
                val target = lastSyncedSourceMs.coerceAtLeast(0L)
                val seekErrorMs = if (position >= 0L) target - position else 0L
                // Some devices report seek completion while still exposing an older position.
                // Retry once when audio is substantially behind before releasing video.
                if (shouldPlay && position >= 0L &&
                    seekErrorMs > AUDIO_SEEK_CORRECTION_THRESHOLD_MS &&
                    seekCorrectionAttempts < AUDIO_SEEK_CORRECTION_MAX_ATTEMPTS) {
                    seekCorrectionAttempts++
                    seekInFlight = true
                    diagnostic("AUDIO_SEEK_CORRECT attempt=" + seekCorrectionAttempts +
                        " target=" + target + "ms position=" + position +
                        "ms lag=" + seekErrorMs + "ms")
                    try {
                        seekClosest(completed, target)
                        return@setOnSeekCompleteListener
                    } catch (_: IllegalStateException) {
                        seekInFlight = false
                    }
                }
                diagnostic("AUDIO_SEEK_COMPLETE target=" + target + "ms position=" +
                    position + "ms error=" + seekErrorMs + "ms shouldPlay=" + shouldPlay)
                if (shouldPlay) {
                    if (completed.isPlaying) {
                        diagnostic("AUDIO_RESYNC_COMPLETE target=" + lastSyncedSourceMs +
                            "ms position=" + position + "ms")
                        // A running stream must not be paused/restarted here.
                        startAudioAndWaitForProgress(key, completed)
                    } else {
                        // MediaPlayer can report the requested seek position in
                        // OnSeekComplete, then briefly expose the previous decoder
                        // head if start() is called immediately. Verify the paused
                        // position once more before allowing audio to run.
                        confirmPausedSeekBeforeStart(key, completed, token, target)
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

    private fun confirmPausedSeekBeforeStart(
        key: String,
        current: MediaPlayer,
        token: Int,
        targetMs: Long
    ) {
        handler.postDelayed({
            if (token != generation || current !== player || !shouldPlay ||
                activeKey != key || seekTargetSourceMs != targetMs) return@postDelayed
            if (current.isPlaying) {
                startAudioAndWaitForProgress(key, current)
                return@postDelayed
            }
            val position = try { current.currentPosition.toLong() } catch (_: Exception) { -1L }
            val lag = targetMs - position
            if (position >= 0L && lag > AUDIO_SEEK_CORRECTION_THRESHOLD_MS &&
                seekCorrectionAttempts < AUDIO_SEEK_CORRECTION_MAX_ATTEMPTS) {
                seekCorrectionAttempts++
                seekInFlight = true
                diagnostic("AUDIO_PRESTART_RESEEK attempt=" + seekCorrectionAttempts +
                    " target=" + targetMs + "ms position=" + position +
                    "ms lag=" + lag + "ms action=retry_while_paused")
                try {
                    seekClosest(current, targetMs)
                    return@postDelayed
                } catch (_: IllegalStateException) {
                    seekInFlight = false
                }
            }
            diagnostic("AUDIO_PRESTART_CHECK target=" + targetMs + "ms position=" +
                position + "ms lag=" + lag + "ms")
            startAudioAndWaitForProgress(key, current)
        }, AUDIO_PRESTART_VERIFY_DELAY_MS)
    }

    // The legacy seekTo(int) uses the previous sync sample. On this device that
    // can make MediaPlayer jump back to an earlier GOP when start() follows a
    // paused seek, despite currentPosition reporting the requested target.
    // API 26+ supports an explicit closest-sync seek; minSdk is 29.
    private fun seekClosest(current: MediaPlayer, targetMs: Long) {
        current.seekTo(targetMs.coerceAtLeast(0L), MediaPlayer.SEEK_CLOSEST)
    }

    private fun startAudioAndWaitForProgress(key: String, current: MediaPlayer) {
        try {
            if (!current.isPlaying) current.start()
            val startPosition = current.currentPosition.toLong().coerceAtLeast(0L)
            audioStartBaselineMs = startPosition
            audioClockBasePositionMs = -1L
            audioClockBaseNs = 0L
            audioClockStartPositionMs = startPosition
            audioClockAwaitingFirstAdvance = true
            lastClockRawMs = startPosition
            lastClockDiagnosticWallMs = 0L
            audioStartTargetMs = seekTargetSourceMs.coerceAtLeast(0L)
            audioStartRequestedAtMs = SystemClock.elapsedRealtime()
            audioStartPolls = 0
            diagnostic("AUDIO_START_REQUEST key=" + key + " target=" + audioStartTargetMs +
                "ms position=" + startPosition + "ms seekError=" +
                (audioStartTargetMs - startPosition) + "ms")
            // Confirm a small amount of real audio-clock progress before video starts.
            handler.removeCallbacks(audioStartPoll)
            handler.postDelayed(audioStartPoll, AUDIO_POLL_INTERVAL_MS)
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
        audioClockBasePositionMs = -1L
        audioClockBaseNs = 0L
        audioClockAwaitingFirstAdvance = false
        audioClockStartPositionMs = -1L
        audioStartBaselineMs = -1L
        pendingStartCallback = null
        handler.removeCallbacks(audioStartPoll)
        try {
            val current = player
            if (prepared && current != null) {
                val wasPlaying = current.isPlaying
                val position = current.currentPosition.toLong()
                if (wasPlaying) current.pause()
                diagnostic("AUDIO_PAUSE_CAPTURE position=" + position +
                    "ms wasPlaying=" + wasPlaying + " action=pause_without_seek")
            }
        } catch (_: IllegalStateException) {}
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
        audioClockBasePositionMs = -1L
        audioClockBaseNs = 0L
        audioClockAwaitingFirstAdvance = false
        audioClockStartPositionMs = -1L
        audioStartBaselineMs = -1L
        lastClockDiagnosticWallMs = 0L
        clockSampleCalls = 0L
        clockRawUpdates = 0L
        clockCapHits = 0L
        lastClockRawMs = -1L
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
        const val AUDIO_PROGRESS_CONFIRM_MS = 35L
        const val AUDIO_PRESTART_VERIFY_DELAY_MS = 45L
        const val AUDIO_START_TIMEOUT_MS = 240L
        const val AUDIO_START_CORRECTION_GRACE_MS = 50L
        const val AUDIO_SEEK_CORRECTION_THRESHOLD_MS = 120L
        const val AUDIO_SEEK_CORRECTION_MAX_ATTEMPTS = 1
        const val AUDIO_POLL_INTERVAL_MS = 25L
        const val AUDIO_DRIFT_CHECK_INTERVAL_MS = 500L
        const val AUDIO_REUSE_POSITION_TOLERANCE_MS = 45L
        const val AUDIO_CLOCK_DIAGNOSTIC_INTERVAL_MS = 500L
        const val AUDIO_CLOCK_DIAGNOSTIC_THRESHOLD_MS = 15L
        const val AUDIO_CLOCK_MAX_LEAD_MS = 30L
    }
}
