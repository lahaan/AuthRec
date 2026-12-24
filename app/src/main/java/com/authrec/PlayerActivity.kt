package com.authrec

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import kotlin.math.abs

/**
 * Plays one of the gallery's clips, the way up the phone is held (the phone's own player chooses
 * for itself, and opened upright clips lying on their side). A tap shows or hides the controls;
 * "Open with…" hands the clip to another app.
 */
class PlayerActivity : Activity() {
    private lateinit var video: VideoView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var playButton: TextView
    private lateinit var bar: SeekBar
    private lateinit var time: TextView
    private val main = Handler(Looper.getMainLooper())
    private var seeking = false
    private var resumeAt = 0
    private var resumePlaying = true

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
        val kit = UiKit(this, glass = true)
        video = VideoView(this).apply {
            setOnPreparedListener {
                it.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                bar.max = duration.coerceAtLeast(1)
                if (resumeAt > 0) seekTo(resumeAt)
                if (resumePlaying) start()
                tick.run()
                hideSoon()
            }
            setOnCompletionListener {
                bar.progress = bar.max
                showControls(true)
                showState()
            }
            setOnErrorListener { _, what, extra ->
                EventLog.log("Player: can't play $uri ($what/$extra)")
                openWith()
                finish()
                true
            }
            setVideoURI(uri)
        }
        playButton = kit.button("❚❚") { togglePlay() }.apply { contentDescription = "Play or pause" }
        time = kit.label("", 12f)
        bar = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, at: Int, byUser: Boolean) {
                    if (byUser) video.seekTo(at)
                    showTime(at)
                }
                override fun onStartTrackingTouch(s: SeekBar) { seeking = true; main.removeCallbacks(hide) }
                override fun onStopTrackingTouch(s: SeekBar) { seeking = false; hideSoon() }
            })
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
            addView(playButton)
            addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
            addView(time)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            // The VideoView keeps the clip's shape inside whatever room there is.
            addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(topBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            addView(bottomBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            setOnClickListener { showControls(topBar.visibility != View.VISIBLE) }
            setOnApplyWindowInsetsListener { _, insets ->
                val c = insets.getInsets(WindowInsets.Type.displayCutout())
                val m = dp(14)
                topBar.setPadding(m + c.left, m + c.top, m + c.right, 0)
                bottomBar.setPadding(m + c.left, 0, m + c.right, dp(20) + c.bottom)
                insets
            }
        }
        setContentView(root)
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun togglePlay() {
        if (video.isPlaying) video.pause() else {
            if (video.currentPosition >= video.duration - 100) video.seekTo(0)
            video.start()
        }
        showState()
        hideSoon()
    }

    private fun showState() { playButton.text = if (video.isPlaying) "❚❚" else "▶" }

    private fun showTime(ms: Int) {
        fun of(t: Int) = "%d:%02d".format(t / 60_000, t / 1000 % 60)
        time.text = "${of(ms)} / ${of(video.duration.coerceAtLeast(0))}"
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!seeking && video.isPlaying) bar.progress = video.currentPosition
            showState()
            main.postDelayed(this, 100)
        }
    }

    private val hide = Runnable { if (video.isPlaying && !seeking) showControls(false) }
    private fun hideSoon() {
        main.removeCallbacks(hide)
        main.postDelayed(hide, 2500)
    }
    private fun showControls(on: Boolean) {
        for (v in listOf(topBar, bottomBar)) v.visibility = if (on) View.VISIBLE else View.GONE
        if (on) hideSoon()
    }

    private fun openWith() {
        val uri = intent.data ?: return
        runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
        }
    }

    override fun onResume() {
        super.onResume()
        // Only paused (the "Open with…" sheet over it), its surface stayed and nothing prepares it anew.
        if (::video.isInitialized) tick.run()
        if (intent.getBooleanExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, false) && poseListener.canDetectOrientation()) poseListener.enable()
    }

    override fun onPause() {
        poseListener.disable()
        main.removeCallbacks(tick)
        main.removeCallbacks(hide)
        if (::video.isInitialized) {
            // Its surface goes; prepared again on the way back, it goes on from here.
            resumePlaying = video.isPlaying
            resumeAt = video.currentPosition
            video.pause()
        }
        super.onPause()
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
}
