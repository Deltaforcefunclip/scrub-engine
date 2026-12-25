package com.cupcake.scrubengine

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class NativeScrubEngine : CupcakeScrubEngine {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CupcakeNativeScrubWorker").apply { priority = Thread.MAX_PRIORITY }
    }
    private val frameThread = HandlerThread("CupcakeFrameCb").apply { start() }
    private val frameHandler = Handler(frameThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val handleLock = Any()
    @Volatile private var liveHandle: Long = 0L

    private var nativeHandle: Long = 0L
    private var workerSurface: Surface? = null
    private var pfd: ParcelFileDescriptor? = null
    private var activeClipId: String = ""
    private var activeUri: Uri? = null
    private var cachedClipInfo: VideoClipInfo? = null
    private val infoBuffer = LongArray(6)
    private val scrubStatsBuffer = LongArray(9)
    private val stepStatsBuffer = LongArray(38)
    private val playbackNeedsWarmup = AtomicBoolean(true)

    private data class PendingScrubRequest(
        val appContext: Context,
        val clipSegmentId: String,
        val sourceKey: String,
        val uri: Uri,
        val targetSourceMs: Long,
        val timelinePosMs: Long,
        val mode: ScrubMode,
        val forceFlush: Boolean,
        val direction: Int,
        val serial: Long,
        val onClipInfo: ((VideoClipInfo) -> Unit)?
    )

    private val pendingScrub = AtomicReference<PendingScrubRequest?>(null)
    private val scrubSerial = AtomicLong(0L)
    private val isScrubDraining = AtomicBoolean(false)
    @Volatile private var scrubCallback: ((ScrubFrameResult) -> Unit)? = null

    companion object {
        private const val TAG = "CupcakeScrubEngine"

        init {
            System.loadLibrary("cupcake_scrub_engine")
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeOpen(
        handle: Long, fd: Int, offset: Long, length: Long, outInfo: LongArray
    ): Boolean
    private external fun nativeAttachSurface(handle: Long, surface: Surface): Boolean
    private external fun nativeDetachSurface(handle: Long)
    private external fun nativeScrubTo(
        handle: Long, targetUs: Long, mode: Int, direction: Int, serial: Long, forceFlush: Boolean, outStats: LongArray
    ): Boolean
    private external fun nativeUpdateLatestSerial(handle: Long, serial: Long)
    private external fun nativeOnFrameAvailable(handle: Long)
    private external fun nativeStepFrame(
        handle: Long, direction: Int, requestSerial: Long, outStats: LongArray
    ): Boolean

    // Direction 4 prepares decoder output into the GL-owner ready queue.
    // Direction 5 presents one queued texture without doing decoder work.
    private var playbackOriginSerial = -1L

    private fun nativePlaybackPresent(handle: Long, serial: Long, sourceMs: Long, outStats: LongArray): Boolean {
        // Anchor every new playback session to the selected timeline source PTS.
        // Do not let a stale native lastPtsUs from an earlier scrub/step choose it.
        if (playbackOriginSerial != serial) {
            nativeMarkNeedsResync(handle, sourceMs.coerceAtLeast(0L) * 1000L)
            playbackOriginSerial = serial
        }
        if (playbackNeedsWarmup.compareAndSet(true, false)) {
            val warmupStats = LongArray(38).also { it[0] = -1L }
            nativeStepFrame(handle, 4, serial, warmupStats)
        }
        outStats.fill(0L)
        outStats[0] = -1L
        return nativeStepFrame(handle, 5, serial, outStats)
    }

    private fun nativePlaybackPrepare(handle: Long, serial: Long) {
        if (serial != scrubSerial.get()) return
        val prepareStats = LongArray(38).also { it[0] = -1L }
        nativeStepFrame(handle, 4, serial, prepareStats)
    }
    private external fun nativeMarkNeedsResync(handle: Long, sourceUs: Long)
    private external fun nativeGetPresentationDiagnostics(handle: Long, outStats: LongArray)
    private external fun nativeCloseClip(handle: Long)
    private external fun nativeDestroy(handle: Long)

    @Suppress("unused")
    private fun createDecoderSurfaceTexture(oesTexId: Int): SurfaceTexture {
        val st = SurfaceTexture(oesTexId)
        st.setOnFrameAvailableListener({
            synchronized(handleLock) {
                if (liveHandle != 0L) {
                    nativeOnFrameAvailable(liveHandle)
                }
            }
        }, frameHandler)
        return st
    }

    private fun ensureHandleLocked(): Long {
        if (nativeHandle == 0L) {
            val created = nativeCreate()
            nativeHandle = created
            synchronized(handleLock) { liveHandle = created }
        }
        return nativeHandle
    }

    private fun notifyLatestSerial(serial: Long) {
        synchronized(handleLock) {
            if (liveHandle != 0L) nativeUpdateLatestSerial(liveHandle, serial)
        }
    }

    override fun attachSurface(surface: Surface, onAttached: ((Boolean) -> Unit)?) {
        worker.execute {
            workerSurface = surface
            val ok = if (surface.isValid) {
                nativeAttachSurface(ensureHandleLocked(), surface)
            } else false
            onAttached?.let { cb -> mainHandler.post { cb(ok) } }
        }
    }

    override fun detachSurface() {
        cancelPendingScrub()
        worker.execute {
            workerSurface = null
            if (nativeHandle != 0L) nativeDetachSurface(nativeHandle)
        }
    }

    override fun detachSurfaceBlocking(timeoutMs: Long) {
        cancelPendingScrub()
        val latch = CountDownLatch(1)
        try {
            worker.execute {
                try {
                    workerSurface = null
                    if (nativeHandle != 0L) nativeDetachSurface(nativeHandle)
                } finally {
                    latch.countDown()
                }
            }
            val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!completed) {
                Log.e(TAG, "SURFACE_DETACH_TIMEOUT timeoutMs=$timeoutMs; native detach remains queued on the owner worker")
            }
        } catch (e: Exception) {
            Log.e(TAG, "SURFACE_DETACH_FAILED err=${e.message}", e)
        }
    }

    private fun switchSourceLocked(
        appContext: Context,
        sourceKey: String,
        uri: Uri,
        initialSourceMs: Long,
        onClipInfo: ((VideoClipInfo) -> Unit)?
    ): Pair<Boolean, Float> {
        val t0 = System.nanoTime()
        val h = ensureHandleLocked()
        closeClipLocked()

        val descriptor = try {
            appContext.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            Log.e(TAG, "OPEN_FD_FAILED key=$sourceKey err=${e.message}")
            null
        } ?: return false to ((System.nanoTime() - t0) / 1_000_000f)

        val length = if (descriptor.statSize > 0L) descriptor.statSize else Long.MAX_VALUE
        val opened = nativeOpen(h, descriptor.fd, 0L, length, infoBuffer)
        if (!opened) {
            try { descriptor.close() } catch (_: Exception) {}
            return false to ((System.nanoTime() - t0) / 1_000_000f)
        }

        pfd = descriptor
        activeClipId = sourceKey
        activeUri = uri
        val info = VideoClipInfo(
            clipId = sourceKey,
            durationMs = infoBuffer[0] / 1000L,
            width = infoBuffer[1].toInt(),
            height = infoBuffer[2].toInt(),
            rotationDeg = infoBuffer[3].toInt(),
            fps = infoBuffer[4] / 1000f,
            frameDeltaMs = (infoBuffer[5] / 1000L).coerceAtLeast(1L)
        )
        cachedClipInfo = info
        onClipInfo?.let { cb -> mainHandler.post { cb(info) } }

        val clampedStartUs = initialSourceMs.coerceIn(0L, info.durationMs.coerceAtLeast(0L)) * 1000L
        nativeMarkNeedsResync(h, clampedStartUs)

        val elapsedMs = (System.nanoTime() - t0) / 1_000_000f
        Log.i(TAG, "CLIP_SWITCH key=${sourceKey.takeLast(24)} ok=true switchMs=${"%.1f".format(elapsedMs)}")
        return true to elapsedMs
    }

    override fun scrubClip(
        context: Context,
        clipSegmentId: String,
        sourceKey: String,
        uri: Uri,
        sourceOffsetMs: Long,
        timelinePosMs: Long,
        mode: ScrubMode,
        forceFlush: Boolean,
        direction: Int,
        onClipInfo: ((VideoClipInfo) -> Unit)?,
        onFrameRendered: ((ScrubFrameResult) -> Unit)?
    ) {
        val serial = scrubSerial.incrementAndGet()
        scrubCallback = onFrameRendered
        pendingScrub.set(
            PendingScrubRequest(
                appContext = context.applicationContext,
                clipSegmentId = clipSegmentId,
                sourceKey = sourceKey,
                uri = uri,
                targetSourceMs = sourceOffsetMs.coerceAtLeast(0L),
                timelinePosMs = timelinePosMs.coerceAtLeast(0L),
                mode = mode,
                forceFlush = forceFlush,
                direction = direction.coerceIn(-1, 1),
                serial = serial,
                onClipInfo = onClipInfo
            )
        )
        // Supersede stale decode immediately so the newest drag target
        // can be serviced without waiting for an obsolete GOP traversal.
        notifyLatestSerial(serial)
        drainScrubQueue()
    }

    private fun drainScrubQueue() {
        if (!isScrubDraining.compareAndSet(false, true)) return
        worker.execute {
            try {
                while (true) {
                    val req = pendingScrub.getAndSet(null) ?: break
                    val h = ensureHandleLocked()

                    val needSwitch = (req.sourceKey != activeClipId || req.uri != activeUri)
                    if (needSwitch) {
                        val (ok, switchMs) = switchSourceLocked(
                            req.appContext, req.sourceKey, req.uri, req.targetSourceMs, req.onClipInfo
                        )
                        var rendered = false
                        var framePtsMs = -1L
                        var frameDecodeMs = 0f
                        var frameUsedFlush = true
                        var frameEos = false
                        var frameSkipped = 0
                        var frameAborted = false
                        var frameDedupSkipped = false
                        var frameCacheHit = false
                        var frameCachedCount = 0
                        if (ok && workerSurface?.isValid == true) {
                            scrubStatsBuffer.fill(0L)
                            scrubStatsBuffer[0] = -1L
                            rendered = nativeScrubTo(
                                h, req.targetSourceMs * 1000L, req.mode.nativeValue,
                                req.direction, req.serial, req.forceFlush, scrubStatsBuffer
                            )
                            if (scrubStatsBuffer[0] >= 0L) framePtsMs = scrubStatsBuffer[0] / 1000L
                            frameDecodeMs = scrubStatsBuffer[1] / 1000f
                            frameUsedFlush = frameUsedFlush || scrubStatsBuffer[2] == 1L
                            frameEos = scrubStatsBuffer[3] == 1L
                            frameSkipped = scrubStatsBuffer[4].toInt()
                            frameAborted = scrubStatsBuffer[5] == 1L
                            frameDedupSkipped = scrubStatsBuffer[6] == 1L
                            frameCacheHit = scrubStatsBuffer[7] == 1L
                            frameCachedCount = scrubStatsBuffer[8].toInt()
                        }
                        val res = ScrubFrameResult(
                            clipId = req.sourceKey,
                            mode = req.mode,
                            success = rendered,
                            targetMs = req.targetSourceMs,
                            renderedPtsMs = framePtsMs,
                            decodeMs = switchMs + frameDecodeMs,
                            usedFlush = frameUsedFlush,
                            isEos = frameEos,
                            framesSkipped = frameSkipped,
                            aborted = frameAborted,
                            dedupSkipped = frameDedupSkipped,
                            serial = req.serial,
                            cacheHit = frameCacheHit,
                            cachedCount = frameCachedCount,
                            switchedClip = true,
                            clipSwitchMs = switchMs,
                            timelinePosMs = req.timelinePosMs,
                            clipSegmentId = req.clipSegmentId
                        )
                        scrubCallback?.let { cb -> mainHandler.post { cb(res) } }
                        continue
                    }

                    if (activeClipId.isEmpty() || workerSurface == null) continue

                    scrubStatsBuffer.fill(0L)
                    scrubStatsBuffer[0] = -1L
                    val ok = nativeScrubTo(
                        h, req.targetSourceMs * 1000L, req.mode.nativeValue, req.direction, req.serial, req.forceFlush, scrubStatsBuffer
                    )
                    val res = ScrubFrameResult(
                        clipId = activeClipId,
                        mode = req.mode,
                        success = ok,
                        targetMs = req.targetSourceMs,
                        renderedPtsMs = if (scrubStatsBuffer[0] >= 0L) scrubStatsBuffer[0] / 1000L else -1L,
                        decodeMs = scrubStatsBuffer[1] / 1000f,
                        usedFlush = scrubStatsBuffer[2] == 1L,
                        isEos = scrubStatsBuffer[3] == 1L,
                        framesSkipped = scrubStatsBuffer[4].toInt(),
                        aborted = scrubStatsBuffer[5] == 1L,
                        dedupSkipped = scrubStatsBuffer[6] == 1L,
                        serial = req.serial,
                        cacheHit = scrubStatsBuffer[7] == 1L,
                        cachedCount = scrubStatsBuffer[8].toInt(),
                        switchedClip = false,
                        clipSwitchMs = 0f,
                        timelinePosMs = req.timelinePosMs,
                        clipSegmentId = req.clipSegmentId
                    )
                    scrubCallback?.let { cb -> mainHandler.post { cb(res) } }
                }
            } finally {
                isScrubDraining.set(false)
                if (pendingScrub.get() != null) drainScrubQueue()
            }
        }
    }

    override fun stepFrameInClip(
        context: Context,
        sourceKey: String,
        uri: Uri,
        direction: Int,
        fallbackSourceMs: Long,
        onClipInfo: ((VideoClipInfo) -> Unit)?,
        onWorkerComplete: ((FrameStepResult) -> Unit)?,
        onResult: (FrameStepResult) -> Unit
    ) {
        // PLAY_FRAME requests are serialized by the worker. Do not bump the
        // cancellation serial on every frame or the native playback clock resets.
        if (direction != 3) cancelPendingScrub()
        val requestSerial = scrubSerial.get()
        val appContext = context.applicationContext
        val requestNs = System.nanoTime()
        worker.execute {
            val workerStartNs = System.nanoTime()
            val h = ensureHandleLocked()

            if (sourceKey != activeClipId || uri != activeUri) {
                val (ok, switchMs) = switchSourceLocked(
                    appContext, sourceKey, uri, fallbackSourceMs, onClipInfo
                )
                var rendered = false
                var framePtsMs = -1L
                var frameDecodeMs = 0f
                var frameEos = false
                var frameSkipped = 0
                var frameCacheHit = false
                var frameCachedCount = 0
                if (ok && workerSurface?.isValid == true) {
                    stepStatsBuffer.fill(0L)
                    stepStatsBuffer[0] = -1L
                    rendered = if (direction == 3) nativePlaybackPresent(h, requestSerial, fallbackSourceMs, stepStatsBuffer)
                    else nativeStepFrame(h, direction, requestSerial, stepStatsBuffer)
                    if (stepStatsBuffer[0] >= 0L) framePtsMs = stepStatsBuffer[0] / 1000L
                    frameDecodeMs = stepStatsBuffer[1] / 1000f
                    frameEos = stepStatsBuffer[3] == 1L
                    frameSkipped = stepStatsBuffer[4].toInt()
                    frameCacheHit = stepStatsBuffer[7] == 1L
                    frameCachedCount = stepStatsBuffer[8].toInt()
                }
                val res = FrameStepResult(
                    clipId = sourceKey,
                    direction = direction,
                    success = rendered,
                    renderedPtsMs = framePtsMs,
                    decodeMs = switchMs + frameDecodeMs,
                    usedFlush = true,
                    isEos = frameEos,
                    framesSkipped = frameSkipped,
                    cacheHit = frameCacheHit,
                    cachedCount = frameCachedCount,
                    switchedClip = true,
                    clipSwitchMs = switchMs,
                    presentedAtNs = stepStatsBuffer[31],
                    decodedFrames = stepStatsBuffer[32].toInt(),
                    playbackReadyDepth = stepStatsBuffer[33].toInt(),
                    playbackQueueUnderflows = stepStatsBuffer[34],
                    playbackPreparedFrames = stepStatsBuffer[35],
                    playbackPresentedFrames = stepStatsBuffer[36]
                )
                if (requestSerial == scrubSerial.get()) onWorkerComplete?.invoke(res)
                mainHandler.post { if (requestSerial == scrubSerial.get()) onResult(res) }
                // Publish the frame before refilling; decoding must not delay its callback.
                if (direction == 3 && requestSerial == scrubSerial.get()) {
                    nativePlaybackPrepare(h, requestSerial)
                }
                return@execute
            }

            if (activeClipId.isEmpty() || workerSurface == null) {
                val empty = FrameStepResult(sourceKey, direction, false, -1L, 0f, false, false, 0)
                onWorkerComplete?.invoke(empty)
                mainHandler.post { onResult(empty) }
                return@execute
            }

            stepStatsBuffer.fill(0L)
            stepStatsBuffer[0] = -1L
            val nativeStartNs = System.nanoTime()
            val ok = if (direction == 3) nativePlaybackPresent(h, requestSerial, fallbackSourceMs, stepStatsBuffer)
            else nativeStepFrame(h, direction, requestSerial, stepStatsBuffer)
            val nativeWallMs = (System.nanoTime() - nativeStartNs) / 1_000_000f
            val workerQueueMs = (workerStartNs - requestNs) / 1_000_000f
            val postNs = System.nanoTime()
            val res = FrameStepResult(
                clipId = activeClipId,
                direction = direction,
                success = ok,
                renderedPtsMs = if (stepStatsBuffer[0] >= 0L) stepStatsBuffer[0] / 1000L else -1L,
                decodeMs = stepStatsBuffer[1] / 1000f,
                usedFlush = stepStatsBuffer[2] == 1L,
                isEos = stepStatsBuffer[3] == 1L,
                framesSkipped = stepStatsBuffer[4].toInt(),
                cacheHit = stepStatsBuffer[7] == 1L,
                cachedCount = stepStatsBuffer[8].toInt(),
                decoderInputWaitMs = stepStatsBuffer[9] / 1000f,
                decoderOutputWaitMs = stepStatsBuffer[10] / 1000f,
                decoderReleaseMs = stepStatsBuffer[11] / 1000f,
                decoderRenderMs = stepStatsBuffer[12] / 1000f,
                decoderOutputTimeouts = stepStatsBuffer[13].toInt(),
                decoderInputBufferMs = stepStatsBuffer[14] / 1000f,
                decoderSampleReadMs = stepStatsBuffer[15] / 1000f,
                decoderQueueInputMs = stepStatsBuffer[16] / 1000f,
                decoderExtractorAdvanceMs = stepStatsBuffer[17] / 1000f,
                decoderCacheCopyMs = stepStatsBuffer[18] / 1000f,
                decoderInputStatus = stepStatsBuffer[19].toInt(),
                decoderOutputStatus = stepStatsBuffer[20].toInt(),
                decoderQueuedBuffers = stepStatsBuffer[21].toInt(),
                decoderDequeuedBuffers = stepStatsBuffer[22].toInt(),
                decoderLastQueuedPtsUs = stepStatsBuffer[23],
                decoderExtractorSamplePtsUs = stepStatsBuffer[24],
                decoderResumeRequests = stepStatsBuffer[25].toInt(),
                decoderResumeAttempts = stepStatsBuffer[26].toInt(),
                decoderResumeSuccess = stepStatsBuffer[27].toInt(),
                decoderResumeFailures = stepStatsBuffer[28].toInt(),
                decoderResumeTargetUs = stepStatsBuffer[29],
                decoderResumeFirstOutputPtsUs = stepStatsBuffer[30],
                decoderResumeFirstEligiblePtsUs = stepStatsBuffer[37],
                presentedAtNs = stepStatsBuffer[31],
                decodedFrames = stepStatsBuffer[32].toInt(),
                playbackReadyDepth = stepStatsBuffer[33].toInt(),
                playbackQueueUnderflows = stepStatsBuffer[34],
                playbackPreparedFrames = stepStatsBuffer[35],
                playbackPresentedFrames = stepStatsBuffer[36]
            )
            val workerResult = res.copy(
                workerQueueMs = workerQueueMs,
                nativeWallMs = nativeWallMs
            )
            // Release the playback scheduler from the decoder worker, not from
            // the main-thread UI callback. UI work can now lag without stalling decode.
            if (requestSerial == scrubSerial.get()) onWorkerComplete?.invoke(workerResult)
            mainHandler.post {
                if (requestSerial == scrubSerial.get()) {
                    val callbackWaitMs = (System.nanoTime() - postNs) / 1_000_000f
                    onResult(workerResult.copy(mainCallbackWaitMs = callbackWaitMs))
                }
            }
            // PREPARE stays on the serialized worker/GL owner but runs after
            // PRESENT has published its result. The next PRESENT can queue now.
            if (direction == 3 && requestSerial == scrubSerial.get()) {
                nativePlaybackPrepare(h, requestSerial)
            }
        }
    }

    fun getPresentationDiagnostics(onResult: (LongArray?) -> Unit) {
        worker.execute {
            val result = if (nativeHandle != 0L) {
                LongArray(8).also { nativeGetPresentationDiagnostics(nativeHandle, it) }
            } else null
            mainHandler.post { onResult(result) }
        }
    }

    override fun closeClip() {
        cancelPendingScrub()
        worker.execute { closeClipLocked() }
    }

    private fun closeClipLocked() {
        if (nativeHandle != 0L) nativeCloseClip(nativeHandle)
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        activeClipId = ""
        activeUri = null
        cachedClipInfo = null
    }

    fun cancelInFlightFrame() {
          cancelPendingScrub()
      }

    private fun cancelPendingScrub() {
        playbackNeedsWarmup.set(true)
        val serial = scrubSerial.incrementAndGet()
        pendingScrub.set(null)
        notifyLatestSerial(serial)
    }

    override fun release() {
        cancelPendingScrub()
        worker.execute {
            workerSurface = null
            closeClipLocked()
            val toDestroy = synchronized(handleLock) {
                val h = liveHandle
                liveHandle = 0L
                nativeHandle = 0L
                h
            }
            if (toDestroy != 0L) nativeDestroy(toDestroy)
            frameThread.quitSafely()
        }
        worker.shutdown()
    }
}
