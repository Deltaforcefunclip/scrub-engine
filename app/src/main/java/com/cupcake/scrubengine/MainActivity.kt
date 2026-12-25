package com.cupcake.scrubengine

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {

    private var engine: NativeScrubEngine? = null
    private var activeSurface: Surface? = null

    private val clips = mutableListOf<TimelineClip>()
    private val overlays = mutableListOf<OverlayItem>()
    private var selectedClipId: String? = null
    private var selectedOverlayId: String? = null
    private var pendingInsertIndex: Int = 0

    private data class ProjectSnapshot(
        val clips: List<TimelineClip>,
        val overlays: List<OverlayItem>,
        val selectedClipId: String?,
        val selectedOverlayId: String?
    )

    private val undoStack = ArrayDeque<ProjectSnapshot>()
    private val redoStack = ArrayDeque<ProjectSnapshot>()

    private var playheadMs: Long = 0L
    private var lastScrubTimelineMs: Long = 0L
    private var latestScrubTimelineTargetMs = Long.MIN_VALUE
    private var lastScrubDirection = 0
    private var forcedMode: ScrubMode? = null // null = Auto
    private var tallScrubArea = false
    private var splitCount = 0

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CupcakeThumbMetaWorker").apply { priority = Thread.MIN_PRIORITY }
    }

    private lateinit var thumbCache: ThumbnailStripCache
    private val diagnostics = DiagnosticLogger()

    // Playback & frame hold
    private val playbackAudio by lazy {
        PlaybackAudioController(applicationContext) { message ->
            diagnostics.recordInfo("AUDIO_CLOCK", message)
            if (message.startsWith("AUDIO_PLAY_REQUEST") ||
                message.startsWith("AUDIO_REUSE_PAUSED_BUFFER") ||
                message.startsWith("AUDIO_START_REQUEST") ||
                message.startsWith("AUDIO_START_CONFIRMED") ||
                message.startsWith("AUDIO_START_TIMEOUT") ||
                message.startsWith("AUDIO_START_CORRECT") ||
                message.startsWith("AUDIO_START_CORRECT_FAILED") ||
                message.startsWith("AUDIO_SEEK_REQUEST") ||
                message.startsWith("AUDIO_SEEK_COMPLETE") ||
                message.startsWith("AUDIO_SEEK_CORRECT") ||
                message.startsWith("AUDIO_SYNC_PAUSED_") ||
                message.startsWith("AUDIO_PAUSE_CAPTURE")) {
                diagnostics.recordInfo("AUDIO_TRANSITION_TRACE", message)
            }
        }
    }
    private val audioSyncRunnable = Runnable {
        // A delayed paused sync must never interrupt audio startup after the user taps Play.
        if (isPlaying || playbackStartPending) {
            diagnostics.recordInfo("AUDIO_SYNC_SKIPPED", "reason=playback_start_pending")
            return@Runnable
        }
        val active = findPlacement(playheadMs) ?: return@Runnable
        val sourceMs = (active.clip.sourceInMs + (playheadMs - active.timelineStartMs))
            .coerceIn(active.clip.sourceInMs, active.clip.sourceOutMs)
        playbackAudio.syncPaused(active.clip.sourceKey, active.clip.uri, sourceMs)
    }
    @Volatile private var isPlaying = false
    // Invalidates worker callbacks that belong to a playback session stopped by pause/resume.
    @Volatile private var playbackSessionGeneration = 0L
    private var playbackStartPending = false
    // Diagnostic-only classification of the action immediately preceding Play.
    private var playbackTransitionOrigin = "initial"
    private var playbackTapNs = 0L
    private var playbackAudioReadyNs = 0L
    private var playbackFirstFrameTraceLogged = false
    // A released frame-step may still be decoding; sync audio only after its final frame lands.
    private var stepRequestInFlight = false
    private var stepAudioSyncPending = false
    private var playbackPendingRetries = 0
    private var playbackRetryStartNs = 0L
    private var holdDirection = 0
    private var lastPlayStepWallMs = 0L
    private var lastPlaybackUiUpdateWallMs = 0L
    @Volatile private var lastPlaybackSourcePtsMs = -1L
    private var playbackFrameDoneNs = 0L
    private var playbackGateRemainingAtDoneMs = 0L
    private var playbackSchedulerSampleCount = 0
    private var playbackGateWaitTotalMs = 0.0
    private var playbackGateWaitMaxMs = 0.0
    private var playbackVsyncWaitTotalMs = 0.0
    private var playbackVsyncWaitMaxMs = 0.0
    private var playbackImmediateRequests = 0
    private var playbackVsyncRequests = 0
    // Diagnostic-only throttle for identifying long audio-clock gate stalls.
    private var playbackGateDiagnosticWallMs = 0L
    // Diagnostic-only timings for each playback cycle; never affect pacing.
    private var playbackCycleSampleCount = 0
    private var playbackCycleWorkerTotalMs = 0.0
    private var playbackCycleWorkerMaxMs = 0.0
    private var playbackCycleDispatchTotalMs = 0.0
    private var playbackCycleDispatchMaxMs = 0.0
    private var playbackCycleMainTotalMs = 0.0
    private var playbackCycleMainMaxMs = 0.0
    private var playbackCycleHandoffTotalMs = 0.0
    private var playbackCycleHandoffMaxMs = 0.0
    private var playbackLastCallbackFinishNs = 0L
    @Volatile private var playbackRequestInFlight = false
    private var playbackRetryPending = false
    // The first video frame after audio-ready is the resume anchor. Do not wait
    // for MediaPlayer.currentPosition to cross the next 30fps slot: on some
    // devices that clock is temporarily stale after start(), delaying the
    // first request by hundreds or thousands of milliseconds.
    private var playbackFirstFramePending = false
    private val playbackFrameCallback: Choreographer.FrameCallback =
        object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNs: Long) {
                if (!isPlaying) return
                val audioGateMs = playbackAudio.clockPositionMs()
                val lastPtsForGateMs = lastPlaybackSourcePtsMs
                val nextPtsForGateMs = if (lastPtsForGateMs >= 0L) {
                    lastPtsForGateMs + PLAYBACK_FRAME_INTERVAL_MS
                } else -1L
                val gateGapMs = if (audioGateMs >= 0L && nextPtsForGateMs >= 0L) {
                    nextPtsForGateMs - PLAYBACK_AUDIO_EARLY_TOLERANCE_MS - audioGateMs
                } else 0L
                val dueNow = playbackFirstFramePending || audioGateMs < 0L ||
                    lastPtsForGateMs < 0L ||
                    audioGateMs + PLAYBACK_AUDIO_EARLY_TOLERANCE_MS >= nextPtsForGateMs
                if (!dueNow && gateGapMs >= 100L) {
                    val wallNow = SystemClock.elapsedRealtime()
                    if (wallNow - playbackGateDiagnosticWallMs >= 250L) {
                        playbackGateDiagnosticWallMs = wallNow
                        diagnostics.recordInfo(
                            "PLAY_GATE_WAIT",
                            "session=" + playbackSessionGeneration + " audio=" + audioGateMs +
                                "ms lastVideo=" + lastPtsForGateMs + "ms nextVideo=" + nextPtsForGateMs +
                                "ms gap=" + gateGapMs + "ms firstPending=" + playbackFirstFramePending +
                                " requestInFlight=" + playbackRequestInFlight + " retryPending=" + playbackRetryPending
                        )
                    }
                }
                if (!playbackRequestInFlight && !playbackRetryPending && dueNow) {
                    if (playbackFirstFramePending) {
                        playbackFirstFramePending = false
                    } else if (playbackFrameDoneNs > 0L) {
                        val elapsedMs = (System.nanoTime() - playbackFrameDoneNs) / 1_000_000.0
                        val gateWaitMs = minOf(elapsedMs, playbackGateRemainingAtDoneMs.toDouble())
                        val vsyncWaitMs = (elapsedMs - gateWaitMs).coerceAtLeast(0.0)
                        recordPlaybackSchedulerSample(gateWaitMs, vsyncWaitMs, immediate = false)
                        playbackFrameDoneNs = 0L
                    }
                    runNextPlayFrame()
                }
                if (isPlaying) Choreographer.getInstance().postFrameCallback(this)
            }
        }
    /**
     * Audio is the playback master clock. Request a video frame only when the
     * audio timeline has advanced to its next 30fps presentation slot.
     * If audio is unavailable, retain the old wall-clock 30fps fallback.
     */
    private fun isPlaybackFrameDueFromAudioClock(): Boolean {
        val audioMs = playbackAudio.clockPositionMs()
        if (audioMs < 0L) return true
        val lastPts = lastPlaybackSourcePtsMs
        if (lastPts < 0L) return true
        val nextVideoPts = lastPts + PLAYBACK_FRAME_INTERVAL_MS
        return audioMs + PLAYBACK_AUDIO_EARLY_TOLERANCE_MS >= nextVideoPts
    }

    private fun schedulePlaybackRetry() {
        if (!isPlaying || playbackRetryPending) return
        playbackRetryPending = true
        if (playbackPendingRetries <= 5 || playbackPendingRetries % 10 == 0) {
            diagnostics.recordInfo(
                "PLAY_RETRY",
                "session=" + playbackSessionGeneration +
                    " count=" + playbackPendingRetries +
                    " delayMs=2 playhead=" + playheadMs +
                    " lastVideo=" + lastPlaybackSourcePtsMs +
                    " audio=" + playbackAudio.clockPositionMs() +
                    " requestInFlight=" + playbackRequestInFlight +
                    " retryPending=" + playbackRetryPending
            )
        }
        handler.postDelayed(playRunnable, 2L)
    }
    private var lastPlaybackHudUpdateWallMs = 0L
    private var lastHoldPtsMs = -1L

    private val stepRunnable = Runnable { runNextHoldStep() }
    private val playRunnable = Runnable {
        playbackRetryPending = false
        runNextPlayFrame(isRetry = true)
    }

    // UI refs
    private lateinit var previewBox: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var overlayTextView: TextView
    private lateinit var emptyHint: TextView
    private lateinit var liveHud: TextView
    private lateinit var timecodeText: TextView
    private lateinit var btnUndo: IconView
    private lateinit var btnRedo: IconView
    private lateinit var btnPlay: IconView
    private lateinit var btnPrev: LinearLayout
    private lateinit var btnNext: LinearLayout
    private lateinit var btnExpand: IconView
    private lateinit var timelineView: CupcakeTimelineView
    private lateinit var proxyLabelView: TextView
    private lateinit var diagDot: View

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            importVideoClip(uri, pendingInsertIndex)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        thumbCache = ThumbnailStripCache(ioExecutor) {
            runOnUiThread { timelineView.invalidate() }
        }
        setupUi()

        try {
            engine = NativeScrubEngine()
            liveHud.text = "SIAP • AUTO"
            diagnostics.recordInfo("ENGINE_INIT", "NativeScrubEngine dimuat (ARM64 EGL+GLES2 Cache)")
        } catch (t: Throwable) {
            liveHud.text = "ERROR: ${t.javaClass.simpleName}"
            diagnostics.recordError("ENGINE_INIT_FAIL", "${t.javaClass.simpleName}: ${t.message}")
        }
        refreshUiState()
    }

    // ==================== BUILD UI MIRIP CUPCAKE ASLI ====================

    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050507"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // === 1. HEADER BAR (<  Project 1  EXPORT) ===
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#050507"))
            setPadding(dp(8), dp(4), dp(14), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46)
            )
        }

        val btnBack = IconView(this, IconView.Type.BACK, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { showProjectMenu() }
        }
        topBar.addView(btnBack)

        val projectTitle = TextView(this).apply {
            text = "Project 1"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showProjectMenu() }
        }
        topBar.addView(projectTitle)

        val btnExport = TextView(this).apply {
            text = "EXPORT"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(6), dp(2), dp(6))
            setOnClickListener { showDiagnosticDialog(fromExport = true) }
        }
        topBar.addView(btnExport)
        root.addView(topBar)

        // === 2. VIDEO PREVIEW STAGE ===
        previewBox = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    val s = Surface(st)
                    activeSurface = s
                    engine?.attachSurface(s) {
                        if (clips.isNotEmpty()) {
                            scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = false)
                        }
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    stopAllMotion()
                    engine?.detachSurfaceBlocking(600L)
                    val old = activeSurface
                    activeSurface = null
                    try { old?.release() } catch (_: Exception) {}
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        previewBox.addView(textureView)

        // Overlay teks di tengah pratinjau ("Tes")
        overlayTextView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setShadowLayer(8f, 0f, 3f, Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        previewBox.addView(overlayTextView)

        emptyHint = TextView(this).apply {
            text = "Ketuk tombol + di timeline\nuntuk menambah klip video"
            setTextColor(Color.parseColor("#8E96A4"))
            textSize = 13f
            gravity = Gravity.CENTER
            background = pillBg("#15151C", 14f, "#2A2A35", 1f)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setOnClickListener { launchVideoPicker(0) }
        }
        previewBox.addView(emptyHint)

        // HUD tipis untuk memantau performa langsung tanpa mengganggu layar
        liveHud = TextView(this).apply {
            text = "SIAP"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            background = pillBg("#99080A0F", 6f, "#26FFFFFF", 1f)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { setMargins(dp(8), 0, 0, dp(6)) }
        }
        previewBox.addView(liveHud)
        root.addView(previewBox)

        // === 3. TIMECODE ROW (00:00 / 00:00) ===
        val timecodeBar = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(28)
            )
        }
        timecodeText = TextView(this).apply {
            text = "00:00 / 00:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        timecodeBar.addView(timecodeText)
        root.addView(timecodeBar)

        // === 4. TRANSPORT ROW (Undo | -1f | Play | +1f | Redo | Expand) ===
        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#08080A"))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            )
        }

        val slotWeight = 1f
        btnUndo = IconView(this, IconView.Type.UNDO, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), slotWeight)
            setOnClickListener { performUndo() }
        }
        btnPrev = makeFrameStepButton("-1", "f", -1).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), slotWeight)
        }
        btnPlay = IconView(this, IconView.Type.PLAY, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1.15f)
            setOnClickListener { togglePlayback() }
        }
        btnNext = makeFrameStepButton("+1", "f", 1).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), slotWeight)
        }
        btnRedo = IconView(this, IconView.Type.REDO, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), slotWeight)
            setOnClickListener { performRedo() }
        }
        btnExpand = IconView(this, IconView.Type.EXPAND_VERT, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(42))
            setOnClickListener {
                tallScrubArea = !tallScrubArea
                applyTimelineHeight()
            }
        }

        transportRow.addView(btnUndo)
        transportRow.addView(btnPrev)
        transportRow.addView(btnPlay)
        transportRow.addView(btnNext)
        transportRow.addView(btnRedo)
        transportRow.addView(btnExpand)
        root.addView(transportRow)

        root.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1D1D24"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        // === 5. MULTI-TRACK TIMELINE + AREA KOSONG SCRUB ===
        timelineView = CupcakeTimelineView(this, thumbCache).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(255)
            )
            onAddClipAt = { insertIndex ->
                stopAllMotion()
                launchVideoPicker(insertIndex)
            }
            onSelectClip = { clipId ->
                selectedClipId = clipId
                selectedOverlayId = null
                refreshTimelineData()
            }
            onSelectOverlay = { ovId ->
                selectedOverlayId = ovId
                refreshTimelineData()
            }
            onTrimStart = {
                stopAllMotion()
                pushUndoSnapshot()
            }
            onTrimClip = { clipId, newInMs, newOutMs, previewSourceMs ->
                val idx = clips.indexOfFirst { it.id == clipId }
                if (idx >= 0) {
                    val c = clips[idx]
                    val updated = c.copy(sourceInMs = newInMs, sourceOutMs = newOutMs)
                    clips[idx] = updated
                    refreshTimelineData()
                    val pl = placements()[idx]
                    playheadMs = (pl.timelineStartMs + (previewSourceMs - updated.sourceInMs))
                        .coerceIn(0L, totalDurationMs())
                    updateTimecode(playheadMs)
                    engine?.scrubClip(
                        this@MainActivity, updated.id, updated.sourceKey, updated.uri,
                        previewSourceMs, playheadMs, ScrubMode.NORMAL_DRAG, false,
                        onClipInfo = { applyClipInfoUpdate(updated.sourceKey, it) },
                        onFrameRendered = { handleScrubResult(it, "TRIM") }
                    )
                }
            }
            onTrimEnd = { clipId ->
                diagnostics.recordInfo("TRIM_CLIP", "clip=$clipId")
                scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = true)
            }
            onDragStart = {
                playbackTransitionOrigin = "scrub"
                stopAllMotion()
                lastScrubTimelineMs = playheadMs
            }
            onScrub = { posMs, detectedMode ->
                val activeMode = forcedMode ?: detectedMode
                playheadMs = posMs
                updateTimecode(posMs)
                updateOverlayPreview(posMs)
                scrubTimelineTo(posMs, activeMode, recordDiag = true)
            }
            onScrubEnd = { posMs ->
                playheadMs = posMs
                updateTimecode(posMs)
                updateOverlayPreview(posMs)
                scrubTimelineTo(posMs, ScrubMode.SETTLE_EXACT, recordDiag = true)
            }
        }
        root.addView(timelineView)

        root.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#23232C"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        // === 6. BOTTOM TOOLBAR (LAPISAN | Proxy FPS | ACTION CUT | AUTO CUT | Diagnostik) ===
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#08080B"))
            setPadding(dp(4), dp(4), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(66)
            )
        }

        bottomBar.addView(makeToolbarItem(IconView.Type.LAYERS, "LAPISAN", Color.WHITE) {
            showLayersDialog()
        })
        val proxyItem = makeToolbarItem(IconView.Type.PROXY_FILM, "Proxy FPS", Color.parseColor("#C2916A")) {
            showScrubModeDialog()
        }
        proxyLabelView = proxyItem.getChildAt(1) as TextView
        bottomBar.addView(proxyItem)

        bottomBar.addView(makeToolbarItem(IconView.Type.LIGHTNING, "ACTION CUT", Color.parseColor("#FACC15")) {
            splitClipAtPlayhead()
        })
        bottomBar.addView(makeToolbarItem(IconView.Type.SCISSORS, "AUTO CUT", Color.WHITE) {
            showClipActionsDialog()
        })

        // Diagnostik dengan titik indikator aktif
        val diagWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener { showDiagnosticDialog(fromExport = false) }
        }
        val diagItem = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        diagItem.addView(IconView(this, IconView.Type.DIAGNOSTIC, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
        })
        diagItem.addView(TextView(this).apply {
            text = "Diagnostik"
            setTextColor(Color.parseColor("#D4D4D8"))
            textSize = 10f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        })
        diagWrap.addView(diagItem)
        diagDot = View(this).apply {
            background = pillBg("#34D399", 4f)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(6), dp(6), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(9), dp(16), 0)
            }
        }
        diagWrap.addView(diagDot)
        bottomBar.addView(diagWrap)

        root.addView(bottomBar)
        setContentView(root)
    }

    private fun makeFrameStepButton(topText: String, subText: String, direction: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isEnabled = false
            alpha = 0.4f
            addView(TextView(this@MainActivity).apply {
                text = topText
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = subText
                setTextColor(Color.parseColor("#D4D4D8"))
                textSize = 10f
                includeFontPadding = false
                gravity = Gravity.CENTER
            })
            setOnTouchListener { v, event -> handleHoldTouch(v, event, direction) }
        }
    }

    private fun makeToolbarItem(
        iconType: IconView.Type,
        label: String,
        iconColor: Int,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            addView(IconView(this@MainActivity, iconType, iconColor).apply {
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            })
            addView(TextView(this@MainActivity).apply {
                text = label
                setTextColor(Color.parseColor("#D4D4D8"))
                textSize = 10f
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            })
            setOnClickListener { onClick() }
        }
    }

    private fun applyTimelineHeight() {
        val lp = timelineView.layoutParams as LinearLayout.LayoutParams
        lp.height = dp(if (tallScrubArea) 330 else 255)
        timelineView.layoutParams = lp
    }

    // ==================== IMPORT, MULTI-CLIP, SPLIT, TRIM, UNDO/REDO ====================

    private fun launchVideoPicker(insertIndex: Int) {
        pendingInsertIndex = insertIndex.coerceIn(0, clips.size)
        pickVideoLauncher.launch(arrayOf("video/*"))
    }

    private fun importVideoClip(uri: Uri, insertAt: Int) {
        stopAllMotion()
        val displayName = queryDisplayName(uri) ?: "Klip ${clips.size + 1}"
        liveHud.text = "MEMUAT $displayName..."

        ioExecutor.execute {
            val meta = probeVideoMeta(uri)
            runOnUiThread {
                if (meta == null || meta.durationMs <= 0L) {
                    diagnostics.recordError("IMPORT_FAIL", "Gagal membaca metadata: $displayName")
                    Toast.makeText(this, "Video tidak dapat dibaca", Toast.LENGTH_SHORT).show()
                    refreshUiState()
                    return@runOnUiThread
                }

                pushUndoSnapshot()
                val newClip = TimelineClip(
                    id = "clip_${UUID.randomUUID().toString().take(8)}",
                    sourceKey = uri.toString(),
                    uri = uri,
                    displayName = displayName,
                    sourceDurationMs = meta.durationMs,
                    sourceInMs = 0L,
                    sourceOutMs = meta.durationMs,
                    width = meta.width,
                    height = meta.height,
                    rotationDeg = meta.rotationDeg,
                    fps = meta.fps,
                    frameDeltaMs = meta.frameDeltaMs
                )

                val safeIdx = insertAt.coerceIn(0, clips.size)
                clips.add(safeIdx, newClip)
                selectedClipId = newClip.id

                // Jika ini klip pertama, siapkan 2 contoh overlay "Tes" mirip CUPCAKE asli
                if (clips.size == 1 && overlays.isEmpty()) {
                    val d = newClip.timelineDurationMs
                    if (d >= 1200L) {
                        val b1Start = (d * 0.15f).toLong()
                        val b1Dur = max(600L, (d * 0.35f).toLong()).coerceAtMost(d - b1Start)
                        val b2Start = (d * 0.42f).toLong().coerceAtMost((d - 600L).coerceAtLeast(0L))
                        val b2Dur = max(600L, (d * 0.35f).toLong()).coerceAtMost(d - b2Start)
                        overlays.add(OverlayItem("ov_${UUID.randomUUID().toString().take(6)}", "Tes", b1Start, b1Dur))
                        overlays.add(OverlayItem("ov_${UUID.randomUUID().toString().take(6)}", "Tes", b2Start, b2Dur))
                    }
                }

                val targetPlacement = placements()[safeIdx]
                playheadMs = targetPlacement.timelineStartMs
                lastScrubTimelineMs = playheadMs

                diagnostics.recordInfo(
                    "IMPORT_CLIP",
                    "idx=$safeIdx name=$displayName dur=${meta.durationMs}ms ${meta.width}x${meta.height} fps=${"%.1f".format(meta.fps)}"
                )

                fitPreviewAspect(newClip.width, newClip.height, newClip.rotationDeg)
                refreshUiState()
                scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = true)
            }
        }
    }

    private fun probeVideoMeta(uri: Uri): VideoClipInfo? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1280
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val capFps = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
            val fps = if (capFps != null && capFps in 1f..240f) capFps else 30f
            val delta = (1000f / fps).roundToInt().toLong().coerceAtLeast(8L)
            VideoClipInfo(uri.toString(), dur, w, h, rot, fps, delta)
        } catch (e: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun splitClipAtPlayhead() {
        stopAllMotion()
        val list = placements()
        if (list.isEmpty()) {
            Toast.makeText(this, "Belum ada klip untuk dipotong", Toast.LENGTH_SHORT).show()
            return
        }
        val pl = findPlacement(playheadMs, list) ?: return
        val localMs = playheadMs - pl.timelineStartMs
        if (localMs < 100L || (pl.clip.timelineDurationMs - localMs) < 100L) {
            Toast.makeText(this, "Geser garis putih lebih ke tengah klip", Toast.LENGTH_SHORT).show()
            return
        }

        pushUndoSnapshot()
        val splitSourceMs = pl.clip.sourceInMs + localMs
        val left = pl.clip.copy(sourceOutMs = splitSourceMs)
        val right = pl.clip.copy(
            id = "clip_${UUID.randomUUID().toString().take(8)}",
            sourceInMs = splitSourceMs
        )
        clips[pl.index] = left
        clips.add(pl.index + 1, right)
        selectedClipId = right.id
        selectedOverlayId = null
        splitCount++

        diagnostics.recordInfo(
            "CLIP_SPLIT",
            "name=${pl.clip.displayName} atTimeline=${playheadMs}ms srcSplit=${splitSourceMs}ms totalClips=${clips.size}"
        )
        Toast.makeText(this, "Klip dipotong jadi 2", Toast.LENGTH_SHORT).show()
        refreshUiState()
    }

    private fun trimSelectedClipEdge(trimLeft: Boolean) {
        stopAllMotion()
        val list = placements()
        val target = list.firstOrNull { it.clip.id == selectedClipId } ?: findPlacement(playheadMs, list) ?: return
        val localMs = playheadMs - target.timelineStartMs
        if (trimLeft) {
            if (localMs < 80L || target.clip.timelineDurationMs - localMs < 100L) {
                Toast.makeText(this, "Posisi garis terlalu dekat ujung klip", Toast.LENGTH_SHORT).show()
                return
            }
            pushUndoSnapshot()
            val updated = target.clip.copy(sourceInMs = target.clip.sourceInMs + localMs)
            clips[target.index] = updated
            playheadMs = target.timelineStartMs
            diagnostics.recordInfo("TRIM_LEFT", "clip=${updated.displayName} newIn=${updated.sourceInMs}ms")
        } else {
            if (localMs < 100L || target.clip.timelineDurationMs - localMs < 80L) {
                Toast.makeText(this, "Posisi garis terlalu dekat ujung klip", Toast.LENGTH_SHORT).show()
                return
            }
            pushUndoSnapshot()
            val updated = target.clip.copy(sourceOutMs = target.clip.sourceInMs + localMs)
            clips[target.index] = updated
            playheadMs = target.timelineStartMs + updated.timelineDurationMs
            diagnostics.recordInfo("TRIM_RIGHT", "clip=${updated.displayName} newOut=${updated.sourceOutMs}ms")
        }
        refreshUiState()
        scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = true)
    }

    private fun duplicateSelectedClip() {
        stopAllMotion()
        val list = placements()
        val target = list.firstOrNull { it.clip.id == selectedClipId } ?: findPlacement(playheadMs, list) ?: return
        pushUndoSnapshot()
        val dup = target.clip.copy(id = "clip_${UUID.randomUUID().toString().take(8)}")
        clips.add(target.index + 1, dup)
        selectedClipId = dup.id
        diagnostics.recordInfo("DUP_CLIP", "name=${dup.displayName} totalClips=${clips.size}")
        refreshUiState()
    }

    private fun deleteSelectedClip() {
        stopAllMotion()
        val list = placements()
        val target = list.firstOrNull { it.clip.id == selectedClipId } ?: findPlacement(playheadMs, list) ?: return
        pushUndoSnapshot()
        clips.removeAt(target.index)
        val newTotal = totalDurationMs()
        playheadMs = playheadMs.coerceIn(0L, newTotal)
        selectedClipId = clips.getOrNull(min(target.index, clips.size - 1))?.id
        diagnostics.recordInfo("DEL_CLIP", "name=${target.clip.displayName} sisa=${clips.size}")
        refreshUiState()
        if (clips.isNotEmpty()) {
            scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = true)
        } else {
            engine?.closeClip()
            liveHud.text = "KOSONG"
        }
    }

    private fun pushUndoSnapshot() {
        undoStack.addLast(
            ProjectSnapshot(clips.toList(), overlays.toList(), selectedClipId, selectedOverlayId)
        )
        if (undoStack.size > 30) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun performUndo() {
        if (undoStack.isEmpty()) return
        stopAllMotion()
        redoStack.addLast(
            ProjectSnapshot(clips.toList(), overlays.toList(), selectedClipId, selectedOverlayId)
        )
        applySnapshot(undoStack.removeLast())
        diagnostics.recordInfo("UNDO", "clips=${clips.size}")
    }

    private fun performRedo() {
        if (redoStack.isEmpty()) return
        stopAllMotion()
        undoStack.addLast(
            ProjectSnapshot(clips.toList(), overlays.toList(), selectedClipId, selectedOverlayId)
        )
        applySnapshot(redoStack.removeLast())
        diagnostics.recordInfo("REDO", "clips=${clips.size}")
    }

    private fun applySnapshot(snap: ProjectSnapshot) {
        clips.clear()
        clips.addAll(snap.clips)
        overlays.clear()
        overlays.addAll(snap.overlays)
        selectedClipId = snap.selectedClipId
        selectedOverlayId = snap.selectedOverlayId
        playheadMs = playheadMs.coerceIn(0L, totalDurationMs())
        refreshUiState()
        if (clips.isNotEmpty()) {
            scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = false)
        } else {
            engine?.closeClip()
        }
    }

    // ==================== TIMELINE MAPPING & SCRUB ====================

    private fun placements(): List<ClipPlacement> {
        val out = ArrayList<ClipPlacement>(clips.size)
        var cursor = 0L
        clips.forEachIndexed { idx, c ->
            val dur = c.timelineDurationMs
            out.add(ClipPlacement(c, idx, cursor, cursor + dur))
            cursor += dur
        }
        return out
    }

    private fun totalDurationMs(): Long {
        var sum = 0L
        for (c in clips) sum += c.timelineDurationMs
        return sum
    }

    private fun findPlacement(timelinePosMs: Long, list: List<ClipPlacement> = placements()): ClipPlacement? {
        if (list.isEmpty()) return null
        val clamped = timelinePosMs.coerceIn(0L, list.last().timelineEndMs)
        for (pl in list) {
            if (clamped < pl.timelineEndMs) return pl
        }
        return list.last()
    }

    private fun scrubTimelineTo(targetTimelineMs: Long, mode: ScrubMode, recordDiag: Boolean) {
        val eng = engine ?: return
        val list = placements()
        if (list.isEmpty()) return
        val pl = findPlacement(targetTimelineMs, list) ?: return
        val sourceMs = (pl.clip.sourceInMs + (targetTimelineMs - pl.timelineStartMs))
            .coerceIn(pl.clip.sourceInMs, pl.clip.sourceOutMs)

        latestScrubTimelineTargetMs = targetTimelineMs
        val measuredDir = when {
            targetTimelineMs > lastScrubTimelineMs + 1L -> 1
            targetTimelineMs < lastScrubTimelineMs - 1L -> -1
            else -> 0
        }
        if (measuredDir != 0) lastScrubDirection = measuredDir
        val dir = if (mode == ScrubMode.SETTLE_EXACT && measuredDir == 0) lastScrubDirection else measuredDir
        lastScrubTimelineMs = targetTimelineMs

        eng.scrubClip(
            context = this,
            clipSegmentId = pl.clip.id,
            sourceKey = pl.clip.sourceKey,
            uri = pl.clip.uri,
            sourceOffsetMs = sourceMs,
            timelinePosMs = targetTimelineMs,
            mode = mode,
            direction = dir,
            onClipInfo = { info -> applyClipInfoUpdate(pl.clip.sourceKey, info) },
            onFrameRendered = { res ->
                handleScrubResult(res, if (recordDiag) null else "INTERNAL", dir, pl.clip.displayName)
            }
        )
    }

    private fun applyClipInfoUpdate(sourceKey: String, info: VideoClipInfo) {
        var changed = false
        for (i in clips.indices) {
            val c = clips[i]
            if (c.sourceKey == sourceKey &&
                (c.width != info.width || c.height != info.height || c.rotationDeg != info.rotationDeg ||
                    abs(c.fps - info.fps) > 0.2f)
            ) {
                clips[i] = c.copy(
                    width = info.width,
                    height = info.height,
                    rotationDeg = info.rotationDeg,
                    fps = if (info.fps > 1f) info.fps else c.fps,
                    frameDeltaMs = info.frameDeltaMs.coerceAtLeast(8L)
                )
                changed = true
            }
        }
        val active = findPlacement(playheadMs)?.clip
        if (active != null && active.sourceKey == sourceKey) {
            fitPreviewAspect(active.width, active.height, active.rotationDeg)
        }
        if (changed) timelineView.setData(placements(), overlays, selectedClipId, selectedOverlayId)
    }

    private fun handleScrubResult(
        res: ScrubFrameResult,
        customTag: String? = null,
        dir: Int = 0,
        clipName: String = ""
    ) {
        if (res.aborted) return

        val isLatestScrubResult = res.timelinePosMs == latestScrubTimelineTargetMs
        val pl = placements().firstOrNull { it.clip.id == res.clipSegmentId }
            ?: findPlacement(if (res.timelinePosMs >= 0L) res.timelinePosMs else playheadMs)

        // A decoder request can finish just after a newer reverse/forward request.
        // Keep its diagnostic sample, but never let its stale frame move the UI.
        if (isLatestScrubResult && pl != null && !timelineView.isUserActive && res.renderedPtsMs >= 0L) {
            val mapped = (pl.timelineStartMs + (res.renderedPtsMs - pl.clip.sourceInMs))
                .coerceIn(pl.timelineStartMs, pl.timelineEndMs)
            playheadMs = mapped
            timelineView.setPlayheadMs(mapped)
            updateTimecode(mapped)
            updateOverlayPreview(mapped)
        }
        if (pl != null) {
            fitPreviewAspect(pl.clip.width, pl.clip.height, pl.clip.rotationDeg)
        }
        // Sync audio only after the exact landing frame has completed. This
        // prevents audio seeks from racing the active scrub/flick decoder work.
        if (isLatestScrubResult && res.mode == ScrubMode.SETTLE_EXACT && res.success &&
            !isPlaying && !timelineView.isUserActive
        ) {
            scheduleAudioSync(60L)
        }

        val tag = when {
            res.switchedClip -> "switch"
            res.cacheHit -> "cache"
            res.dedupSkipped -> "dedup"
            res.usedFlush -> "flush"
            else -> "maju"
        }
        val modeShort = when (res.mode) {
            ScrubMode.FAST_SWIPE -> "FAST"
            ScrubMode.NORMAL_DRAG -> "NORM"
            ScrubMode.SLOW_DRAG -> "SLOW"
            ScrubMode.SETTLE_EXACT -> "EXACT"
        }
        liveHud.text = "$modeShort ${"%.1f".format(res.decodeMs)}ms • $tag(${res.cachedCount}f) sk=${res.framesSkipped}"

        if (customTag != "INTERNAL") {
            val errMs = if (res.renderedPtsMs >= 0L) (res.renderedPtsMs - res.targetMs) else -1L
            diagnostics.recordScrub(
                mode = res.mode,
                dir = dir,
                switched = res.switchedClip,
                switchMs = res.clipSwitchMs,
                targetSourceMs = res.targetMs,
                renderedSourceMs = res.renderedPtsMs,
                errMs = errMs,
                decodeMs = res.decodeMs,
                cacheHit = res.cacheHit,
                cachedCount = res.cachedCount,
                usedFlush = res.usedFlush,
                dedup = res.dedupSkipped,
                skipped = res.framesSkipped,
                ok = res.success,
                clipName = clipName.ifEmpty { pl?.clip?.displayName ?: "-" }
            )
            updateDiagDot()
        }
    }

    // ==================== FRAME STEP (-1f / +1f) & PLAYBACK ====================

    private fun handleHoldTouch(v: View, event: MotionEvent, direction: Int): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!v.isEnabled) return false
                playbackTransitionOrigin = "step"
                v.isPressed = true
                stopPlayback()
                timelineView.stopFling()
                startHold(direction)
                return true
            }
            MotionEvent.ACTION_UP -> {
                v.isPressed = false
                stopHold()
                requestFinalStepAudioSync()
                v.performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                stopHold()
                requestFinalStepAudioSync()
                return true
            }
        }
        return false
    }

    private fun startHold(direction: Int) {
        stopHold()
        holdDirection = direction
        lastHoldPtsMs = -1L
        runNextHoldStep()
    }

    private fun stopHold() {
        holdDirection = 0
        handler.removeCallbacks(stepRunnable)
    }

    private fun requestFinalStepAudioSync() {
        if (stepRequestInFlight) {
            stepAudioSyncPending = true
        } else {
            scheduleAudioSync(60L)
        }
    }

    private fun runNextHoldStep() {
        val dir = holdDirection
        val eng = engine
        val list = placements()
        if (dir == 0 || eng == null || list.isEmpty()) return

        var pl = findPlacement(playheadMs, list) ?: return
        var fallbackSourceMs = (pl.clip.sourceInMs + (playheadMs - pl.timelineStartMs))
            .coerceIn(pl.clip.sourceInMs, pl.clip.sourceOutMs)

        // Cek batas sebelum masuk ke klip tetangga saat mundur di titik potong
        if (dir < 0 && playheadMs <= pl.timelineStartMs + 2L) {
            if (pl.index == 0) {
                stopHold()
                return
            }
            pl = list[pl.index - 1]
            fallbackSourceMs = (pl.clip.sourceOutMs - pl.clip.frameDeltaMs).coerceAtLeast(pl.clip.sourceInMs)
            playheadMs = pl.timelineEndMs - pl.clip.frameDeltaMs
        } else if (dir > 0 && playheadMs >= pl.timelineEndMs - 2L) {
            if (pl.index >= list.lastIndex) {
                stopHold()
                return
            }
            pl = list[pl.index + 1]
            fallbackSourceMs = pl.clip.sourceInMs
            playheadMs = pl.timelineStartMs
        }

        val activePl = pl
        stepRequestInFlight = true
        eng.stepFrameInClip(
            context = this,
            sourceKey = activePl.clip.sourceKey,
            uri = activePl.clip.uri,
            direction = dir,
            fallbackSourceMs = fallbackSourceMs,
            onClipInfo = { applyClipInfoUpdate(activePl.clip.sourceKey, it) },
            onResult = { res ->
                stepRequestInFlight = false
                val outSourceMs = res.renderedPtsMs
                val crossedOutForward = dir > 0 && (res.isEos || outSourceMs >= activePl.clip.sourceOutMs - 2L)
                val crossedOutBackward = dir < 0 && outSourceMs >= 0L && outSourceMs <= activePl.clip.sourceInMs + 2L

                if (outSourceMs >= 0L) {
                    val mapped = (activePl.timelineStartMs + (outSourceMs - activePl.clip.sourceInMs))
                        .coerceIn(activePl.timelineStartMs, activePl.timelineEndMs)
                    playheadMs = mapped
                    lastScrubTimelineMs = mapped
                    timelineView.setPlayheadMs(mapped)
                    updateTimecode(mapped)
                    updateOverlayPreview(mapped)
                }

                fitPreviewAspect(activePl.clip.width, activePl.clip.height, activePl.clip.rotationDeg)
                val tag = when {
                    res.switchedClip -> "switch"
                    res.cacheHit -> "cache"
                    res.usedFlush -> "flush"
                    else -> "maju"
                }
                liveHud.text = "${if (dir > 0) "+1f" else "-1f"} ${"%.1f".format(res.decodeMs)}ms • $tag(${res.cachedCount}f)"

                diagnostics.recordStep(
                    dir = dir,
                    isPlay = false,
                    switched = res.switchedClip,
                    switchMs = res.clipSwitchMs,
                    ptsMs = res.renderedPtsMs,
                    decodeMs = res.decodeMs,
                    cacheHit = res.cacheHit,
                    cachedCount = res.cachedCount,
                    usedFlush = res.usedFlush,
                    skipped = res.framesSkipped,
                    ok = res.success,
                    late = false,
                    clipName = activePl.clip.displayName
                )
                updateDiagDot()

                if (stepAudioSyncPending && holdDirection == 0) {
                    stepAudioSyncPending = false
                    scheduleAudioSync(60L)
                }

                if (holdDirection != dir || (!res.success && !crossedOutForward && !crossedOutBackward)) {
                    stopHold()
                    return@stepFrameInClip
                }

                val curList = placements()
                if (crossedOutForward) {
                    if (activePl.index < curList.lastIndex) {
                        val nextPl = curList[activePl.index + 1]
                        playheadMs = nextPl.timelineStartMs
                        timelineView.setPlayheadMs(playheadMs)
                        updateTimecode(playheadMs)
                        updateOverlayPreview(playheadMs)
                        scrubTimelineTo(playheadMs, ScrubMode.SETTLE_EXACT, recordDiag = true)
                    } else {
                        stopHold()
                        return@stepFrameInClip
                    }
                } else if (crossedOutBackward && activePl.index == 0) {
                    stopHold()
                    return@stepFrameInClip
                }

                lastHoldPtsMs = outSourceMs
                val targetIntervalMs = activePl.clip.frameDeltaMs * 2L
                val delayMs = (targetIntervalMs - res.decodeMs.toLong()).coerceAtLeast(0L)
                handler.postDelayed(stepRunnable, delayMs)
            }
        )
    }

    private fun togglePlayback() {
        if (isPlaying || playbackStartPending) {
            if (isPlaying) {
                playbackTransitionOrigin = "pause"
                diagnostics.recordPlaybackPause(System.nanoTime())
            }
            stopPlayback()
            scheduleAudioSync(80L)
            return
        }
        val total = totalDurationMs()
        if (clips.isEmpty() || total <= 0L) {
            Toast.makeText(this, "Tambahkan video dulu", Toast.LENGTH_SHORT).show()
            return
        }
        stopHold()
        // Cancel a pending scrub once when entering playback; subsequent PLAY_FRAME
        // ticks must preserve the native wall-clock pacing state.
        engine?.cancelInFlightFrame()
        timelineView.stopFling()
        if (playheadMs >= total - 40L) {
            playheadMs = 0L
            timelineView.setPlayheadMs(0L)
            updateTimecode(0L)
        }
        val active = findPlacement(playheadMs) ?: return
        val sourceMs = (active.clip.sourceInMs + (playheadMs - active.timelineStartMs))
            .coerceIn(active.clip.sourceInMs, active.clip.sourceOutMs)
        // A scrub/step may have queued a delayed paused sync. Cancel it before audio startup.
        handler.removeCallbacks(audioSyncRunnable)
        stepAudioSyncPending = false
        diagnostics.recordInfo("AUDIO_SYNC_CANCELLED", "reason=play_tap")
        playbackStartPending = true
        playbackTapNs = System.nanoTime()
        playbackAudioReadyNs = 0L
        playbackFirstFrameTraceLogged = false
        diagnostics.recordInfo("PLAY_START_TRACE", "origin=$playbackTransitionOrigin playhead=${playheadMs}ms source=${sourceMs}ms")
        diagnostics.recordPlaybackPlayTap(playbackTapNs)
        btnPlay.setIconType(IconView.Type.PAUSE)
        playbackAudio.play(active.clip.sourceKey, active.clip.uri, sourceMs) {
            handler.post {
                if (!playbackStartPending) return@post
                playbackAudioReadyNs = System.nanoTime()
                diagnostics.recordInfo(
                    "PLAY_AUDIO_READY_TRACE",
                    "origin=$playbackTransitionOrigin tapToReadyMs=${if (playbackTapNs > 0L) (playbackAudioReadyNs - playbackTapNs) / 1_000_000.0 else -1.0}"
                )
                diagnostics.recordPlaybackAudioReady(playbackAudioReadyNs)
                playbackStartPending = false
                beginPlaybackAfterAudioReady()
            }
        }
    }

    private fun beginPlaybackAfterAudioReady() {
        if (isFinishing || isDestroyed || isPlaying) return
        playbackSessionGeneration++
        diagnostics.recordPlaybackResume(System.nanoTime())
        playbackPendingRetries = 0
        playbackRetryStartNs = 0L
        val active = findPlacement(playheadMs)
        // The currently visible frame is the playback origin. Do not reset this
        // to -1: doing so bypasses audio-clock pacing and immediately triggers
        // the expensive native startup/queue-prime call on the first vsync.
        lastPlaybackSourcePtsMs = active?.let {
            (it.clip.sourceInMs + (playheadMs - it.timelineStartMs)).coerceAtLeast(0L)
        } ?: -1L
        isPlaying = true
        lastPlayStepWallMs = SystemClock.elapsedRealtime()
        playbackRequestInFlight = false
        playbackRetryPending = false
        playbackFirstFramePending = true
        playbackFrameDoneNs = 0L
        playbackGateRemainingAtDoneMs = 0L
        playbackLastCallbackFinishNs = 0L
        playbackCycleSampleCount = 0
        playbackCycleWorkerTotalMs = 0.0
        playbackCycleWorkerMaxMs = 0.0
        playbackCycleDispatchTotalMs = 0.0
        playbackCycleDispatchMaxMs = 0.0
        playbackCycleMainTotalMs = 0.0
        playbackCycleMainMaxMs = 0.0
        playbackCycleHandoffTotalMs = 0.0
        playbackCycleHandoffMaxMs = 0.0
        // Scheduler windows must never span a pause/resume boundary.
        // Otherwise idle time is incorrectly reported as audio-gate or vsync wait.
        playbackSchedulerSampleCount = 0
        playbackGateWaitTotalMs = 0.0
        playbackGateWaitMaxMs = 0.0
        playbackVsyncWaitTotalMs = 0.0
        playbackVsyncWaitMaxMs = 0.0
        playbackImmediateRequests = 0
        playbackVsyncRequests = 0
        Choreographer.getInstance().postFrameCallback(playbackFrameCallback)
    }

    private fun stopPlayback() {
        playbackSessionGeneration++
        playbackStartPending = false
        engine?.cancelInFlightFrame()
        playbackPendingRetries = 0
        playbackAudio.pause()
        if (!isPlaying) {
            btnPlay.setIconType(IconView.Type.PLAY)
            return
        }
        isPlaying = false
        Choreographer.getInstance().removeFrameCallback(playbackFrameCallback)
        handler.removeCallbacks(playRunnable)
        lastPlaybackSourcePtsMs = -1L
        playbackRequestInFlight = false
        playbackRetryPending = false
        playbackFirstFramePending = false
        playbackFrameDoneNs = 0L
        playbackGateRemainingAtDoneMs = 0L
        btnPlay.setIconType(IconView.Type.PLAY)
    }

    private fun runNextPlayFrame(isRetry: Boolean = false) {
        diagnostics.tracePlayLoopEntry()
        if (!isPlaying || playbackRequestInFlight || playbackRetryPending) return
        val playbackSession = playbackSessionGeneration
        val eng = engine ?: return stopPlayback()
        val list = placements()
        if (list.isEmpty()) return stopPlayback()

        var pl = findPlacement(playheadMs, list) ?: return stopPlayback()
        var fallbackSourceMs = (pl.clip.sourceInMs + (playheadMs - pl.timelineStartMs))
            .coerceIn(pl.clip.sourceInMs, pl.clip.sourceOutMs)

        if (playheadMs >= pl.timelineEndMs - 2L) {
            if (pl.index >= list.lastIndex) {
                stopPlayback()
                return
            }
            pl = list[pl.index + 1]
            fallbackSourceMs = pl.clip.sourceInMs
            playheadMs = pl.timelineStartMs
        }

        val activePl = pl
        playbackRequestInFlight = true
        val playRequestNs = System.nanoTime()
        val handoffGapMs = if (playbackLastCallbackFinishNs > 0L) {
            (playRequestNs - playbackLastCallbackFinishNs).coerceAtLeast(0L) / 1_000_000.0
        } else 0.0
        val workerCompletedAtNs = java.util.concurrent.atomic.AtomicLong(0L)
        diagnostics.recordPlayRequest(playRequestNs)
        diagnostics.recordPlaybackFirstRequest(playRequestNs)

        val stepStartWall = SystemClock.elapsedRealtime()

        diagnostics.tracePlayStepRequest()
        eng.stepFrameInClip(
            context = this,
            sourceKey = activePl.clip.sourceKey,
            uri = activePl.clip.uri,
            direction = 3,
            fallbackSourceMs = fallbackSourceMs,
            onClipInfo = { applyClipInfoUpdate(activePl.clip.sourceKey, it) },
            onWorkerComplete = { workerResult ->
                // A worker may finish after pause and even after a new resume began.
                // Never let an old session publish a PTS or release the new request gate.
                if (playbackSession == playbackSessionGeneration) {
                    workerCompletedAtNs.set(System.nanoTime())
                    // Publish the native presentation PTS before opening the request gate.
                    // The main-thread Choreographer may run before onResult is delivered;
                    // without this early publication it can evaluate the audio gate against
                    // the previous frame and schedule the next decode too early.
                    if (isPlaying && workerResult.renderedPtsMs >= 0L) {
                        lastPlaybackSourcePtsMs = workerResult.renderedPtsMs
                    }
                    playbackRequestInFlight = false
                }
            },
            onResult = { res ->
                val callbackStartNs = System.nanoTime()
                diagnostics.recordPlaybackNativeCallback(callbackStartNs)
                diagnostics.tracePlayStepCallback(!isPlaying)
                if (playbackSession != playbackSessionGeneration || !isPlaying) return@stepFrameInClip
                diagnostics.recordPlaybackQueue(res.playbackReadyDepth, res.playbackQueueUnderflows, res.playbackPreparedFrames, res.playbackPresentedFrames)
                // A single non-blocking decoder poll may only feed input and have
                // no output ready yet. Retry asynchronously instead of stopping.
                if (!res.success && !res.isEos && res.renderedPtsMs < 0L) {
                    diagnostics.tracePlayPendingRetry()
                    playbackPendingRetries++
                    if (playbackRetryStartNs == 0L) playbackRetryStartNs = System.nanoTime()
                    if (playbackPendingRetries <= 5 || playbackPendingRetries % 10 == 0) {
                        diagnostics.recordInfo(
                            "PLAY_RETRY_RESULT",
                            "session=" + playbackSessionGeneration +
                                " count=" + playbackPendingRetries +
                                " success=" + res.success +
                                " eos=" + res.isEos +
                                " pts=" + res.renderedPtsMs +
                                " skipped=" + res.framesSkipped +
                                " readyDepth=" + res.playbackReadyDepth +
                                " underflows=" + res.playbackQueueUnderflows +
                                " retryAgeMs=" + "%.1f".format((System.nanoTime() - playbackRetryStartNs) / 1_000_000.0) +
                                " nativeMs=" + "%.1f".format(res.nativeWallMs) +
                                " queued=" + res.decoderQueuedBuffers + " dequeued=" + res.decoderDequeuedBuffers +
                                " outTimeout=" + res.decoderOutputTimeouts +
                                " inputStatus=" + res.decoderInputStatus + " outputStatus=" + res.decoderOutputStatus +
                                " lastQueuedPts=" + res.decoderLastQueuedPtsUs / 1000L +
                                " extractorPts=" + res.decoderExtractorSamplePtsUs / 1000L +
                                " resumeTarget=" + res.decoderResumeTargetUs / 1000L +
                                " firstOutput=" + res.decoderResumeFirstOutputPtsUs / 1000L +
                                " firstEligible=" + res.decoderResumeFirstEligiblePtsUs / 1000L
                        )
                    }
                    schedulePlaybackRetry()
                    return@stepFrameInClip
                }
                val outSourceMs = res.renderedPtsMs
                val endClip = res.isEos || (outSourceMs >= activePl.clip.sourceOutMs - 2L)
                val wallElapsed = SystemClock.elapsedRealtime() - stepStartWall
                val late = wallElapsed > (maxOf(33L, activePl.clip.frameDeltaMs) + 10L)

                // A bounded native poll may return before MediaCodec has produced
                // the next output. Keep the playhead and decoder state; retry shortly.
                if (!res.success && !res.isEos && res.framesSkipped < 0) {
                    diagnostics.tracePlayPendingRetry()
                    playbackPendingRetries++
                    if (playbackPendingRetries <= 90) {
                        schedulePlaybackRetry()
                        return@stepFrameInClip
                    }
                } else if (outSourceMs >= 0L) {
                    playbackPendingRetries = 0
                    playbackRetryStartNs = 0L
                }

                if (outSourceMs >= 0L) {
                    lastPlaybackSourcePtsMs = outSourceMs
                    // Keep the independent audio clock aligned to the actual
                    // source PTS presented by the video decoder.
                    playbackAudio.syncToVideoPosition(activePl.clip.sourceKey, outSourceMs)
                    if (res.presentedAtNs > 0L) {
                        if (!playbackFirstFrameTraceLogged) {
                            playbackFirstFrameTraceLogged = true
                            val callbackToPresentMs = (res.presentedAtNs - callbackStartNs) / 1_000_000.0
                            val tapToPresentMs = if (playbackTapNs > 0L) (res.presentedAtNs - playbackTapNs) / 1_000_000.0 else -1.0
                            val readyToPresentMs = if (playbackAudioReadyNs > 0L) (res.presentedAtNs - playbackAudioReadyNs) / 1_000_000.0 else -1.0
                            diagnostics.recordInfo(
                                "PLAY_FIRST_FRAME_TRACE",
                                "origin=$playbackTransitionOrigin pts=${outSourceMs}ms tapToPresent=${"%.1f".format(tapToPresentMs)}ms " +
                                    "readyToPresent=${"%.1f".format(readyToPresentMs)}ms callbackToPresent=${"%.1f".format(callbackToPresentMs)}ms " +
                                    "native=${"%.1f".format(res.nativeWallMs)}ms queue=${"%.1f".format(res.workerQueueMs)}ms " +
                                    "callbackWait=${"%.1f".format(res.mainCallbackWaitMs)}ms " +
                                "resumeTarget=${res.decoderResumeTargetUs / 1000L}ms firstOutput=${res.decoderResumeFirstOutputPtsUs / 1000L}ms " +
                                "firstEligible=${res.decoderResumeFirstEligiblePtsUs / 1000L}ms"
                            )
                        }
                        diagnostics.recordPlaybackPresented(res.presentedAtNs)
                        diagnostics.recordPresentedFrame(res.presentedAtNs, res.decodedFrames, outSourceMs)
                    }
                    diagnostics.recordPlaybackFrame(System.nanoTime(), res.workerQueueMs, res.nativeWallMs, res.decodeMs, res.mainCallbackWaitMs, res.decoderInputWaitMs, res.decoderOutputWaitMs, res.decoderReleaseMs, res.decoderRenderMs, res.decoderInputBufferMs, res.decoderSampleReadMs, res.decoderQueueInputMs, res.decoderExtractorAdvanceMs)
                    val mapped = (activePl.timelineStartMs + (outSourceMs - activePl.clip.sourceInMs))
                        .coerceIn(activePl.timelineStartMs, activePl.timelineEndMs)
                    playheadMs = mapped
                    lastScrubTimelineMs = mapped
                    val uiNow = SystemClock.elapsedRealtime()
                    // Keep native frame presentation per-frame; throttle only UI bookkeeping.
                    if (uiNow - lastPlaybackUiUpdateWallMs >= 33L || endClip) {
                        val uiStartNs = System.nanoTime()
                        timelineView.setPlayheadMs(mapped)
                        updateTimecode(mapped)
                        updateOverlayPreview(mapped)
                        diagnostics.recordPlaybackUiUpdate((System.nanoTime() - uiStartNs) / 1_000_000f)
                        lastPlaybackUiUpdateWallMs = uiNow
                    }
                }
                val hudNow = SystemClock.elapsedRealtime()
      val updateHud = hudNow - lastPlaybackHudUpdateWallMs >= 33L || endClip
      if (updateHud) {
          lastPlaybackHudUpdateWallMs = hudNow
          liveHud.text = "PLAY ${"%.1f".format(res.decodeMs)}ms • READY ${res.playbackReadyDepth} • UNDER ${res.playbackQueueUnderflows} • PREP ${res.playbackPreparedFrames} • OUT ${res.playbackPresentedFrames}"
      }

                diagnostics.recordPipeline(
                    queueMs = res.workerQueueMs,
                    nativeWallMs = res.nativeWallMs,
                    nativeReportedMs = res.decodeMs,
          callbackWaitMs = res.mainCallbackWaitMs,
          decoderInputWaitMs = res.decoderInputWaitMs,
          decoderOutputWaitMs = res.decoderOutputWaitMs,
          decoderReleaseMs = res.decoderReleaseMs,
          decoderRenderMs = res.decoderRenderMs,
          decoderOutputTimeouts = res.decoderOutputTimeouts,
          decoderInputBufferMs = res.decoderInputBufferMs,
          decoderSampleReadMs = res.decoderSampleReadMs,
          decoderQueueInputMs = res.decoderQueueInputMs,
          decoderExtractorAdvanceMs = res.decoderExtractorAdvanceMs,
          decoderCacheCopyMs = res.decoderCacheCopyMs,
            decoderInputStatus = res.decoderInputStatus,
            decoderOutputStatus = res.decoderOutputStatus,
            decoderQueuedBuffers = res.decoderQueuedBuffers,
            decoderDequeuedBuffers = res.decoderDequeuedBuffers,
            decoderLastQueuedPtsUs = res.decoderLastQueuedPtsUs,
            decoderExtractorSamplePtsUs = res.decoderExtractorSamplePtsUs,
            decoderResumeRequests = res.decoderResumeRequests,
            decoderResumeAttempts = res.decoderResumeAttempts,
            decoderResumeSuccess = res.decoderResumeSuccess,
            decoderResumeFailures = res.decoderResumeFailures,
            decoderResumeTargetUs = res.decoderResumeTargetUs,
            decoderResumeFirstOutputPtsUs = res.decoderResumeFirstOutputPtsUs
                )

                diagnostics.recordStep(
                    dir = 1,
                    isPlay = true,
                    switched = res.switchedClip,
                    switchMs = res.clipSwitchMs,
                    ptsMs = outSourceMs,
                    decodeMs = res.decodeMs,
                    cacheHit = res.cacheHit,
                    cachedCount = res.cachedCount,
                    usedFlush = res.usedFlush,
                    skipped = res.framesSkipped,
                    ok = res.success,
                    late = late,
                    clipName = activePl.clip.displayName
                )
                if (updateHud) updateDiagDot()

                if (endClip) {
                    val curList = placements()
                    if (activePl.index < curList.lastIndex) {
                        val nextPl = curList[activePl.index + 1]
                        playheadMs = nextPl.timelineStartMs
                        timelineView.setPlayheadMs(playheadMs)
                        updateTimecode(playheadMs)
                        updateOverlayPreview(playheadMs)
                        // Continue on the next 30fps Choreographer deadline.
                    } else {
                        stopPlayback()
                    }
                    return@stepFrameInClip
                }

                if (!res.success) {
                    stopPlayback()
                    return@stepFrameInClip
                }

                lastPlayStepWallMs = SystemClock.elapsedRealtime()
                val completedNs = System.nanoTime()
                val workerDoneNs = workerCompletedAtNs.get()
                if (workerDoneNs > 0L) {
                    recordPlaybackCycleSample(
                        workerMs = (workerDoneNs - playRequestNs).coerceAtLeast(0L) / 1_000_000.0,
                        dispatchMs = (callbackStartNs - workerDoneNs).coerceAtLeast(0L) / 1_000_000.0,
                        mainMs = (completedNs - callbackStartNs).coerceAtLeast(0L) / 1_000_000.0,
                        handoffMs = handoffGapMs
                    )
                }
                playbackLastCallbackFinishNs = completedNs
                val audioNowMs = playbackAudio.clockPositionMs()
                val nextPtsMs = lastPlaybackSourcePtsMs + PLAYBACK_FRAME_INTERVAL_MS
                val remainingMs = if (audioNowMs >= 0L) {
                    (nextPtsMs - PLAYBACK_AUDIO_EARLY_TOLERANCE_MS - audioNowMs).coerceAtLeast(0L)
                } else 0L
                playbackFrameDoneNs = completedNs
                playbackGateRemainingAtDoneMs = remainingMs
                // Re-check the audio deadline immediately after the completed frame.
                // This avoids losing up to one display-vsync when the decoder finishes
                // just before the next audio presentation slot. The audio clock remains
                // the gate, so this does not turn playback into an unpaced decode loop.
                if (isPlaying && isPlaybackFrameDueFromAudioClock()) {
                    recordPlaybackSchedulerSample(0.0, 0.0, immediate = true)
                    playbackFrameDoneNs = 0L
                    runNextPlayFrame()
                }
            }
        )
    }

    private fun recordPlaybackCycleSample(
        workerMs: Double,
        dispatchMs: Double,
        mainMs: Double,
        handoffMs: Double
    ) {
        playbackCycleSampleCount++
        playbackCycleWorkerTotalMs += workerMs
        playbackCycleWorkerMaxMs = maxOf(playbackCycleWorkerMaxMs, workerMs)
        playbackCycleDispatchTotalMs += dispatchMs
        playbackCycleDispatchMaxMs = maxOf(playbackCycleDispatchMaxMs, dispatchMs)
        playbackCycleMainTotalMs += mainMs
        playbackCycleMainMaxMs = maxOf(playbackCycleMainMaxMs, mainMs)
        playbackCycleHandoffTotalMs += handoffMs
        playbackCycleHandoffMaxMs = maxOf(playbackCycleHandoffMaxMs, handoffMs)
        if (playbackCycleSampleCount >= 30) {
            val n = playbackCycleSampleCount.toDouble()
            diagnostics.recordInfo(
                "PLAY_CYCLE",
                "samples=$playbackCycleSampleCount " +
                    "workerAvg=${"%.1f".format(playbackCycleWorkerTotalMs / n)}ms workerMax=${"%.1f".format(playbackCycleWorkerMaxMs)}ms " +
                    "dispatchAvg=${"%.1f".format(playbackCycleDispatchTotalMs / n)}ms dispatchMax=${"%.1f".format(playbackCycleDispatchMaxMs)}ms " +
                    "mainWorkAvg=${"%.1f".format(playbackCycleMainTotalMs / n)}ms mainWorkMax=${"%.1f".format(playbackCycleMainMaxMs)}ms " +
                    "requestGapAvg=${"%.1f".format(playbackCycleHandoffTotalMs / n)}ms requestGapMax=${"%.1f".format(playbackCycleHandoffMaxMs)}ms"
            )
            playbackCycleSampleCount = 0
            playbackCycleWorkerTotalMs = 0.0
            playbackCycleWorkerMaxMs = 0.0
            playbackCycleDispatchTotalMs = 0.0
            playbackCycleDispatchMaxMs = 0.0
            playbackCycleMainTotalMs = 0.0
            playbackCycleMainMaxMs = 0.0
            playbackCycleHandoffTotalMs = 0.0
            playbackCycleHandoffMaxMs = 0.0
        }
    }

    private fun recordPlaybackSchedulerSample(gateWaitMs: Double, vsyncWaitMs: Double, immediate: Boolean) {
        playbackSchedulerSampleCount++
        playbackGateWaitTotalMs += gateWaitMs
        playbackGateWaitMaxMs = maxOf(playbackGateWaitMaxMs, gateWaitMs)
        playbackVsyncWaitTotalMs += vsyncWaitMs
        playbackVsyncWaitMaxMs = maxOf(playbackVsyncWaitMaxMs, vsyncWaitMs)
        if (immediate) playbackImmediateRequests++ else playbackVsyncRequests++
        if (playbackSchedulerSampleCount >= 30) {
            val n = playbackSchedulerSampleCount.toDouble()
            diagnostics.recordInfo(
                "PLAY_SCHEDULER",
                "samples=$playbackSchedulerSampleCount gateAvg=${"%.1f".format(playbackGateWaitTotalMs / n)}ms " +
                    "gateMax=${"%.1f".format(playbackGateWaitMaxMs)}ms vsyncAvg=${"%.1f".format(playbackVsyncWaitTotalMs / n)}ms " +
                    "vsyncMax=${"%.1f".format(playbackVsyncWaitMaxMs)}ms immediate=$playbackImmediateRequests choreographer=$playbackVsyncRequests (gate/vsync=estimasi dari interval callback)"
            )
            playbackSchedulerSampleCount = 0
            playbackGateWaitTotalMs = 0.0
            playbackGateWaitMaxMs = 0.0
            playbackVsyncWaitTotalMs = 0.0
            playbackVsyncWaitMaxMs = 0.0
            playbackImmediateRequests = 0
            playbackVsyncRequests = 0
        }
    }

    private fun scheduleAudioSync(delayMs: Long = 80L) {
        handler.removeCallbacks(audioSyncRunnable)
        if (!isPlaying && !playbackStartPending) {
            handler.postDelayed(audioSyncRunnable, delayMs.coerceAtLeast(0L))
        }
    }

    private fun stopAllMotion() {
        stopPlayback()
        stopHold()
    }

    // ==================== DIALOG MENU (LAPISAN, PROXY FPS, AUTO CUT, DIAGNOSTIK) ====================

    private fun showProjectMenu() {
        val opts = arrayOf(
            "Tambah Klip Video",
            "Reset Proyek (Kosongkan Timeline)",
            "Buka Diagnostik"
        )
        showDarkListDialog("Project 1", opts) { which ->
            when (which) {
                0 -> launchVideoPicker(clips.size)
                1 -> {
                    stopAllMotion()
                    pushUndoSnapshot()
                    clips.clear()
                    overlays.clear()
                    selectedClipId = null
                    selectedOverlayId = null
                    playheadMs = 0L
                    engine?.closeClip()
                    refreshUiState()
                    diagnostics.recordInfo("PROJECT_RESET", "Timeline dikosongkan")
                }
                2 -> showDiagnosticDialog(false)
            }
        }
    }

    private fun showLayersDialog() {
        val opts = mutableListOf(
            "+ Tambah Klip Video (Ujung Timeline)",
            "+ Tambah Lapisan Teks (di Playhead)"
        )
        if (selectedOverlayId != null) opts.add("Hapus Lapisan Teks Terpilih")
        if (overlays.isNotEmpty()) opts.add("Hapus Semua Lapisan Teks")

        showDarkListDialog("LAPISAN", opts.toTypedArray()) { which ->
            when (opts[which]) {
                "+ Tambah Klip Video (Ujung Timeline)" -> launchVideoPicker(clips.size)
                "+ Tambah Lapisan Teks (di Playhead)" -> showAddOverlayTextDialog()
                "Hapus Lapisan Teks Terpilih" -> {
                    pushUndoSnapshot()
                    overlays.removeAll { it.id == selectedOverlayId }
                    selectedOverlayId = null
                    refreshUiState()
                }
                "Hapus Semua Lapisan Teks" -> {
                    pushUndoSnapshot()
                    overlays.clear()
                    selectedOverlayId = null
                    refreshUiState()
                }
            }
        }
    }

    private fun showAddOverlayTextDialog() {
        val input = EditText(this).apply {
            setText("Tes")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            background = pillBg("#1C1C24", 8f, "#334155", 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Tambah Lapisan Teks")
            .setView(wrap)
            .setPositiveButton("Tambah") { _, _ ->
                val txt = input.text.toString().trim().ifEmpty { "Tes" }
                pushUndoSnapshot()
                val total = max(totalDurationMs(), 5000L)
                val dur = min(2500L, total)
                val start = playheadMs.coerceIn(0L, max(0L, total - 300L))
                val ov = OverlayItem("ov_${UUID.randomUUID().toString().take(6)}", txt, start, dur)
                overlays.add(ov)
                selectedOverlayId = ov.id
                refreshUiState()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showScrubModeDialog() {
        val items = arrayOf(
            "Auto (Deteksi kecepatan jari)${if (forcedMode == null) "  ✓" else ""}",
            "Cepat (Keyframe only)${if (forcedMode == ScrubMode.FAST_SWIPE) "  ✓" else ""}",
            "Normal (Adaptif tanpa flush)${if (forcedMode == ScrubMode.NORMAL_DRAG) "  ✓" else ""}",
            "Pelan (Akurat per frame)${if (forcedMode == ScrubMode.SLOW_DRAG) "  ✓" else ""}"
        )
        showDarkListDialog("Proxy FPS / Mode Scrub", items) { which ->
            forcedMode = when (which) {
                1 -> ScrubMode.FAST_SWIPE
                2 -> ScrubMode.NORMAL_DRAG
                3 -> ScrubMode.SLOW_DRAG
                else -> null
            }
            proxyLabelView.text = when (forcedMode) {
                ScrubMode.FAST_SWIPE -> "Proxy: Cepat"
                ScrubMode.NORMAL_DRAG -> "Proxy: Norm"
                ScrubMode.SLOW_DRAG -> "Proxy: Pelan"
                else -> "Proxy FPS"
            }
            diagnostics.recordInfo("MODE_CHANGE", "forcedMode=${forcedMode?.name ?: "AUTO"}")
            Toast.makeText(this, "Mode: ${forcedMode?.label ?: "AUTO"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showClipActionsDialog() {
        if (clips.isEmpty()) {
            Toast.makeText(this, "Belum ada klip video", Toast.LENGTH_SHORT).show()
            return
        }
        val opts = arrayOf(
            "Potong di Playhead (Split)",
            "Buang Bagian Kiri (Trim Start)",
            "Buang Bagian Kanan (Trim End)",
            "Duplikat Klip Terpilih",
            "Tambah Klip Baru di Sini",
            "Hapus Klip Terpilih"
        )
        showDarkListDialog("AUTO CUT / Aksi Klip", opts) { which ->
            when (which) {
                0 -> splitClipAtPlayhead()
                1 -> trimSelectedClipEdge(trimLeft = true)
                2 -> trimSelectedClipEdge(trimLeft = false)
                3 -> duplicateSelectedClip()
                4 -> {
                    val pl = findPlacement(playheadMs)
                    launchVideoPicker((pl?.index ?: -1) + 1)
                }
                5 -> deleteSelectedClip()
            }
        }
    }

    private fun showDarkListDialog(title: String, items: Array<String>, onSelect: (Int) -> Unit) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items) { _, which -> onSelect(which) }
            .setNegativeButton("Tutup", null)
            .create()
        dialog.window?.setBackgroundDrawable(pillBg("#14141A", 14f, "#2E2E3B", 1f))
        dialog.show()
    }

    private fun showDiagnosticDialog(fromExport: Boolean) {
        var presentationDiag: LongArray? = null
        fun currentReport(): String = diagnostics.buildReport(
            clips = clips,
            overlays = overlays,
            forcedMode = forcedMode,
            splitCount = splitCount,
            playheadMs = playheadMs,
            totalDurationMs = totalDurationMs(),
            presentationDiag = presentationDiag
        )
        val report = currentReport()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1117"))
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }

        val header = TextView(this).apply {
            text = if (fromExport) "CUPCAKE Diagnostik & Ringkasan Proyek" else "CUPCAKE Diagnostik Engine"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        container.addView(header)

        val sub = TextView(this).apply {
            text = "Tekan Salin Laporan lalu tempel langsung ke ChatGPT / Gemini."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, dp(2), 0, dp(8))
        }
        container.addView(sub)

        val scroll = ScrollView(this).apply {
            background = pillBg("#090B10", 8f, "#252B36", 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(360)
            )
        }
        val reportView = TextView(this).apply {
            text = report
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        scroll.addView(reportView)
        container.addView(scroll)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val dlg = AlertDialog.Builder(this).setView(container).create()
        dlg.window?.setBackgroundDrawable(pillBg("#0F1117", 14f, "#2C3340", 1f))

        val btnReset = TextView(this).apply {
            text = "Reset Log"
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pillBg("#26171A", 10f, "#5C2B30", 1f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                diagnostics.reset()
                updateDiagDot()
                presentationDiag = null
                reportView.text = currentReport()
                engine?.getPresentationDiagnostics { snapshot ->
                    presentationDiag = snapshot
                    if (dlg.isShowing) reportView.text = currentReport()
                }
                Toast.makeText(this@MainActivity, "Log diagnostik direset", Toast.LENGTH_SHORT).show()
            }
        }
        val btnCopy = TextView(this).apply {
            text = "Salin Laporan"
            setTextColor(Color.parseColor("#050507"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pillBg("#34D399", 10f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginStart = dp(8)
            }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CUPCAKE Diagnostik", reportView.text))
                Toast.makeText(this@MainActivity, "Laporan diagnostik disalin!", Toast.LENGTH_SHORT).show()
            }
        }
        val btnClose = TextView(this).apply {
            text = "Tutup"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = pillBg("#1E2430", 10f, "#333D4E", 1f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { dlg.dismiss() }
        }

        btnRow.addView(btnReset)
        btnRow.addView(btnCopy)
        btnRow.addView(btnClose)
        container.addView(btnRow)
        dlg.show()
        engine?.getPresentationDiagnostics { snapshot ->
            presentationDiag = snapshot
            if (dlg.isShowing) reportView.text = currentReport()
        }
    }

    // ==================== UI SYNC HELPERS ====================

    private fun refreshUiState() {
        val hasClip = clips.isNotEmpty()
        emptyHint.visibility = if (hasClip) View.GONE else View.VISIBLE
        btnPrev.isEnabled = hasClip; btnPrev.alpha = if (hasClip) 1f else 0.4f
        btnNext.isEnabled = hasClip; btnNext.alpha = if (hasClip) 1f else 0.4f
        btnPlay.alpha = if (hasClip) 1f else 0.4f
        btnUndo.alpha = if (undoStack.isNotEmpty()) 1f else 0.35f
        btnRedo.alpha = if (redoStack.isNotEmpty()) 1f else 0.35f
        refreshTimelineData()
        updateTimecode(playheadMs)
        updateOverlayPreview(playheadMs)
        updateDiagDot()
    }

    private fun refreshTimelineData() {
        timelineView.setData(placements(), overlays, selectedClipId, selectedOverlayId)
        timelineView.setPlayheadMs(playheadMs)
    }

    private fun updateTimecode(posMs: Long) {
        val total = totalDurationMs()
        val fps = findPlacement(posMs)?.clip?.fps ?: 30f
        timecodeText.text = "${formatTimecode(posMs, fps, total >= 60_000L)} / ${formatTimecode(total, fps, total >= 60_000L)}"
    }

    private fun formatTimecode(ms: Long, fps: Float, showMinutes: Boolean): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val safeFps = fps.coerceIn(10f, 120f)
        val frame = (((safe % 1000L) / 1000f) * safeFps).toInt().coerceIn(0, safeFps.toInt() - 1)
        return if (showMinutes) {
            "%02d:%02d:%02d".format(totalSec / 60L, totalSec % 60L, frame)
        } else {
            "%02d:%02d".format(totalSec, frame)
        }
    }

    private fun updateOverlayPreview(posMs: Long) {
        val active = overlays.lastOrNull { posMs in it.startMs..it.endMs }
        if (active != null && clips.isNotEmpty()) {
            overlayTextView.text = active.text
            overlayTextView.visibility = View.VISIBLE
        } else {
            overlayTextView.visibility = View.GONE
        }
    }

    private fun updateDiagDot() {
        diagDot.visibility = if (diagnostics.eventCount() > 0) View.VISIBLE else View.GONE
    }

    private fun fitPreviewAspect(w: Int, h: Int, rotationDeg: Int) {
        previewBox.post {
            val boxW = previewBox.width
            val boxH = previewBox.height
            if (boxW <= 0 || boxH <= 0 || w <= 0 || h <= 0) return@post
            val rot = rotationDeg == 90 || rotationDeg == 270
            val vw = if (rot) h else w
            val vh = if (rot) w else h
            val scale = min(boxW.toFloat() / vw, boxH.toFloat() / vh)
            textureView.layoutParams = FrameLayout.LayoutParams(
                (vw * scale).toInt().coerceAtLeast(1),
                (vh * scale).toInt().coerceAtLeast(1),
                Gravity.CENTER
            )
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun pillBg(
        fillHex: String,
        radiusDp: Float,
        strokeHex: String? = null,
        strokeDp: Float = 0f
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeDp > 0f) {
                setStroke((strokeDp * resources.displayMetrics.density).roundToInt(), Color.parseColor(strokeHex))
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    override fun onPause() {
        super.onPause()
        stopAllMotion()
    }

    override fun onDestroy() {
        stopAllMotion()
        playbackAudio.release()
        engine?.release()
        engine = null
        thumbCache.clear()
        ioExecutor.shutdownNow()
        val old = activeSurface
        activeSurface = null
        try { old?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    // ==================== CUSTOM VECTOR ICON VIEW ====================

    private class IconView(
        context: Context,
        private var type: Type,
        private val tint: Int
    ) : View(context) {
        enum class Type {
            BACK, UNDO, REDO, PLAY, PAUSE, EXPAND_VERT,
            LAYERS, PROXY_FILM, LIGHTNING, SCISSORS, DIAGNOSTIC
        }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.FILL
        }
        private val path = Path()
        private val rect = RectF()

        fun setIconType(newType: Type) {
            type = newType
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val s = min(w, h) * 0.42f
            paint.strokeWidth = max(2f, min(w, h) * 0.065f)
            path.reset()

            when (type) {
                Type.BACK -> {
                    path.moveTo(cx + s * 0.25f, cy - s * 0.45f)
                    path.lineTo(cx - s * 0.25f, cy)
                    path.lineTo(cx + s * 0.25f, cy + s * 0.45f)
                    canvas.drawPath(path, paint)
                }
                Type.UNDO -> {
                    rect.set(cx - s * 0.55f, cy - s * 0.35f, cx + s * 0.55f, cy + s * 0.65f)
                    canvas.drawArc(rect, -165f, 175f, false, paint)
                    path.moveTo(cx - s * 0.62f, cy - s * 0.02f)
                    path.lineTo(cx - s * 0.42f, cy - s * 0.42f)
                    path.moveTo(cx - s * 0.62f, cy - s * 0.02f)
                    path.lineTo(cx - s * 0.2f, cy + s * 0.08f)
                    canvas.drawPath(path, paint)
                }
                Type.REDO -> {
                    rect.set(cx - s * 0.55f, cy - s * 0.35f, cx + s * 0.55f, cy + s * 0.65f)
                    canvas.drawArc(rect, -10f, -175f, false, paint)
                    path.moveTo(cx + s * 0.62f, cy - s * 0.02f)
                    path.lineTo(cx + s * 0.42f, cy - s * 0.42f)
                    path.moveTo(cx + s * 0.62f, cy - s * 0.02f)
                    path.lineTo(cx + s * 0.2f, cy + s * 0.08f)
                    canvas.drawPath(path, paint)
                }
                Type.PLAY -> {
                    path.moveTo(cx - s * 0.36f, cy - s * 0.55f)
                    path.lineTo(cx + s * 0.55f, cy)
                    path.lineTo(cx - s * 0.36f, cy + s * 0.55f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                Type.PAUSE -> {
                    val bw = s * 0.26f
                    val bh = s * 0.54f
                    rect.set(cx - s * 0.4f, cy - bh, cx - s * 0.4f + bw, cy + bh)
                    canvas.drawRoundRect(rect, 3f, 3f, fillPaint)
                    rect.set(cx + s * 0.4f - bw, cy - bh, cx + s * 0.4f, cy + bh)
                    canvas.drawRoundRect(rect, 3f, 3f, fillPaint)
                }
                Type.EXPAND_VERT -> {
                    canvas.drawLine(cx, cy - s * 0.5f, cx, cy + s * 0.5f, paint)
                    path.moveTo(cx - s * 0.24f, cy - s * 0.28f)
                    path.lineTo(cx, cy - s * 0.52f)
                    path.lineTo(cx + s * 0.24f, cy - s * 0.28f)
                    path.moveTo(cx - s * 0.24f, cy + s * 0.28f)
                    path.lineTo(cx, cy + s * 0.52f)
                    path.lineTo(cx + s * 0.24f, cy + s * 0.28f)
                    canvas.drawPath(path, paint)
                }
                Type.LAYERS -> {
                    rect.set(cx - s * 0.7f, cy - s * 0.75f, cx + s * 0.7f, cy + s * 0.75f)
                    canvas.drawRoundRect(rect, 4f, 4f, paint)
                    for (i in -1..1) {
                        val y = cy + i * s * 0.34f
                        canvas.drawLine(cx - s * 0.48f, y, cx + s * 0.48f, y, paint)
                    }
                }
                Type.PROXY_FILM -> {
                    rect.set(cx - s * 0.85f, cy - s * 0.62f, cx + s * 0.85f, cy + s * 0.62f)
                    fillPaint.color = Color.parseColor("#3B2B1F")
                    canvas.drawRoundRect(rect, 5f, 5f, fillPaint)
                    fillPaint.color = tint
                    canvas.drawRoundRect(rect, 5f, 5f, paint)
                    for (i in -2..2) {
                        val x = cx + i * s * 0.3f
                        canvas.drawRect(x - s * 0.08f, cy - s * 0.48f, x + s * 0.08f, cy - s * 0.32f, fillPaint)
                        canvas.drawRect(x - s * 0.08f, cy + s * 0.32f, x + s * 0.08f, cy + s * 0.48f, fillPaint)
                    }
                }
                Type.LIGHTNING -> {
                    path.moveTo(cx + s * 0.15f, cy - s * 0.9f)
                    path.lineTo(cx - s * 0.55f, cy + s * 0.08f)
                    path.lineTo(cx + s * 0.04f, cy + s * 0.08f)
                    path.lineTo(cx - s * 0.22f, cy + s * 0.92f)
                    path.lineTo(cx + s * 0.58f, cy - s * 0.14f)
                    path.lineTo(cx - s * 0.02f, cy - s * 0.14f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                Type.SCISSORS -> {
                    canvas.drawCircle(cx - s * 0.48f, cy - s * 0.4f, s * 0.26f, paint)
                    canvas.drawCircle(cx - s * 0.48f, cy + s * 0.4f, s * 0.26f, paint)
                    canvas.drawLine(cx - s * 0.25f, cy - s * 0.24f, cx + s * 0.72f, cy + s * 0.48f, paint)
                    canvas.drawLine(cx - s * 0.25f, cy + s * 0.24f, cx + s * 0.72f, cy - s * 0.48f, paint)
                }
                Type.DIAGNOSTIC -> {
                    path.moveTo(cx - s * 0.75f, cy)
                    path.lineTo(cx - s * 0.28f, cy)
                    path.lineTo(cx - s * 0.08f, cy - s * 0.42f)
                    path.lineTo(cx + s * 0.18f, cy + s * 0.45f)
                    path.lineTo(cx + s * 0.36f, cy)
                    path.lineTo(cx + s * 0.75f, cy)
                    canvas.drawPath(path, paint)
                }
            }
        }
    }

    // ==================== LIGHTWEIGHT FILMSTRIP THUMBNAIL CACHE ====================

    private class ThumbnailStripCache(
        private val executor: java.util.concurrent.ExecutorService,
        private val onLoaded: () -> Unit
    ) {
        private val maxBytes = 8 * 1024 * 1024
        private val cache = object : LruCache<String, Bitmap>(maxBytes) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
        private val pendingKeys = HashSet<String>()
        private val lock = Any()

        fun getOrRequest(uri: Uri, sourceKey: String, sourceMs: Long, targetHeightPx: Int): Bitmap? {
            val bucketMs = (sourceMs / 1000L) * 1000L
            val key = "$sourceKey#$bucketMs"
            val hit = cache.get(key)
            if (hit != null && !hit.isRecycled) return hit

            synchronized(lock) {
                if (pendingKeys.size > 40 || !pendingKeys.add(key)) return null
            }

            executor.execute {
                val mmr = MediaMetadataRetriever()
                try {
                    // Uri hanya bisa dibuka via FileDescriptor jika Context dipakai; kita simpan holder di luar
                    val ctx = currentAppContext ?: return@execute
                    mmr.setDataSource(ctx, uri)
                    val safeH = targetHeightPx.coerceIn(48, 120)
                    val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        try {
                            mmr.getScaledFrameAtTime(
                                bucketMs * 1000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                safeH * 2,
                                safeH
                            )
                        } catch (_: Throwable) {
                            mmr.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }
                    } else {
                        mmr.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                    if (raw != null) {
                        val ratio = raw.width.toFloat() / raw.height.coerceAtLeast(1)
                        val tw = (safeH * ratio).roundToInt().coerceIn(32, 220)
                        val thumb = if (raw.height > safeH + 16) {
                            Bitmap.createScaledBitmap(raw, tw, safeH, true).also {
                                if (it != raw) raw.recycle()
                            }
                        } else raw
                        cache.put(key, thumb)
                        onLoaded()
                    }
                } catch (_: Throwable) {
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                    synchronized(lock) { pendingKeys.remove(key) }
                }
            }
            return null
        }

        fun setAppContext(context: Context) {
            currentAppContext = context.applicationContext
        }

        fun clear() {
            synchronized(lock) { pendingKeys.clear() }
            cache.evictAll()
            currentAppContext = null
        }

        @Volatile private var currentAppContext: Context? = null
    }

    // ==================== DIAGNOSTIC LOGGER (SIAP COPY KE CHATGPT) ====================

    private class DiagnosticLogger {
        private data class MetricEvent(
            val timeWall: String,
            val bucket: String,
            val dir: String,
            val targetMs: Long,
            val ptsMs: Long,
            val errMs: Long,
            val decodeMs: Float,
            val cacheHit: Boolean,
            val cachedCount: Int,
            val usedFlush: Boolean,
            val dedup: Boolean,
            val skipped: Int,
            val ok: Boolean,
            val late: Boolean,
            val clipName: String,
            val note: String = ""
        )

        private val lock = Any()
        private data class PlaybackQueueSnapshot(
            val depth: Int,
            val maxDepth: Int,
            val underflows: Long,
            val prepared: Long,
            val presented: Long
        )
        private var playbackQueueDepth = 0
        private var playbackQueueMaxDepth = 0
        private var playbackQueueUnderflows = 0L
        private var playbackQueuePrepared = 0L
        private var playbackQueuePresented = 0L

        fun recordPlaybackQueue(depth: Int, underflows: Long, prepared: Long, presented: Long) {
            synchronized(lock) {
                playbackQueueDepth = depth
                playbackQueueMaxDepth = maxOf(playbackQueueMaxDepth, depth)
                playbackQueueUnderflows = maxOf(playbackQueueUnderflows, underflows)
                playbackQueuePrepared = maxOf(playbackQueuePrepared, prepared)
                playbackQueuePresented = maxOf(playbackQueuePresented, presented)
            }
        }

        private data class PlaybackTimingSnapshot(
            val control: String,
            val requestIntervalsMs: List<Float>,
            val presentedFrames: Long,
            val presentationIntervalsMs: List<Float>,
            val uiUpdateDurationsMs: List<Float>,
            val decodedFramesPerPresentation: List<Int>,
            val playbackSpeeds: List<Float>
        )

        private data class PipelineEvent(
            val queueMs: Float,
            val nativeWallMs: Float,
            val nativeReportedMs: Float,
            val callbackWaitMs: Float,
            val decoderInputWaitMs: Float,
            val decoderOutputWaitMs: Float,
            val decoderReleaseMs: Float,
            val decoderRenderMs: Float,
            val decoderOutputTimeouts: Int,
            val decoderInputBufferMs: Float,
            val decoderSampleReadMs: Float,
            val decoderQueueInputMs: Float,
            val decoderExtractorAdvanceMs: Float,
            val decoderCacheCopyMs: Float,
                    val decoderInputStatus: Int,
                    val decoderOutputStatus: Int,
                    val decoderQueuedBuffers: Int,
                    val decoderDequeuedBuffers: Int,
                    val decoderLastQueuedPtsUs: Long,
                    val decoderExtractorSamplePtsUs: Long,
                val decoderResumeRequests: Int,
                val decoderResumeAttempts: Int,
                val decoderResumeSuccess: Int,
                val decoderResumeFailures: Int,
                val decoderResumeTargetUs: Long,
                val decoderResumeFirstOutputPtsUs: Long
        )

        private val pipelineEvents = ArrayList<PipelineEvent>(400)
        private data class PauseEvent(
            val pauseNs: Long,
            var playTapNs: Long = 0L,
            var audioReadyNs: Long = 0L,
            var resumeNs: Long = 0L,
            var firstRequestNs: Long = 0L,
            var nativeCallbackNs: Long = 0L,
            var firstPresentedNs: Long = 0L,
            var firstFrameNs: Long = 0L,
            var firstQueueMs: Float = -1f,
            var firstNativeWallMs: Float = -1f,
            var firstNativeReportedMs: Float = -1f,
            var firstCallbackWaitMs: Float = -1f,
            var firstInputWaitMs: Float = -1f,
            var firstOutputWaitMs: Float = -1f,
            var firstReleaseMs: Float = -1f,
            var firstRenderMs: Float = -1f,
            var firstInputBufferMs: Float = -1f,
            var firstSampleReadMs: Float = -1f,
            var firstQueueInputMs: Float = -1f,
            var firstExtractorAdvanceMs: Float = -1f
        )

        private val pauseEvents = ArrayList<PauseEvent>(100)
        private var activePause: PauseEvent? = null

        fun recordPlaybackPause(nowNs: Long) {
            synchronized(pauseEvents) {
                if (activePause != null) return
                val event = PauseEvent(nowNs)
                activePause = event
                synchronized(lock) { lastPlayRequestNs = 0L; lastPresentedNs = 0L; lastPresentedPtsMs = -1L }
                if (pauseEvents.size >= 100) pauseEvents.removeAt(0)
                pauseEvents.add(event)
            }
        }

        fun recordPlaybackPlayTap(nowNs: Long) {
            synchronized(pauseEvents) {
                activePause?.let { if (it.playTapNs == 0L) it.playTapNs = nowNs }
            }
        }

        fun recordPlaybackAudioReady(nowNs: Long) {
            synchronized(pauseEvents) {
                activePause?.let { if (it.audioReadyNs == 0L) it.audioReadyNs = nowNs }
            }
        }

        fun recordPlaybackResume(nowNs: Long) {
            synchronized(pauseEvents) {
                val event = activePause ?: return
                if (event.resumeNs == 0L) {
                    event.resumeNs = nowNs
                    synchronized(lock) { lastPlayRequestNs = 0L; lastPresentedNs = 0L; lastPresentedPtsMs = -1L }
                }
            }
        }

        fun recordPlaybackFirstRequest(nowNs: Long) {
            synchronized(pauseEvents) {
                activePause?.let { if (it.firstRequestNs == 0L) it.firstRequestNs = nowNs }
            }
        }

        fun recordPlaybackNativeCallback(nowNs: Long) {
            synchronized(pauseEvents) {
                activePause?.let { if (it.nativeCallbackNs == 0L) it.nativeCallbackNs = nowNs }
            }
        }

        fun recordPlaybackPresented(nowNs: Long) {
            synchronized(pauseEvents) {
                activePause?.let { if (it.firstPresentedNs == 0L) it.firstPresentedNs = nowNs }
            }
        }

        fun recordPlaybackFrame(nowNs: Long, queueMs: Float, nativeWallMs: Float, nativeReportedMs: Float, callbackWaitMs: Float, inputWaitMs: Float, outputWaitMs: Float, releaseMs: Float, renderMs: Float, inputBufferMs: Float, sampleReadMs: Float, queueInputMs: Float, extractorAdvanceMs: Float) {
            synchronized(pauseEvents) {
                val event = activePause ?: return
                if (event.resumeNs > 0L && event.firstFrameNs == 0L) {
                    event.firstFrameNs = nowNs
                    event.firstQueueMs = queueMs
                    event.firstNativeWallMs = nativeWallMs
                    event.firstNativeReportedMs = nativeReportedMs
                    event.firstCallbackWaitMs = callbackWaitMs
                    event.firstInputWaitMs = inputWaitMs
                    event.firstOutputWaitMs = outputWaitMs
                    event.firstReleaseMs = releaseMs
                    event.firstRenderMs = renderMs
                    event.firstInputBufferMs = inputBufferMs
                    event.firstSampleReadMs = sampleReadMs
                    event.firstQueueInputMs = queueInputMs
                    event.firstExtractorAdvanceMs = extractorAdvanceMs
                    activePause = null
                }
            }
        }

        fun recordPipeline(
            queueMs: Float, nativeWallMs: Float, nativeReportedMs: Float, callbackWaitMs: Float,
            decoderInputWaitMs: Float, decoderOutputWaitMs: Float, decoderReleaseMs: Float,
            decoderRenderMs: Float, decoderOutputTimeouts: Int,
            decoderInputBufferMs: Float, decoderSampleReadMs: Float, decoderQueueInputMs: Float,
            decoderExtractorAdvanceMs: Float, decoderCacheCopyMs: Float,
            decoderInputStatus: Int, decoderOutputStatus: Int,
            decoderQueuedBuffers: Int, decoderDequeuedBuffers: Int,
            decoderLastQueuedPtsUs: Long, decoderExtractorSamplePtsUs: Long,
            decoderResumeRequests: Int, decoderResumeAttempts: Int,
            decoderResumeSuccess: Int, decoderResumeFailures: Int,
            decoderResumeTargetUs: Long, decoderResumeFirstOutputPtsUs: Long        ) {
            synchronized(pipelineEvents) {
                if (pipelineEvents.size >= 400) pipelineEvents.removeAt(0)
                pipelineEvents.add(PipelineEvent(
                    queueMs, nativeWallMs, nativeReportedMs, callbackWaitMs,
                    decoderInputWaitMs, decoderOutputWaitMs, decoderReleaseMs,
                    decoderRenderMs, decoderOutputTimeouts, decoderInputBufferMs,
                    decoderSampleReadMs, decoderQueueInputMs, decoderExtractorAdvanceMs, decoderCacheCopyMs,
                        decoderInputStatus, decoderOutputStatus, decoderQueuedBuffers,
                        decoderDequeuedBuffers, decoderLastQueuedPtsUs, decoderExtractorSamplePtsUs,
                    decoderResumeRequests, decoderResumeAttempts, decoderResumeSuccess,
                    decoderResumeFailures, decoderResumeTargetUs, decoderResumeFirstOutputPtsUs                ))
            }
        }

        private val events = ArrayList<MetricEvent>(512)
        // Keep transition/scheduler traces separately from the general event ring.
        // These few records are the key evidence for diagnosing rare first-frame stalls.
        private val criticalTraceEvents = ArrayList<MetricEvent>(120)
        private val criticalTraceTags = setOf(
            "PLAY_START_TRACE", "PLAY_AUDIO_READY_TRACE", "PLAY_FIRST_FRAME_TRACE",
            "PLAY_GATE_WAIT", "PLAY_RETRY", "PLAY_RETRY_RESULT", "PLAY_CYCLE", "PLAY_SCHEDULER",
            "AUDIO_TRANSITION_TRACE"
        )
        private val maxCriticalTraceEvents = 120
        private val maxEvents = 400
        private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        private var playLoopEntries = 0L
        private var playStepRequests = 0L
        private var playStepCallbacks = 0L
        private var playPendingRetries = 0L
        private var playStoppedCallbacks = 0L
        private var lastPlayRequestNs = 0L
        private var lastPresentedNs = 0L
        private var lastPresentedPtsMs = -1L
        private var presentedFrameCount = 0L
        private val playRequestIntervalsMs = ArrayList<Float>(400)
        private val presentedIntervalsMs = ArrayList<Float>(400)
        private val uiUpdateDurationsMs = ArrayList<Float>(400)
        private val decodedFramesPerPresentation = ArrayList<Int>(400)
        private val playbackSpeeds = ArrayList<Float>(400)

        fun eventCount(): Int = synchronized(lock) { events.size }

        fun recordPlayRequest(nowNs: Long) {
            synchronized(lock) {
                if (lastPlayRequestNs > 0L && nowNs > lastPlayRequestNs) {
                    if (playRequestIntervalsMs.size >= 400) playRequestIntervalsMs.removeAt(0)
                    playRequestIntervalsMs.add((nowNs - lastPlayRequestNs) / 1_000_000f)
                }
                lastPlayRequestNs = nowNs
            }
        }

        fun recordPlaybackUiUpdate(durationMs: Float) {
            synchronized(lock) {
                if (uiUpdateDurationsMs.size >= 400) uiUpdateDurationsMs.removeAt(0)
                uiUpdateDurationsMs.add(durationMs)
            }
        }

        fun recordPresentedFrame(presentedAtNs: Long, decodedFrames: Int, ptsMs: Long) {
            synchronized(lock) {
                if (lastPresentedNs > 0L && presentedAtNs > lastPresentedNs) {
                    val wallMs = (presentedAtNs - lastPresentedNs) / 1_000_000f
                    if (presentedIntervalsMs.size >= 400) presentedIntervalsMs.removeAt(0)
                    presentedIntervalsMs.add(wallMs)
                    if (lastPresentedPtsMs >= 0L && ptsMs > lastPresentedPtsMs && wallMs > 0f) {
                        if (playbackSpeeds.size >= 400) playbackSpeeds.removeAt(0)
                        playbackSpeeds.add((ptsMs - lastPresentedPtsMs) / wallMs)
                    }
                }
                if (presentedAtNs > lastPresentedNs) {
                    lastPresentedNs = presentedAtNs
                    lastPresentedPtsMs = ptsMs
                    presentedFrameCount++
                    if (decodedFramesPerPresentation.size >= 400) decodedFramesPerPresentation.removeAt(0)
                    decodedFramesPerPresentation.add(decodedFrames)
                }
            }
        }

        fun tracePlayLoopEntry() { synchronized(lock) { playLoopEntries++ } }
        fun tracePlayStepRequest() { synchronized(lock) { playStepRequests++ } }
        fun tracePlayStepCallback(stopped: Boolean) { synchronized(lock) { playStepCallbacks++; if (stopped) playStoppedCallbacks++ } }
        fun tracePlayPendingRetry() { synchronized(lock) { playPendingRetries++ } }

        fun reset() {
            synchronized(lock) {
                events.clear()
                criticalTraceEvents.clear()
                playLoopEntries = 0L
                playStepRequests = 0L
                playStepCallbacks = 0L
                playPendingRetries = 0L
                playStoppedCallbacks = 0L
                lastPlayRequestNs = 0L
                lastPresentedNs = 0L
                lastPresentedPtsMs = -1L
                presentedFrameCount = 0L
                playRequestIntervalsMs.clear()
                presentedIntervalsMs.clear()
                uiUpdateDurationsMs.clear()
                decodedFramesPerPresentation.clear()
                playbackSpeeds.clear()
            }
            synchronized(pipelineEvents) { pipelineEvents.clear() }
            synchronized(pauseEvents) { pauseEvents.clear(); activePause = null }
        }

        fun recordInfo(tag: String, msg: String) {
            addEvent(
                MetricEvent(
                    timeFmt.format(Date()), tag, "-", -1, -1, 0, 0f,
                    false, 0, false, false, 0, true, false, "-", msg
                )
            )
        }

        fun recordError(tag: String, msg: String) {
            addEvent(
                MetricEvent(
                    timeFmt.format(Date()), "ERROR", "-", -1, -1, 0, 0f,
                    false, 0, false, false, 0, false, false, tag, msg
                )
            )
        }

        fun recordScrub(
            mode: ScrubMode,
            dir: Int,
            switched: Boolean,
            switchMs: Float,
            targetSourceMs: Long,
            renderedSourceMs: Long,
            errMs: Long,
            decodeMs: Float,
            cacheHit: Boolean,
            cachedCount: Int,
            usedFlush: Boolean,
            dedup: Boolean,
            skipped: Int,
            ok: Boolean,
            clipName: String
        ) {
            val dirStr = when {
                dir > 0 -> "MAJU"
                dir < 0 -> "MUNDUR"
                else -> "DIAM"
            }
            val bucket = when {
                switched -> "CLIP_SWITCH"
                mode == ScrubMode.SETTLE_EXACT -> "SETTLE_EXACT"
                mode == ScrubMode.FAST_SWIPE -> "FAST_${if (dir < 0) "MUNDUR" else "MAJU"}"
                mode == ScrubMode.NORMAL_DRAG -> "NORM_${if (dir < 0) "MUNDUR" else "MAJU"}"
                else -> "SLOW_${if (dir < 0) "MUNDUR" else "MAJU"}"
            }
            addEvent(
                MetricEvent(
                    timeFmt.format(Date()), bucket, dirStr, targetSourceMs, renderedSourceMs,
                    errMs, if (switched) switchMs else decodeMs, cacheHit, cachedCount,
                    usedFlush, dedup, skipped, ok, false, clipName
                )
            )
        }

        fun recordStep(
            dir: Int,
            isPlay: Boolean,
            switched: Boolean,
            switchMs: Float,
            ptsMs: Long,
            decodeMs: Float,
            cacheHit: Boolean,
            cachedCount: Int,
            usedFlush: Boolean,
            skipped: Int,
            ok: Boolean,
            late: Boolean,
            clipName: String
        ) {
            val dirStr = if (dir > 0) "MAJU" else "MUNDUR"
            val bucket = when {
                switched -> "CLIP_SWITCH"
                isPlay -> "PLAY_FRAME"
                dir > 0 -> "STEP_MAJU_+1F"
                else -> "STEP_MUNDUR_-1F"
            }
            addEvent(
                MetricEvent(
                    timeFmt.format(Date()), bucket, dirStr, ptsMs, ptsMs,
                    0L, if (switched) switchMs else decodeMs, cacheHit, cachedCount,
                    usedFlush, false, skipped, ok, late, clipName
                )
            )
        }

        private fun addEvent(e: MetricEvent) {
            synchronized(lock) {
                if (events.size >= maxEvents) events.removeAt(0)
                events.add(e)
                if (e.bucket in criticalTraceTags) {
                    if (criticalTraceEvents.size >= maxCriticalTraceEvents) criticalTraceEvents.removeAt(0)
                    criticalTraceEvents.add(e)
                }
            }
        }

        fun buildReport(
            clips: List<TimelineClip>,
            overlays: List<OverlayItem>,
            forcedMode: ScrubMode?,
            splitCount: Int,
            playheadMs: Long,
            totalDurationMs: Long,
            presentationDiag: LongArray? = null
        ): String {
            val snap = synchronized(lock) { events.toList() }
            val criticalTraceSnap = synchronized(lock) { criticalTraceEvents.toList() }
            val pipelineSnap = synchronized(pipelineEvents) { pipelineEvents.toList() }
            val pauseSnap = synchronized(pauseEvents) { pauseEvents.toList() }
            val sb = StringBuilder()
            sb.appendLine("=== CUPCAKE SCRUB ENGINE DIAGNOSTIC ===")
            sb.appendLine("Waktu: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}")
            val uniqueSources = clips.map { it.sourceKey }.distinct().size
            sb.appendLine("Proyek: ${clips.size} klip ($uniqueSources file unik) | Split: $splitCount | Overlay: ${overlays.size} | Durasi: ${totalDurationMs}ms | Playhead: ${playheadMs}ms")
            sb.appendLine("Mode aktif: ${forcedMode?.label ?: "AUTO (Deteksi Kecepatan)"}")
            sb.appendLine()
            sb.appendLine("[TRACE TRANSISI PLAYBACK & SCHEDULER]")
            if (criticalTraceSnap.isEmpty()) {
                sb.appendLine("  Belum ada trace transisi/scheduler.")
            } else {
                sb.appendLine("  Disimpan terpisah dari event umum (maks. $maxCriticalTraceEvents), agar trace awal tidak hilang saat log ramai.")
                criticalTraceSnap.forEach { e ->
                    sb.appendLine("  ${e.timeWall} ${e.bucket}: ${e.note}")
                }
            }
            sb.appendLine()

            sb.appendLine("[RINGKASAN KLIP]")
            if (clips.isEmpty()) {
                sb.appendLine("(kosong)")
            } else {
                clips.forEachIndexed { idx, c ->
                    sb.appendLine("  #${idx + 1} ${c.displayName} | in=${c.sourceInMs}ms out=${c.sourceOutMs}ms dur=${c.timelineDurationMs}ms | ${c.width}x${c.height} rot=${c.rotationDeg} ${"%.1f".format(c.fps)}fps")
                }
            }
            sb.appendLine()

            val trackedBuckets = listOf(
                "FAST_MAJU", "FAST_MUNDUR",
                "NORM_MAJU", "NORM_MUNDUR",
                "SLOW_MAJU", "SLOW_MUNDUR",
                "SETTLE_EXACT",
                "STEP_MAJU_+1F", "STEP_MUNDUR_-1F",
                "PLAY_FRAME",
                "CLIP_SWITCH"
            )
            sb.appendLine("[EGL / GL PRESENTATION OWNER]")
            if (presentationDiag == null) {
                sb.appendLine("  Snapshot native: belum tersedia (engine belum siap / sedang ditutup).")
            } else {
                val d = presentationDiag
                sb.appendLine("  GL owner initialized: ${d[0] != 0L} | owner thread hash: ${d[1]}")
                sb.appendLine("  GL_THREAD_VIOLATION: ${d[2]}")
                sb.appendLine("  Ready age: last=${d[3]}us max=${d[4]}us")
                sb.appendLine("  Present duration (render + swap): last=${d[5]}us max=${d[6]}us")
                sb.appendLine("  Native presented frames: ${d[7]}")
            }
            sb.appendLine()
            sb.appendLine("[PLAYBACK PIPELINE STAGES]")
            if (pipelineSnap.isEmpty()) {
                sb.appendLine("  Belum ada data pipeline playback.")
            } else {
                fun stage(label: String, values: List<Float>) {
                    val sorted = values.sorted()
                    val avg = sorted.average()
                    val p95 = sorted[((sorted.size - 1) * 0.95).roundToInt().coerceIn(0, sorted.lastIndex)]
                    sb.appendLine("  %-20s avg=%5.1fms p95=%5.1fms max=%5.1fms".format(label, avg, p95, sorted.last()))
                }
                stage("Worker queue", pipelineSnap.map { it.queueMs })
                stage("Native call wall", pipelineSnap.map { it.nativeWallMs })
                stage("Native reported", pipelineSnap.map { it.nativeReportedMs })
                stage("Decoder input wait", pipelineSnap.map { it.decoderInputWaitMs })
                          stage("Decoder output wait", pipelineSnap.map { it.decoderOutputWaitMs })
                          stage("Output release", pipelineSnap.map { it.decoderReleaseMs })
                          stage("OES render", pipelineSnap.map { it.decoderRenderMs })
                          sb.appendLine("  Output timeout count total: ${pipelineSnap.sumOf { it.decoderOutputTimeouts }}")
                          stage("Input buffer lookup", pipelineSnap.map { it.decoderInputBufferMs })
                          stage("Extractor sample read", pipelineSnap.map { it.decoderSampleReadMs })
                          stage("Queue input", pipelineSnap.map { it.decoderQueueInputMs })
                          stage("Extractor advance", pipelineSnap.map { it.decoderExtractorAdvanceMs })
                          stage("Cache copy", pipelineSnap.map { it.decoderCacheCopyMs })
                sb.appendLine("  Decoder status terakhir: input=${pipelineSnap.lastOrNull()?.decoderInputStatus ?: -999} output=${pipelineSnap.lastOrNull()?.decoderOutputStatus ?: -999}")
                sb.appendLine("  Buffer per frame: queued=${pipelineSnap.sumOf { it.decoderQueuedBuffers }} output=${pipelineSnap.sumOf { it.decoderDequeuedBuffers }}")
                sb.appendLine("  PTS terakhir: queued=${pipelineSnap.lastOrNull()?.decoderLastQueuedPtsUs ?: -1L}us extractor=${pipelineSnap.lastOrNull()?.decoderExtractorSamplePtsUs ?: -1L}us")
                sb.appendLine("  Resume native: request=${pipelineSnap.lastOrNull()?.decoderResumeRequests ?: 0} attempt=${pipelineSnap.lastOrNull()?.decoderResumeAttempts ?: 0} success=${pipelineSnap.lastOrNull()?.decoderResumeSuccess ?: 0} fail=${pipelineSnap.lastOrNull()?.decoderResumeFailures ?: 0}")
                sb.appendLine("  Resume PTS: target=${pipelineSnap.lastOrNull()?.decoderResumeTargetUs ?: -1L}us firstOutput=${pipelineSnap.lastOrNull()?.decoderResumeFirstOutputPtsUs ?: -1L}us")
stage("Main callback wait", pipelineSnap.map { it.callbackWaitMs })
                sb.appendLine("  Sampel: ${pipelineSnap.size} frame")
            }
            sb.appendLine()

            sb.appendLine("[PLAYBACK PAUSE / RESUME]")
            if (pauseSnap.isEmpty()) {
                sb.appendLine("  Belum ada sesi pause/resume yang tercatat.")
            } else {
                pauseSnap.forEachIndexed { index, event ->
                    val pauseMs = if (event.resumeNs > 0L) (event.resumeNs - event.pauseNs) / 1_000_000.0 else -1.0
                    val tapWaitMs = if (event.playTapNs > 0L) (event.playTapNs - event.pauseNs) / 1_000_000.0 else -1.0
                    val audioWaitMs = if (event.audioReadyNs > 0L && event.playTapNs > 0L) (event.audioReadyNs - event.playTapNs) / 1_000_000.0 else -1.0
                    val requestWaitMs = if (event.firstRequestNs > 0L && event.resumeNs > 0L) (event.firstRequestNs - event.resumeNs) / 1_000_000.0 else -1.0
                    val nativeWaitMs = if (event.nativeCallbackNs > 0L && event.firstRequestNs > 0L) (event.nativeCallbackNs - event.firstRequestNs) / 1_000_000.0 else -1.0
                    val presentWaitMs = if (event.firstPresentedNs > 0L && event.nativeCallbackNs > 0L) (event.firstPresentedNs - event.nativeCallbackNs) / 1_000_000.0 else -1.0
                    val firstFrameMs = if (event.firstFrameNs > 0L && event.resumeNs > 0L) (event.firstFrameNs - event.resumeNs) / 1_000_000.0 else -1.0
                    sb.appendLine("  Sesi ${index + 1}: pauseDuration=${if (pauseMs >= 0) "%.1fms".format(pauseMs) else "belum resume"} firstFrameAfterResume=${if (firstFrameMs >= 0) "%.1fms".format(firstFrameMs) else "belum ada frame"}")
                    sb.appendLine("    Stages: playTapAfterPause=${"%.1f".format(tapWaitMs)}ms audioReadyFromTap=${"%.1f".format(audioWaitMs)}ms firstRequestAfterAudioReady=${"%.1f".format(requestWaitMs)}ms nativeCallback=${"%.1f".format(nativeWaitMs)}ms presentAfterCallback=${"%.1f".format(presentWaitMs)}ms")
                     if (event.firstFrameNs > 0L) {
                         sb.appendLine("    First frame: queue=${"%.1f".format(event.firstQueueMs)}ms native=${"%.1f".format(event.firstNativeWallMs)}ms callback=${"%.1f".format(event.firstCallbackWaitMs)}ms")
                         sb.appendLine("    Decoder: inputWait=${"%.1f".format(event.firstInputWaitMs)}ms outputWait=${"%.1f".format(event.firstOutputWaitMs)}ms release=${"%.1f".format(event.firstReleaseMs)}ms render=${"%.1f".format(event.firstRenderMs)}ms")
                         sb.appendLine("    Feed: inputBuffer=${"%.1f".format(event.firstInputBufferMs)}ms sampleRead=${"%.1f".format(event.firstSampleReadMs)}ms queueInput=${"%.1f".format(event.firstQueueInputMs)}ms extractorAdvance=${"%.1f".format(event.firstExtractorAdvanceMs)}ms")
                     }
                }
                sb.appendLine("  Decoder state saat pause: tidak diekspos oleh native engine.")
                sb.appendLine("  Cache snapshot pause/resume: tidak diekspos; tidak dilakukan polling decoder/cache.")
            }
            sb.appendLine()

            val queueSnapshot = synchronized(lock) {
                PlaybackQueueSnapshot(
                    playbackQueueDepth, playbackQueueMaxDepth, playbackQueueUnderflows,
                    playbackQueuePrepared, playbackQueuePresented
                )
            }
            sb.appendLine("[PLAYBACK READY QUEUE]")
            sb.appendLine("  depth=${queueSnapshot.depth} max=${queueSnapshot.maxDepth}/3 | underflow=${queueSnapshot.underflows} | prepared=${queueSnapshot.prepared} | presented=${queueSnapshot.presented}")
            sb.appendLine()

            val traceSnapshot = synchronized(lock) {
                PlaybackTimingSnapshot(
                    "loop=$playLoopEntries request=$playStepRequests callback=$playStepCallbacks retry=$playPendingRetries stopped=$playStoppedCallbacks",
                    playRequestIntervalsMs.toList(),
                    presentedFrameCount,
                    presentedIntervalsMs.toList(),
                    uiUpdateDurationsMs.toList(),
                    decodedFramesPerPresentation.toList(),
                    playbackSpeeds.toList()
                )
            }
            sb.appendLine("  PLAY_FRAME control: ${traceSnapshot.control}")
            fun appendIntervalStats(label: String, values: List<Float>) {
                if (values.isEmpty()) {
                    sb.appendLine("  $label: belum ada data")
                } else {
                    val sorted = values.sorted()
                    val avg = sorted.average()
                    val p95 = sorted[((sorted.size - 1) * 0.95).roundToInt().coerceIn(0, sorted.lastIndex)]
                    sb.appendLine("  $label: avg=${"%.1f".format(avg)}ms p95=${"%.1f".format(p95)}ms max=${"%.1f".format(sorted.last())}ms")
                }
            }
            sb.appendLine("[FRAME PACING & PRESENTATION]")
            appendIntervalStats("Jarak request PLAY_FRAME", traceSnapshot.requestIntervalsMs)
            appendIntervalStats("Durasi update UI utama", traceSnapshot.uiUpdateDurationsMs)
            val shownGaps = traceSnapshot.presentationIntervalsMs
            if (shownGaps.isEmpty()) {
                sb.appendLine("  Gambar tampil: ${traceSnapshot.presentedFrames} | FPS aktual: belum ada data")
            } else {
                val avgGap = shownGaps.average()
                val actualFps = if (avgGap > 0.0) 1000.0 / avgGap else 0.0
                sb.appendLine("  Gambar tampil: ${traceSnapshot.presentedFrames} | FPS aktif (tanpa jeda): ${"%.2f".format(actualFps)}")
                appendIntervalStats("Jarak antar gambar aktif", shownGaps)
                val avgSpeed = traceSnapshot.playbackSpeeds.takeIf { it.isNotEmpty() }?.average() ?: 0.0
                sb.appendLine("  Kecepatan putar rata-rata: ${"%.2f".format(avgSpeed)}x")
            }
            if (traceSnapshot.decodedFramesPerPresentation.isNotEmpty()) {
                val avgDecoded = traceSnapshot.decodedFramesPerPresentation.average()
                sb.appendLine("  Frame decode per gambar tampil: ${"%.2f".format(avgDecoded)}")
            }
            sb.appendLine("[STATISTIK PERFORMA]")
            val warnings = mutableListOf<String>()
            val activeFps = traceSnapshot.presentationIntervalsMs.takeIf { it.isNotEmpty() }
                ?.let { 1000.0 / it.average() } ?: 0.0
            if (traceSnapshot.presentationIntervalsMs.isNotEmpty() && activeFps < 28.0) {
                warnings.add("FPS playback di bawah target 28 (${ "%.2f".format(activeFps) } FPS)")
            }

            for (b in trackedBuckets) {
                val list = snap.filter { it.bucket == b }
                if (list.isEmpty()) continue
                val times = list.map { it.decodeMs }.sorted()
                val avg = times.average()
                val p95 = times[((times.size - 1) * 0.95).roundToInt().coerceIn(0, times.lastIndex)]
                val maxT = times.last()
                val flushN = list.count { it.usedFlush }
                val cacheN = list.count { it.cacheHit }
                val cachePct = (cacheN * 100f) / list.size
                val dedupN = list.count { it.dedup }
                val lateN = list.count { it.late }
                val failN = list.count { !it.ok }
                val avgSkip = list.map { it.skipped }.average()

                sb.appendLine(
                    "  %-15s n=%-3d avg=%5.1fms p95=%5.1fms max=%5.1fms | cache=%.0f%% flush=%d dedup=%d skip=%.1f fail=%d%s".format(
                        b, list.size, avg, p95, maxT, cachePct, flushN, dedupN, avgSkip, failN,
                        if (lateN > 0) " late=$lateN" else ""
                    )
                )

                if (b.contains("MUNDUR") && avg > 90.0) {
                    warnings.add("$b rata-rata lambat (${"%.1f".format(avg)}ms)")
                }
                if (b == "STEP_MUNDUR_-1F" && list.size >= 4 && cachePct < 50f) {
                    warnings.add("STEP_MUNDUR cache hit rendah (${"%.0f".format(cachePct)}%) — terlalu sering refill GOP")
                }
                if (b == "CLIP_SWITCH" && avg > 220.0) {
                    warnings.add("CLIP_SWITCH beda file lambat (${"%.1f".format(avg)}ms)")
                }
                if (failN > 0) {
                    warnings.add("$b mengalami $failN kegagalan render")
                }
                if (b == "PLAY_FRAME" && lateN > list.size * 0.25) {
                    warnings.add("PLAY_FRAME telat $lateN/${list.size} frame")
                }
            }

            val errEvents = snap.filter { it.bucket == "ERROR" }
            if (errEvents.isNotEmpty()) {
                warnings.add("Terdapat ${errEvents.size} error tercatat")
            }

            sb.appendLine()
            sb.appendLine("[DETEKSI ANOMALI]")
            if (warnings.isEmpty()) {
                sb.appendLine("  Tidak ada anomali signifikan.")
            } else {
                warnings.forEach { sb.appendLine("  ! $it") }
            }

            sb.appendLine()
            sb.appendLine("[LOG TERBARU (max 60)]")
            snap.takeLast(60).forEach { e ->
                if (e.targetMs < 0) {
                    sb.appendLine("  ${e.timeWall} [${e.bucket}] ${e.clipName} ${e.note}")
                } else {
                    val flags = buildString {
                        if (e.cacheHit) append("CACHE(${e.cachedCount}) ")
                        if (e.usedFlush) append("FLUSH ")
                        if (e.dedup) append("DEDUP ")
                        if (e.skipped > 0) append("SKIP=${e.skipped} ")
                        if (e.late) append("LATE ")
                        if (!e.ok) append("FAIL ")
                    }.trim()
                    sb.appendLine(
                        "  ${e.timeWall} [%-14s] t=%5dms pts=%5dms dt=%5.1fms %s | %s".format(
                            e.bucket, e.targetMs, e.ptsMs, e.decodeMs, flags, e.clipName.take(18)
                        )
                    )
                }
            }
            return sb.toString()
        }
    }

    // ==================== CUPCAKE MULTI-TRACK TIMELINE VIEW ====================

    private class CupcakeTimelineView(
        context: Context,
        private val thumbCache: ThumbnailStripCache
    ) : View(context) {

        var onAddClipAt: ((insertIndex: Int) -> Unit)? = null
        var onSelectClip: ((clipId: String) -> Unit)? = null
        var onSelectOverlay: ((overlayId: String) -> Unit)? = null
        var onTrimStart: (() -> Unit)? = null
        var onTrimClip: ((clipId: String, newInMs: Long, newOutMs: Long, previewSourceMs: Long) -> Unit)? = null
        var onTrimEnd: ((clipId: String) -> Unit)? = null
        var onDragStart: (() -> Unit)? = null
        var onScrub: ((positionMs: Long, detectedMode: ScrubMode) -> Unit)? = null
        var onScrubEnd: ((positionMs: Long) -> Unit)? = null

        private val density = resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        private var placements: List<ClipPlacement> = emptyList()
        private var overlays: List<OverlayItem> = emptyList()
        private var selectedClipId: String? = null
        private var selectedOverlayId: String? = null
        private var totalDurationMs: Long = 0L

        private var playheadMs: Float = 0f
        private var lastEmittedMs: Long = -1L

        private var zoomDpPerSec: Float = 68f
        private val minZoomDpPerSec: Float = 28f
        private val maxZoomDpPerSec: Float = 380f
        private val pxPerMs: Float get() = (zoomDpPerSec * density) / 1000f

        private var isDragging = false
        private var isFlinging = false
        private var isScaling = false
        private var hasMovedPastSlop = false
        private var downX = 0f
        private var downY = 0f
        private var lastTouchX = 0f
        private var smoothSpeedDp = 0f

        // Keep early flick previews sparse. During the final 1.5 seconds of
        // real fling time, switch to time-based sampling and tighten the cadence
        // again in the final second. All previews remain on FAST_SWIPE;
        // SETTLE_EXACT alone resolves the final frame.
        private val flingPreviewFractions = floatArrayOf(
            0.10f, 0.30f, 0.52f, 0.68f
        )
        private var flingStartX = 0
        private var flingFinalX = 0
        private var nextFlingPreviewIndex = 0
        private var flingPreviewCount = 0
        private var flingCrossedCount = 0
        private var lastLandingPreviewAtMs = 0L
        private var flingStartedAtMs = 0L
        private var flingDirection = 0
        private var lastFlingDisplayX = 0
        private var estimatedFlingDurationMs = 0L

        private var trimClipId: String? = null
        private var trimSide: Int = 0 // -1 left, +1 right
        private var trimOrigIn = 0L
        private var trimOrigOut = 0L
        private var trimOrigDur = 0L

        private var velocityTracker: VelocityTracker? = null
        private val scroller = OverScroller(context)

        private data class PlusButtonHit(val insertIndex: Int, val rect: RectF)
        private val plusHits = ArrayList<PlusButtonHit>()
        private data class ClipHit(val clipId: String, val rect: RectF)
        private val clipHits = ArrayList<ClipHit>()
        private data class OverlayHit(val overlayId: String, val rect: RectF)
        private val overlayHits = ArrayList<OverlayHit>()

        val isUserActive: Boolean get() = isDragging || isFlinging || trimSide != 0

        init {
            thumbCache.setAppContext(context)
        }

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isScaling = true
                    stopFling()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoomDpPerSec = (zoomDpPerSec * detector.scaleFactor)
                        .coerceIn(minZoomDpPerSec, maxZoomDpPerSec)
                    invalidate()
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isScaling = false
                }
            }
        )

        private val flingRunnable = object : Runnable {
            override fun run() {
                if (!scroller.computeScrollOffset()) {
                    finishFling()
                    return
                }
                val rawX = scroller.currX
                // Guard the visual trajectory against a one-frame coordinate reversal.
                val displayX = when {
                    flingDirection < 0 -> minOf(rawX, lastFlingDisplayX)
                    flingDirection > 0 -> maxOf(rawX, lastFlingDisplayX)
                    else -> rawX
                }
                lastFlingDisplayX = displayX
                val newPos = (displayX / pxPerMs).coerceIn(0f, totalDurationMs.toFloat())
                playheadMs = newPos
                val speedDp = abs(scroller.currVelocity) / density
                smoothSpeedDp = speedDp
                val mode = classifySpeed(speedDp)
                val totalDistance = abs(flingFinalX - flingStartX)
                val travelled = abs(scroller.currX - flingStartX)
                val progress = if (totalDistance > 0) {
                    (travelled.toFloat() / totalDistance.toFloat()).coerceIn(0f, 1f)
                } else 1f
                emitFlingPreview(progress, mode)
                emitLandingTailPreview()
                invalidate()

                val atEdge = scroller.currX <= 0 || scroller.currX >= maxScrollPx()
                if (!scroller.isFinished && !atEdge) {
                    postOnAnimation(this)
                } else {
                    finishFling()
                }
            }
        }

        // Paints (nol alokasi objek di onDraw)
        private val bgPaint = Paint().apply { color = Color.parseColor("#08080A") }
        private val rulerPaint = Paint().apply { color = Color.parseColor("#060608") }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4B5563")
            strokeWidth = 1f * density
        }
        private val rulerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A1A1AA")
            textSize = 10f * density
            typeface = Typeface.MONOSPACE
        }
        private val clipPlaceholderA = Paint().apply { color = Color.parseColor("#1D2430") }
        private val clipPlaceholderB = Paint().apply { color = Color.parseColor("#252F3E") }
        private val clipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 2f * density
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val seamPaint = Paint().apply {
            color = Color.parseColor("#050507")
            strokeWidth = 2f * density
        }
        private val plusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val plusIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val overlayBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EA6E4A") }
        private val overlaySelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 1.6f * density
        }
        private val overlayTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1A120E")
            textSize = 10.5f * density
            typeface = Typeface.DEFAULT_BOLD
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38FFFFFF")
            textSize = 10.5f * density
            textAlign = Paint.Align.CENTER
        }
        private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 2.2f * density
        }
        private val playheadDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val emptyTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#14141B")
            style = Paint.Style.FILL
        }
        private val emptyTrackStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2A2A35")
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
        }
        private val clipRect = RectF()
        private val thumbDst = RectF()
        private val thumbSrc = Rect()
        private val clipPath = Path()

        fun setData(
            newPlacements: List<ClipPlacement>,
            newOverlays: List<OverlayItem>,
            selClipId: String?,
            selOverlayId: String?
        ) {
            val prevCount = placements.size
            placements = newPlacements
            overlays = newOverlays
            selectedClipId = selClipId
            selectedOverlayId = selOverlayId
            totalDurationMs = newPlacements.lastOrNull()?.timelineEndMs ?: 0L
            if (prevCount == 0 && totalDurationMs > 0L) {
                zoomDpPerSec = when {
                    totalDurationMs <= 6_000L -> 140f
                    totalDurationMs <= 20_000L -> 86f
                    totalDurationMs <= 60_000L -> 54f
                    else -> 36f
                }
            }
            invalidate()
        }

        fun setPlayheadMs(posMs: Long) {
            if (isDragging || isFlinging || trimSide != 0) return
            playheadMs = posMs.toFloat().coerceIn(0f, totalDurationMs.toFloat())
            invalidate()
        }

        fun stopFling() {
            if (!scroller.isFinished) scroller.abortAnimation()
            removeCallbacks(flingRunnable)
            isFlinging = false
        }

        private fun finishFling() {
            removeCallbacks(flingRunnable)
            if (!scroller.isFinished) scroller.abortAnimation()
            // Read the settled OverScroller coordinate after abort/finish so
            // the final exact request cannot lag one animation tick behind.
            // Use the predicted release endpoint, not currX after abort/finish.
            // This keeps the final request on the same monotonic trajectory.
            playheadMs = (flingFinalX / pxPerMs).coerceIn(0f, totalDurationMs.toFloat())
            lastFlingDisplayX = flingFinalX
            isFlinging = false
            val finalMs = playheadMs.toLong().coerceIn(0L, totalDurationMs)
            lastEmittedMs = finalMs
            onScrubEnd?.invoke(finalMs)
            Log.i("CupcakeFling", "FLING_PREVIEW direction=${if (flingFinalX >= flingStartX) "FORWARD" else "BACKWARD"} emitted=$flingPreviewCount crossed=$flingCrossedCount candidates=${flingPreviewFractions.size} finalMs=$finalMs")
            nextFlingPreviewIndex = 0
            lastLandingPreviewAtMs = 0L
        }

        private fun emitFlingPreview(progress: Float, mode: ScrubMode) {
            var selectedIndex = -1
            while (nextFlingPreviewIndex < flingPreviewFractions.size &&
                progress >= flingPreviewFractions[nextFlingPreviewIndex]) {
                selectedIndex = nextFlingPreviewIndex
                nextFlingPreviewIndex++
                flingCrossedCount++
            }
            if (selectedIndex < 0) return

            // Sparse position-based samples are used only in the early fling.
            val fraction = flingPreviewFractions[selectedIndex]
            val candidateX = flingStartX +
                ((flingFinalX - flingStartX) * fraction).roundToInt()
            val candidateMs = (candidateX / pxPerMs)
                .roundToLong().coerceIn(0L, totalDurationMs)
            if (candidateMs != lastEmittedMs) {
                emitScrub(candidateMs, ScrubMode.FAST_SWIPE)
                flingPreviewCount++
            }
        }

        private fun emitLandingTailPreview() {
            val elapsedMs = (android.os.SystemClock.uptimeMillis() - flingStartedAtMs).coerceAtLeast(0L)
            val remainingMs = (estimatedFlingDurationMs - elapsedMs).coerceAtLeast(0L)
            if (remainingMs > 1_500L) return

            val now = android.os.SystemClock.uptimeMillis()
            val intervalMs = when {
                remainingMs <= 500 -> 50L
                remainingMs <= 1_000 -> 66L
                else -> 100L
            }
            if (lastLandingPreviewAtMs != 0L &&
                now - lastLandingPreviewAtMs < intervalMs
            ) return

            lastLandingPreviewAtMs = now
            val candidateMs = (lastFlingDisplayX / pxPerMs)
                .roundToLong().coerceIn(0L, totalDurationMs)
            if (candidateMs != lastEmittedMs) {
                emitScrub(candidateMs, ScrubMode.FAST_SWIPE)
                flingPreviewCount++
            }
        }

        private fun maxScrollPx(): Int = (totalDurationMs * pxPerMs).roundToInt().coerceAtLeast(0)

        private fun classifySpeed(speedDpPerSec: Float): ScrubMode {
            return when {
                speedDpPerSec > 650f -> ScrubMode.FAST_SWIPE
                speedDpPerSec >= 140f -> ScrubMode.NORMAL_DRAG
                else -> ScrubMode.SLOW_DRAG
            }
        }

        private fun emitScrub(posMs: Long, mode: ScrubMode) {
            val clamped = posMs.coerceIn(0L, totalDurationMs)
            if (clamped == lastEmittedMs) return
            lastEmittedMs = clamped
            onScrub?.invoke(clamped, mode)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            scaleDetector.onTouchEvent(event)

            if (velocityTracker == null) {
                velocityTracker = VelocityTracker.obtain()
            }
            velocityTracker?.addMovement(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopFling()
                    downX = event.x
                    downY = event.y
                    lastTouchX = event.x
                    hasMovedPastSlop = false
                    smoothSpeedDp = 0f
                    trimSide = 0
                    trimClipId = null

                    // Cek pegangan trim pada klip terpilih
                    val selHit = clipHits.firstOrNull { it.clipId == selectedClipId }
                    if (selHit != null && downY in (selHit.rect.top - 4f * density)..(selHit.rect.bottom + 4f * density)) {
                        val edgeZone = 14f * density
                        val pl = placements.firstOrNull { it.clip.id == selHit.clipId }
                        if (pl != null) {
                            if (abs(downX - selHit.rect.left) <= edgeZone) {
                                trimSide = -1
                            } else if (abs(downX - selHit.rect.right) <= edgeZone) {
                                trimSide = 1
                            }
                            if (trimSide != 0) {
                                trimClipId = pl.clip.id
                                trimOrigIn = pl.clip.sourceInMs
                                trimOrigOut = pl.clip.sourceOutMs
                                trimOrigDur = pl.clip.sourceDurationMs
                                onTrimStart?.invoke()
                                return true
                            }
                        }
                    }

                    isDragging = totalDurationMs > 0L
                    if (isDragging) onDragStart?.invoke()
                    return true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    isDragging = false
                    trimSide = 0
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (isScaling) {
                        lastTouchX = event.x
                        return true
                    }
                    if (trimSide != 0 && trimClipId != null) {
                        val dx = event.x - downX
                        val deltaMs = (dx / pxPerMs).roundToInt().toLong()
                        if (trimSide < 0) {
                            val newIn = (trimOrigIn + deltaMs).coerceIn(0L, trimOrigOut - 200L)
                            onTrimClip?.invoke(trimClipId!!, newIn, trimOrigOut, newIn)
                        } else {
                            val newOut = (trimOrigOut + deltaMs).coerceIn(trimOrigIn + 200L, trimOrigDur)
                            onTrimClip?.invoke(trimClipId!!, trimOrigIn, newOut, newOut)
                        }
                        return true
                    }
                    if (!isDragging || totalDurationMs <= 0L) {
                        lastTouchX = event.x
                        return true
                    }
                    if (!hasMovedPastSlop && abs(event.x - downX) > touchSlop) {
                        hasMovedPastSlop = true
                    }
                    val dx = event.x - lastTouchX
                    lastTouchX = event.x
                    if (abs(dx) < 0.25f) return true

                    val deltaMs = -dx / pxPerMs
                    playheadMs = (playheadMs + deltaMs).coerceIn(0f, totalDurationMs.toFloat())

                    velocityTracker?.computeCurrentVelocity(1000)
                    val instSpeedDp = abs(velocityTracker?.xVelocity ?: 0f) / density
                    smoothSpeedDp = if (smoothSpeedDp == 0f) instSpeedDp
                    else smoothSpeedDp * 0.55f + instSpeedDp * 0.45f

                    emitScrub(playheadMs.toLong(), classifySpeed(smoothSpeedDp))
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (trimSide != 0 && trimClipId != null) {
                        val id = trimClipId!!
                        trimSide = 0
                        trimClipId = null
                        onTrimEnd?.invoke(id)
                        recycleTracker()
                        performClick()
                        return true
                    }

                    val wasTap = !hasMovedPastSlop && !isScaling
                    val wasDragging = isDragging
                    isDragging = false

                    if (wasTap) {
                        // Prioritas 1: tombol putih '+'
                        val plusHit = plusHits.firstOrNull {
                            event.x in (it.rect.left - 8f * density)..(it.rect.right + 8f * density) &&
                                event.y in (it.rect.top - 8f * density)..(it.rect.bottom + 8f * density)
                        }
                        if (plusHit != null) {
                            onAddClipAt?.invoke(plusHit.insertIndex)
                            recycleTracker()
                            performClick()
                            return true
                        }
                        // Prioritas 2: pilih klip video
                        val cHit = clipHits.firstOrNull { it.rect.contains(event.x, event.y) }
                        if (cHit != null) {
                            onSelectClip?.invoke(cHit.clipId)
                            recycleTracker()
                            performClick()
                            return true
                        }
                        // Prioritas 3: pilih overlay oranye
                        val oHit = overlayHits.firstOrNull { it.rect.contains(event.x, event.y) }
                        if (oHit != null) {
                            onSelectOverlay?.invoke(oHit.overlayId)
                            recycleTracker()
                            performClick()
                            return true
                        }
                    }

                    if (wasDragging && !isScaling && totalDurationMs > 0L) {
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vx = velocityTracker?.xVelocity ?: 0f
                        val speedDp = abs(vx) / density
                        if (!wasTap && speedDp > 420f) {
                            isFlinging = true
                            val startX = (playheadMs * pxPerMs).roundToInt()
                            scroller.fling(startX, 0, (-vx).roundToInt(), 0, 0, maxScrollPx(), 0, 0)
                            flingStartX = startX
                            flingFinalX = scroller.finalX
                            flingDirection = when { flingFinalX > flingStartX -> 1; flingFinalX < flingStartX -> -1; else -> 0 }
                            lastFlingDisplayX = startX
                            flingStartedAtMs = android.os.SystemClock.uptimeMillis()
                            // Estimate the real deceleration window from total travel
                            // and release velocity (average speed is roughly half
                            // the initial speed for a fling).
                            estimatedFlingDurationMs = if (abs(vx) > 0f) {
                                (abs(flingFinalX - flingStartX).toDouble() * 2_000.0 /
                                    abs(vx).toDouble()).toLong().coerceAtLeast(1L)
                            } else 0L
                            lastLandingPreviewAtMs = 0L
                            nextFlingPreviewIndex = 0
                            flingPreviewCount = 0
                            flingCrossedCount = 0
                            postOnAnimation(flingRunnable)
                        } else if (!wasTap) {
                            val finalMs = playheadMs.toLong().coerceIn(0L, totalDurationMs)
                            lastEmittedMs = finalMs
                            onScrubEnd?.invoke(finalMs)
                        }
                    }
                    recycleTracker()
                    performClick()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    trimSide = 0
                    trimClipId = null
                    recycleTracker()
                    if (totalDurationMs > 0L) {
                        val finalMs = playheadMs.toLong().coerceIn(0L, totalDurationMs)
                        lastEmittedMs = finalMs
                        onScrubEnd?.invoke(finalMs)
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean = super.performClick()

        private fun recycleTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        override fun onDetachedFromWindow() {
            stopFling()
            recycleTracker()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            plusHits.clear()
            clipHits.clear()
            overlayHits.clear()

            val rulerH = 26f * density
            val trackTop = rulerH + 6f * density
            val trackH = 54f * density
            val trackBottom = trackTop + trackH
            val centerX = w / 2f

            canvas.drawRect(0f, 0f, w, h, bgPaint)
            canvas.drawRect(0f, 0f, w, rulerH, rulerPaint)

            // 1. Ruler
            val pms = pxPerMs
            val rulerEndMs = max(totalDurationMs, 10_000L)
            val majorStep = chooseRulerStepMs((84f * density) / pms)
            val visStartMs = max(0L, (playheadMs - centerX / pms).toLong() - majorStep)
            val visEndMs = min(rulerEndMs, (playheadMs + centerX / pms).toLong() + majorStep)
            val firstMajor = (visStartMs / majorStep) * majorStep
            var t = firstMajor
            while (t <= visEndMs) {
                val x = centerX + (t - playheadMs) * pms
                if (x >= -30f && x <= w + 30f) {
                    canvas.drawLine(x, rulerH - 12f * density, x, rulerH, tickPaint)
                    val sec = t / 1000L
                    val lbl = "%02d:%02d".format(sec / 60L, sec % 60L)
                    canvas.drawText(lbl, x + 3f * density, rulerH - 5f * density, rulerTextPaint)
                }
                t += majorStep
            }

            // 2. Main Video Track + Thumbnail Strip
            if (placements.isEmpty()) {
                val ew = 220f * density
                clipRect.set(centerX - ew / 2f, trackTop, centerX + ew / 2f, trackBottom)
                canvas.drawRoundRect(clipRect, 8f * density, 8f * density, emptyTrackPaint)
                canvas.drawRoundRect(clipRect, 8f * density, 8f * density, emptyTrackStroke)
                drawPlusButton(canvas, centerX, (trackTop + trackBottom) / 2f, 0)
            } else {
                val corner = 6f * density
                for (pl in placements) {
                    val left = centerX + (pl.timelineStartMs - playheadMs) * pms
                    val right = centerX + (pl.timelineEndMs - playheadMs) * pms
                    if (right < -40f || left > w + 40f) continue

                    val c = pl.clip
                    clipRect.set(left, trackTop, right, trackBottom)
                    clipHits.add(ClipHit(c.id, RectF(clipRect)))

                    clipPath.reset()
                    clipPath.addRoundRect(clipRect, corner, corner, Path.Direction.CW)
                    canvas.save()
                    canvas.clipPath(clipPath)

                    val slotW = trackH * 1.05f
                    val drawStart = max(left, 0f)
                    val drawEnd = min(right, w)
                    var slotIdx = max(0, ((drawStart - left) / slotW).toInt())
                    var sx = left + slotIdx * slotW
                    while (sx < drawEnd) {
                        val dstLeft = sx
                        val dstRight = sx + slotW
                        thumbDst.set(dstLeft, trackTop, dstRight, trackBottom)
                        canvas.drawRect(thumbDst, if (slotIdx % 2 == 0) clipPlaceholderA else clipPlaceholderB)

                        val slotTimelineMs = pl.timelineStartMs + ((dstLeft - left) / pms).toLong()
                        val slotSourceMs = (c.sourceInMs + (slotTimelineMs - pl.timelineStartMs))
                            .coerceIn(c.sourceInMs, c.sourceOutMs)
                        val bmp = thumbCache.getOrRequest(c.uri, c.sourceKey, slotSourceMs, trackH.toInt())
                        if (bmp != null && !bmp.isRecycled) {
                            drawCenterCrop(canvas, bmp, thumbDst)
                        }
                        sx += slotW
                        slotIdx++
                    }
                    canvas.restore()

                    // Seam separator
                    canvas.drawLine(right, trackTop, right, trackBottom, seamPaint)

                    // Border & trim handles jika terpilih
                    if (c.id == selectedClipId) {
                        canvas.drawRoundRect(clipRect, corner, corner, clipBorderPaint)
                        val hw = 5f * density
                        val hh = trackH * 0.45f
                        val cy = (trackTop + trackBottom) / 2f
                        canvas.drawRoundRect(left, cy - hh / 2f, left + hw, cy + hh / 2f, 3f * density, 3f * density, handlePaint)
                        canvas.drawRoundRect(right - hw, cy - hh / 2f, right, cy + hh / 2f, 3f * density, 3f * density, handlePaint)
                    }
                }

                // Gambar tombol putih '+' di atas sambungan klip & ujung akhir
                for (pl in placements) {
                    val boundaryX = centerX + (pl.timelineEndMs - playheadMs) * pms
                    if (boundaryX >= -24f && boundaryX <= w + 24f) {
                        drawPlusButton(canvas, boundaryX, (trackTop + trackBottom) / 2f, pl.index + 1)
                    }
                }
            }

            // 3. Overlay / Layer Tracks ("Tes" oranye bertumpuk lane)
            val laneStarts = mutableListOf<Long>()
            val ovTopBase = trackBottom + 10f * density
            val ovH = 28f * density
            val ovGap = 6f * density

            val sortedOv = overlays.sortedBy { it.startMs }
            for (ov in sortedOv) {
                var lane = laneStarts.indexOfFirst { it <= ov.startMs }
                if (lane < 0) {
                    lane = laneStarts.size
                    laneStarts.add(ov.endMs)
                } else {
                    laneStarts[lane] = ov.endMs
                }
                if (lane > 3) continue

                val left = centerX + (ov.startMs - playheadMs) * pms
                val right = centerX + (ov.endMs - playheadMs) * pms
                if (right < -20f || left > w + 20f) continue

                val top = ovTopBase + lane * (ovH + ovGap)
                clipRect.set(left, top, max(left + 20f * density, right), top + ovH)
                overlayHits.add(OverlayHit(ov.id, RectF(clipRect)))

                canvas.drawRoundRect(clipRect, 5f * density, 5f * density, overlayBgPaint)
                if (ov.id == selectedOverlayId) {
                    canvas.drawRoundRect(clipRect, 5f * density, 5f * density, overlaySelPaint)
                }
                val textX = max(clipRect.left + 8f * density, 6f * density)
                if (textX < clipRect.right - 12f * density) {
                    canvas.drawText(ov.text.take(20), textX, top + ovH * 0.67f, overlayTextPaint)
                }
            }

            // Petunjuk halus di area kosong paling bawah (tetap bisa di-scrub!)
            if (placements.isNotEmpty()) {
                canvas.drawText(
                    "Geser area kosong ini untuk scrubbing • Cubit untuk zoom",
                    centerX,
                    h - 14f * density,
                    hintPaint
                )
            }

            // 4. Playhead putih tetap di tengah
            val dotY = rulerH + 2f * density
            canvas.drawCircle(centerX, dotY, 4.2f * density, playheadDotPaint)
            canvas.drawLine(centerX, rulerH, centerX, h, playheadPaint)
        }

        private fun drawPlusButton(canvas: Canvas, cx: Float, cy: Float, insertIndex: Int) {
            val half = 11f * density
            val r = RectF(cx - half, cy - half, cx + half, cy + half)
            plusHits.add(PlusButtonHit(insertIndex, RectF(r)))
            canvas.drawRoundRect(r, 4f * density, 4f * density, plusBgPaint)
            val arm = 5f * density
            canvas.drawLine(cx - arm, cy, cx + arm, cy, plusIconPaint)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, plusIconPaint)
        }

        private fun drawCenterCrop(canvas: Canvas, bmp: Bitmap, dst: RectF) {
            val bw = bmp.width
            val bh = bmp.height
            if (bw <= 0 || bh <= 0) return
            val dstRatio = dst.width() / dst.height().coerceAtLeast(1f)
            val bmpRatio = bw.toFloat() / bh.toFloat()
            if (bmpRatio > dstRatio) {
                val cropW = (bh * dstRatio).roundToInt()
                val left = (bw - cropW) / 2
                thumbSrc.set(left, 0, left + cropW, bh)
            } else {
                val cropH = (bw / dstRatio).roundToInt()
                val top = (bh - cropH) / 2
                thumbSrc.set(0, top, bw, top + cropH)
            }
            canvas.drawBitmap(bmp, thumbSrc, dst, null)
        }

        private fun chooseRulerStepMs(targetMs: Float): Long {
            val steps = longArrayOf(1000, 2000, 5000, 10000, 15000, 30000, 60000)
            for (s in steps) {
                if (s >= targetMs) return s
            }
            return 60000L
        }
    }
    private companion object {
        const val PLAYBACK_FRAME_INTERVAL_MS = 33L
        const val PLAYBACK_AUDIO_EARLY_TOLERANCE_MS = 15L
    }

}
