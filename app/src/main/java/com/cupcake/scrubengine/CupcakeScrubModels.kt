package com.cupcake.scrubengine

import android.content.Context
import android.net.Uri
import android.view.Surface

enum class ScrubMode(val nativeValue: Int, val label: String) {
    FAST_SWIPE(0, "SWAP CEPAT"),
    NORMAL_DRAG(1, "GESER NORMAL"),
    SLOW_DRAG(2, "GESER PELAN"),
    SETTLE_EXACT(3, "PRESISI")
}

data class VideoClipInfo(
    val clipId: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDeg: Int,
    val fps: Float,
    val frameDeltaMs: Long
)

data class ScrubFrameResult(
    val clipId: String,
    val mode: ScrubMode,
    val success: Boolean,
    val targetMs: Long,
    val renderedPtsMs: Long,
    val decodeMs: Float,
    val usedFlush: Boolean,
    val isEos: Boolean,
    val framesSkipped: Int,
    val aborted: Boolean,
    val dedupSkipped: Boolean,
    val serial: Long,
    val cacheHit: Boolean = false,
    val cachedCount: Int = 0,
    val switchedClip: Boolean = false,
    val clipSwitchMs: Float = 0f,
    val timelinePosMs: Long = -1L,
    val clipSegmentId: String = ""
)

data class FrameStepResult(
    val clipId: String,
    val direction: Int,
    val success: Boolean,
    val renderedPtsMs: Long,
    val decodeMs: Float,
    val usedFlush: Boolean,
    val isEos: Boolean,
    val framesSkipped: Int,
    val cacheHit: Boolean = false,
    val cachedCount: Int = 0,
    val switchedClip: Boolean = false,
    val clipSwitchMs: Float = 0f,
    val workerQueueMs: Float = 0f,
    val nativeWallMs: Float = 0f,
    val mainCallbackWaitMs: Float = 0f,
    val decoderInputWaitMs: Float = 0f,
    val decoderOutputWaitMs: Float = 0f,
    val decoderReleaseMs: Float = 0f,
    val decoderRenderMs: Float = 0f,
    val decoderOutputTimeouts: Int = 0,
    val decoderInputBufferMs: Float = 0f,
    val decoderSampleReadMs: Float = 0f,
    val decoderQueueInputMs: Float = 0f,
    val decoderExtractorAdvanceMs: Float = 0f,
    val decoderCacheCopyMs: Float = 0f,
    val decoderInputStatus: Int = -999,
    val decoderOutputStatus: Int = -999,
    val decoderQueuedBuffers: Int = 0,
    val decoderDequeuedBuffers: Int = 0,
    val decoderLastQueuedPtsUs: Long = -1L,
    val decoderExtractorSamplePtsUs: Long = -1L,
    val decoderResumeRequests: Int = 0,
    val decoderResumeAttempts: Int = 0,
    val decoderResumeSuccess: Int = 0,
    val decoderResumeFailures: Int = 0,
    val decoderResumeTargetUs: Long = -1L,
    val decoderResumeFirstOutputPtsUs: Long = -1L,
    val decoderResumeFirstEligiblePtsUs: Long = -1L,
    val presentedAtNs: Long = 0L,
    val decodedFrames: Int = 0,
    val playbackReadyDepth: Int = 0,
    val playbackQueueUnderflows: Long = 0L,
    val playbackPreparedFrames: Long = 0L,
    val playbackPresentedFrames: Long = 0L
)

data class TimelineClip(
    val id: String,
    val sourceKey: String,
    val uri: Uri,
    val displayName: String,
    val sourceDurationMs: Long,
    val sourceInMs: Long,
    val sourceOutMs: Long,
    val width: Int,
    val height: Int,
    val rotationDeg: Int,
    val fps: Float,
    val frameDeltaMs: Long
) {
    val timelineDurationMs: Long
        get() = (sourceOutMs - sourceInMs).coerceAtLeast(1L)
}

data class ClipPlacement(
    val clip: TimelineClip,
    val index: Int,
    val timelineStartMs: Long,
    val timelineEndMs: Long
)

data class OverlayItem(
    val id: String,
    val text: String,
    val startMs: Long,
    val durationMs: Long
) {
    val endMs: Long
        get() = startMs + durationMs
}

interface CupcakeScrubEngine {
    fun attachSurface(surface: Surface, onAttached: ((Boolean) -> Unit)? = null)
    fun detachSurface()
    fun detachSurfaceBlocking(timeoutMs: Long = 600L)
    fun scrubClip(
        context: Context,
        clipSegmentId: String,
        sourceKey: String,
        uri: Uri,
        sourceOffsetMs: Long,
        timelinePosMs: Long,
        mode: ScrubMode,
        forceFlush: Boolean = false,
        direction: Int = 0,
        onClipInfo: ((VideoClipInfo) -> Unit)? = null,
        onFrameRendered: ((ScrubFrameResult) -> Unit)? = null
    )
    fun stepFrameInClip(
        context: Context,
        sourceKey: String,
        uri: Uri,
        direction: Int,
        fallbackSourceMs: Long,
        onClipInfo: ((VideoClipInfo) -> Unit)? = null,
        onWorkerComplete: ((FrameStepResult) -> Unit)? = null,
        onResult: (FrameStepResult) -> Unit
    )
    fun closeClip()
    fun release()
}
