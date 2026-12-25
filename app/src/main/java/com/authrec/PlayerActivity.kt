package com.authrec

import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import com.authrec.ui.PageSlider
import com.authrec.ui.TimelineBar
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Plays the gallery's clips, the way up the phone is held (the phone's own player chooses for
 * itself, and opened upright clips lying on their side). "Open with…" hands the clip to another app.
 *
 * The controls go a moment after the clip starts, and what a touch does hangs on them (owner,
 * 2026-12-24): with them there a tap pauses or goes on and a sideways swipe turns to the next clip;
 * without them (the clip is being watched) a tap only brings them back and a swipe does nothing,
 * so that a clip can't be changed by accident. Paused or at its end, they stay.
 *
 * The clips lie side by side ([PageSlider]) as their first frames; only the one at rest has the
 * video, under its first frame until its picture is there, so nothing blinks as they change.
 */
class PlayerActivity : Activity() {
    private lateinit var kit: UiKit
    private lateinit var video: VideoView
    /** The video and its black surround; it moves with its clip's place. */
    private lateinit var videoPage: FrameLayout
    private lateinit var slider: PageSlider
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var playButton: Button
    private lateinit var bar: TimelineBar
    private lateinit var note: TextView
    private val main = Handler(Looper.getMainLooper())

    private var clips = emptyList<Uri>()
    /** The clip the video is at (index into [clips]). */
    private var current = 0
    /** The prepared player of [current]'s clip, for exact seeks. */
    private var player: MediaPlayer? = null
    /** [current]'s own picture is on the screen (before that, its first frame lies over it). */
    private var showing = false
    private var failed = false
    /** Played to its end: the button (and a tap) starts it again. */
    private var ended = false
    /** Where and whether it goes on once it is prepared: anew after the screen was left. */
    private var startAt = 0
    private var startPlaying = true
    /** The timeline is held; whether the clip was running then. */
    private var held = false
    private var ranBefore = false
    /** Paused because another clip slides in: goes on if the finger comes back. */
    private var pausedByTurn = false
    private var controls = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventLog.init(this)
        intent.getIntExtra(LookEditorActivity.EXTRA_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            .takeIf { it != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }?.let { requestedOrientation = it }
        window.apply {
            setDecorFitsSystemWindows(false)
            attributes = attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val uri = intent.data ?: return finish()
        clips = intent.getLongArrayExtra(EXTRA_CLIPS)?.map { ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, it) }.orEmpty()
        if (uri !in clips) clips = listOf(uri)
        current = clips.indexOf(uri)
        kit = UiKit(this, glass = true)
        buildUi()
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        slider.goTo(current, animate = false)
        load(current)
    }

    private fun buildUi() {
        video = VideoView(this).apply {
            setOnPreparedListener(::prepared)
            setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) shown()
                // No decoder here for the picture (an AV1 copy of a 4K clip, on a phone older than that): Android plays the
                // sound over black and only mentions it.
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_NOT_PLAYING) {
                    video.pause()
                    cantPlay("no decoder for the picture", "This phone can't show the picture of this one. Newer phones and computers can.")
                }
                false
            }
            setOnCompletionListener {
                ended = true
                bar.progress = bar.max
                showControls(true)
            }
            setOnErrorListener { _, what, extra ->
                player = null
                cantPlay("$what/$extra", "Can't play this one here: try \"Open with…\"")
                true
            }
        }
        note = kit.label("", 14f).apply { visibility = View.GONE }
        videoPage = FrameLayout(this).apply {
            // The VideoView keeps the clip's shape inside whatever room there is.
            addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        }
        val stage = FrameLayout(this).apply {
            addView(videoPage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            stills.forEach { addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
            addView(note, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            setOnClickListener { tapped() }
            // Only a real tap clicks: a finger that moved meant something else (a click would take any touch that ends on the view).
            val taps = GestureDetector(this@PlayerActivity, object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent) = performClick()
            }).apply { setIsLongpressEnabled(false) }
            @Suppress("ClickableViewAccessibility")
            setOnTouchListener { _, e -> taps.onTouchEvent(e); true }
        }
        slider = PageSlider(this).apply {
            count = clips.size
            turns = { controls && !held }
            onMove = ::place
            onPage = ::turning
            onRest = { if (page != current) load(page) }
            addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        playButton = kit.button("") { playOrPause() }.apply { foreground = StateIcon() }
        bar = TimelineBar(this).apply {
            onHold = ::hold
            onDrag = { at ->
                ended = false
                // The nearest key frame before it: quick enough to follow the finger.
                video.seekTo(at)
            }
        }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(kit.button("✕") { finish() }.apply { contentDescription = "Back to the gallery" })
            addView(View(this@PlayerActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(kit.button("Open with…") { openWith() })
        }
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The timeline's number stands above it.
            clipChildren = false
            clipToPadding = false
            addView(playButton, LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = false
            addView(slider, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(topBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(bottomBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            setOnApplyWindowInsetsListener { _, insets ->
                val c = insets.getInsets(WindowInsets.Type.displayCutout())
                val m = dp(14)
                topBar.setPadding(m + c.left, m + c.top, m + c.right, 0)
                bottomBar.setPadding(m + c.left, 0, m + c.right, dp(14) + c.bottom)
                slider.edges = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemGestures())
                insets
            }
        })
    }

    // ---- The clip ----

    /** Clip [i] into the video, from its start; its first frame stays over it until the picture is there. */
    private fun load(i: Int) {
        current = i
        player = null
        showing = false
        failed = false
        ended = false
        pausedByTurn = false
        startAt = 0
        startPlaying = true
        note.visibility = View.GONE
        bar.progress = 0
        place(slider.page.toFloat())
        video.setVideoURI(clips[i])
        setResult(RESULT_OK, Intent().setData(clips[i]))
        showControls(true)
    }

    private fun prepared(p: MediaPlayer) {
        player = p
        p.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        bar.max = video.duration.coerceAtLeast(1)
        if (startAt > 0) seekExactly(startAt)
        // (Not if the next clip is already on its way in, or the screen was left meanwhile.)
        if (startPlaying) if (slider.page == current) video.start() else pausedByTurn = true
        showControls(true)
    }

    /** The video's own picture has come: the still over it has done its part, and there's time for the neighbours'. */
    private fun shown() {
        showing = true
        place(at)
        for (i in intArrayOf(current + 1, current - 1, current + 2, current - 2)) still(i)
    }

    private fun cantPlay(why: String, said: String) {
        EventLog.log("Player: can't play ${clips[current]} ($why)")
        failed = true
        note.text = said
        note.visibility = View.VISIBLE
        showControls(true)
    }

    private fun playOrPause() {
        if (failed) return
        if (video.isPlaying) video.pause() else {
            if (ended) video.seekTo(0)
            ended = false
            video.start()
        }
        showControls(true)
    }

    private fun tapped() = if (controls) playOrPause() else showControls(true)

    /** The timeline taken hold of or let go: the clip stands still under the finger and then goes on from there. */
    private fun hold(on: Boolean) {
        held = on
        if (on) {
            ranBefore = video.isPlaying
            if (ranBefore) video.pause()
        } else {
            seekExactly(bar.progress)
            if (ranBefore && !failed) video.start()
        }
        showControls(true)
    }

    private fun seekExactly(ms: Int) {
        runCatching { player?.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST) ?: video.seekTo(ms) }.onFailure { video.seekTo(ms) }
    }

    // ---- From clip to clip ----

    /** Three stills are enough for the two in view and the one to come; clip i has the (i mod 3)th. */
    private val stills by lazy {
        List(3) {
            ImageView(this).apply {
                setBackgroundColor(Color.BLACK)
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.INVISIBLE
            }
        }
    }
    private val stillOf = intArrayOf(-1, -1, -1)
    private val frames = LruCache<Int, Bitmap>(6)
    private val asked = mutableSetOf<Int>()
    private val loader = Executors.newSingleThreadExecutor()
    private var at = 0f

    /** [p]: which clip is in the middle of the screen (2.3: the third, and a bit of the fourth). */
    private fun place(p: Float) {
        at = p
        val w = slider.width.toFloat()
        videoPage.translationX = (current - p) * w
        note.translationX = videoPage.translationX
        val seen = floor(p).toInt()..ceil(p).toInt()
        for (i in seen) if (i in clips.indices && stillOf[i % 3] != i) {
            stillOf[i % 3] = i
            stills[i % 3].setImageBitmap(frames.get(i))
            still(i)
        }
        stills.forEachIndexed { k, v ->
            val i = stillOf[k]
            v.translationX = (i - p) * w
            v.visibility = if (i in seen && !(i == current && showing)) View.VISIBLE else View.INVISIBLE
        }
        if (p != floor(p)) keepControls()
        // All but there: the clip starts now, not after the slide's last pixels (a third of a second).
        if (!slider.touched && slider.page != current && abs(p - slider.page) < 0.03f) load(slider.page)
    }

    /** The clip that slides in is [i]: the one going stops, and goes on if it's called back. */
    private fun turning(i: Int) {
        if (i != current) {
            if (video.isPlaying) {
                pausedByTurn = true
                video.pause()
            }
            bar.progress = 0
            // The one after it, for a second swipe on the heels of this one.
            still(if (i > current) i + 1 else i - 1)
        } else {
            bar.progress = if (ended) bar.max else video.currentPosition
            if (pausedByTurn) {
                pausedByTurn = false
                video.start()
            }
        }
    }

    /** Clip [i]'s first frame, fetched behind if it isn't there. */
    private fun still(i: Int) {
        if (i !in clips.indices || frames.get(i) != null || !asked.add(i)) return
        val side = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels).coerceAtMost(1920)
        loader.execute {
            val frame = runCatching {
                MediaMetadataRetriever().run {
                    try {
                        setDataSource(this@PlayerActivity, clips[i])
                        getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side)
                    } finally { release() }
                }
            }.getOrNull()
            main.post {
                asked -= i
                if (frame == null || isDestroyed) return@post
                frames.put(i, frame)
                if (stillOf[i % 3] == i) stills[i % 3].setImageBitmap(frame)
            }
        }
    }

    // ---- Controls ----

    private val tick: Runnable = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!held && video.isPlaying) bar.progress = video.currentPosition
            if (controls) main.postDelayed(this, 33)
        }
    }

    private val hide = Runnable { if (video.isPlaying && !held) showControls(false) }

    /** They stay a while longer; paused, at the end or while the timeline is held they stay anyway. */
    private fun keepControls() {
        main.removeCallbacks(hide)
        main.postDelayed(hide, STAY_MS)
    }

    private fun showControls(on: Boolean) {
        if (on != controls) for (v in listOf(topBar, bottomBar)) {
            v.animate().cancel()
            if (on) v.visibility = View.VISIBLE
            v.animate().alpha(if (on) 1f else 0f).setDuration(if (on) 120L else 250L)
                .withEndAction { if (!controls) v.visibility = View.INVISIBLE }.start()
        }
        controls = on
        playButton.invalidate()
        playButton.contentDescription = when (state()) { State.PLAYING -> "Pause"; State.PAUSED -> "Play"; State.ENDED -> "Play again" }
        if (!on) return
        tick.run()
        keepControls()
    }

    private enum class State { PLAYING, PAUSED, ENDED }
    /** (Held or just being prepared, it is as good as running.) */
    private fun state() = when {
        ended -> State.ENDED
        failed -> State.PAUSED
        video.isPlaying || (held && ranBefore) || pausedByTurn || (player == null && startPlaying) -> State.PLAYING
        else -> State.PAUSED
    }

    /** Pause, play or once more, drawn (the ▶ character comes out as a colour emoji on some phones). */
    private inner class StateIcon : Drawable() {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeJoin = Paint.Join.ROUND }
        private val line = Paint(fill).apply { style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); strokeCap = Paint.Cap.ROUND }
        private val path = Path()
        private val box = RectF()

        override fun draw(canvas: Canvas) {
            val x = bounds.exactCenterX()
            val y = bounds.exactCenterY()
            val u = dp(1).toFloat()
            path.reset()
            when (state()) {
                State.PLAYING -> for (side in intArrayOf(-1, 1)) canvas.drawRoundRect(
                    x + side * 3.5f * u - 1.6f * u, y - 6 * u, x + side * 3.5f * u + 1.6f * u, y + 6 * u, u, u, fill)
                // Optically centred: a triangle's weight sits left of its box's centre.
                State.PAUSED -> {
                    path.moveTo(x - 4.3f * u, y - 6.5f * u)
                    path.lineTo(x - 4.3f * u, y + 6.5f * u)
                    path.lineTo(x + 6.9f * u, y)
                    path.close()
                    canvas.drawPath(path, fill)
                }
                // Round once more: an open ring, clockwise into its arrow's head.
                State.ENDED -> {
                    val r = 7 * u
                    box.set(x - r, y - r, x + r, y + r)
                    canvas.drawArc(box, -45f, -285f, false, line)
                    val ax = x + r * 0.707f
                    val ay = y - r * 0.707f
                    path.moveTo(ax + 1.8f * u, ay - 4.6f * u)
                    path.lineTo(ax + 1.8f * u, ay + 1.8f * u)
                    path.lineTo(ax - 4.6f * u, ay + 1.8f * u)
                    path.close()
                    canvas.drawPath(path, fill)
                }
            }
        }

        override fun setAlpha(alpha: Int) { fill.alpha = alpha; line.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { fill.colorFilter = filter; line.colorFilter = filter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private fun openWith() {
        val uri = clips.getOrNull(current) ?: return
        runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from "Open with…" or another app: where it was, standing still.
        if (::video.isInitialized) showControls(true)
        if (intent.getBooleanExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, false) && poseListener.canDetectOrientation()) poseListener.enable()
    }

    override fun onPause() {
        poseListener.disable()
        if (::video.isInitialized) {
            main.removeCallbacks(tick)
            main.removeCallbacks(hide)
            // If its surface goes too, it is prepared again on the way back and stands here.
            if (player != null) startAt = video.currentPosition
            startPlaying = false
            pausedByTurn = false
            video.pause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        loader.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Pose: as the gallery's ----

    private var heldDegrees = -1
    private val applyPose = Runnable {
        val want = when (heldDegrees) {
            0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            90 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            270 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> return@Runnable
        }
        if (requestedOrientation != want) requestedOrientation = want
    }
    private val poseListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val snapped = ((degrees + 45) / 90 % 4) * 90
                val off = abs(((degrees - heldDegrees + 540) % 360) - 180)
                if ((heldDegrees < 0 || off > 60) && snapped != heldDegrees) {
                    heldDegrees = snapped
                    main.removeCallbacks(applyPose)
                    main.postDelayed(applyPose, 250)
                }
            }
        }
    }

    companion object {
        /** The ids of the clips to swipe through (MediaStore, LongArray), in the gallery's order. */
        const val EXTRA_CLIPS = "clips"
        /** How long the controls stay over a running clip. */
        private const val STAY_MS = 2500L
    }
}
