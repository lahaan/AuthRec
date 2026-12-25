package com.authrec

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.authrec.color.LogProfile
import com.authrec.color.Look
import com.authrec.color.LookParams
import com.authrec.color.Looks
import com.authrec.color.ToneCurve
import com.authrec.ui.DialBar
import com.authrec.ui.Glass
import com.authrec.ui.GlassDialog
import com.authrec.ui.GlassDrawable
import com.authrec.ui.LookCurveView
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The look editor: a log frame (grabbed from the camera, or from a clip) shown through the look
 * being made, and the look's parameters on a glass panel beside it (under it with the phone
 * upright), a tab per kind: Tone (sliders, or a custom curve), Colour, Toning (split toning),
 * Mixer. The frame can be swapped for a reference scene ([ReferenceFrames]) or a clip's. Save stores an editable
 * look for the app and, unless switched off there, a .cube for a log profile in Download/AuthRec
 * (for Resolve and friends). Press and hold the picture to compare with the plain Rec.709 view.
 *
 * Opened with [EXTRA_SAMPLE] (the frame) and [EXTRA_PROFILE] (its log), on [EXTRA_LOOK] (a
 * `.look.json` anywhere: one from the app's looks is edited, any other is a start) or
 * [EXTRA_PRESET] (a built-in's name); hands back [EXTRA_LOOK], the saved file.
 *
 * Rebuilt in the Glass look in 2026-12 (the one before: [OldLookEditorActivity]). What changed
 * besides the paint: sliders move from where they were instead of jumping to the finger (the old
 * list scrolled under the same finger), stop at their neutral value and go back to it on a
 * double-tap; one step back (Undo) for everything, Reset and "Start from" included; a list to
 * start from instead of a button that stepped through the built-ins; the .cube's log profile is
 * asked at Save instead of being whatever "Frame is" said; leaving with changes asks first.
 */
class LookEditorActivity : Activity() {

    private var profile = LogProfile.APPLE_LOG
    private var params = LookParams()
    private var lookName = "My look"
    /** The saved look this is an edit of (a file among the app's looks), or null: a new one. */
    private var openedFile: File? = null
    /** What Save would write nothing new over: the parameters as opened or as last saved. */
    private var cleanParams = params
    /**
     * Texture, Clarity and Dehaze, −100..100: the camera's settings, not the look's (a LUT can't
     * hold what depends on a pixel's surroundings), so a look saved with one of them set goes back
     * with [EXTRA_DIALS] and the camera keeps both in a profile. Null: not offered (no opener gave them).
     */
    private var dials: List<Int>? = null
    /** As the camera had them; and as opened or last saved. */
    private var startDials: List<Int>? = null
    private var cleanDials: List<Int>? = null
    private val dialsOn get() = dials?.any { it != 0 } == true
    /** The passes of the dials can't run here (an emulator without compute shaders): the picture is without them. */
    @Volatile private var dialsUnseen = false
    private val dialPasses = com.authrec.gl.FinishPreview()

    /** What Undo steps through. */
    private data class Step(val params: LookParams, val dials: List<Int>?)
    private fun now() = Step(params, dials)
    private val undo = ArrayDeque<Step>()
    /** The state when a gesture began: pushed to [undo] at its end if it changed anything. */
    private var gestureStart: Step? = null

    private val kit by lazy { UiKit(this, glass = true) }
    private val style by lazy { intent.getStringExtra(EXTRA_STYLE).orEmpty().split('+', ',') }
    private val asList get() = "list" in style
    private val ambientOn get() = "black" !in style

    private lateinit var root: FrameLayout
    private lateinit var frame: LinearLayout
    private lateinit var pictureBox: FrameLayout
    private lateinit var image: ImageView
    private lateinit var ambient: ImageView
    private lateinit var hint: TextView
    private lateinit var panel: LinearLayout
    private lateinit var title: TextView
    private lateinit var undoButton: View
    private lateinit var scroll: ScrollView
    private lateinit var pager: ViewGroup
    private var pages = listOf<View>()
    private var markTab: (Int) -> Unit = {}
    private var tab = 0
    /** The Tone tab shows the curve instead of the sliders. */
    private var curveShown = false
    /** The reference scene standing in for the camera's frame, if one was picked. */
    private var reference: ReferenceFrames.Frame? = null
    /** Refreshers of every control, for when the parameters change wholesale. */
    private val controls = mutableListOf<() -> Unit>()

    private var source: IntArray? = null
    private var sourceW = 0
    private var sourceH = 0
    /** A quarter of the pixels, shown while a slider is dragged. */
    private var small: IntArray? = null
    private var smallW = 0
    private var smallH = 0
    private var showingBefore = false
    private var dragging = false

    private val worker = HandlerThread("look-preview").apply { start() }
    private val workerHandler = Handler(worker.looper)
    private val main = Handler(Looper.getMainLooper())
    private val renderVersion = AtomicInteger()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The way up the camera's screen was; from then on the phone's pose (below), where the camera's does.
        // (An opener that never set one has "unspecified", which would hand the choice to the system.)
        requestedOrientation = intent.getIntExtra(EXTRA_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            .takeIf { it != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } ?: ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        intent.getStringExtra(EXTRA_PROFILE)?.let { name -> runCatching { LogProfile.valueOf(name) }.onSuccess { profile = it } }
        intent.getStringExtra(EXTRA_LOOK)?.let { path ->
            runCatching { Look.load(File(path)) }.onSuccess {
                params = it.params
                lookName = it.name
                // A look from elsewhere (a generated one in the cache) is a new look here.
                if (File(path).parentFile?.absolutePath == lutDir().absolutePath) openedFile = File(path)
            }
        }
        intent.getStringExtra(EXTRA_PRESET)?.let { name ->
            Looks.presets.firstOrNull { it.name == name }?.let {
                params = it.params
                lookName = "${it.name} (mine)"
            }
        }
        // Create: the look it starts from is only where it starts; what is saved is a new one.
        if (intent.getBooleanExtra(EXTRA_NEW, false)) {
            openedFile = null
            lookName = freeName(lookName)
        }
        cleanParams = params
        dials = intent.getIntArrayExtra(EXTRA_DIALS)?.takeIf { it.size == 3 }?.map { it.coerceIn(-100, 100) }
        startDials = dials
        cleanDials = dials
        reference = ReferenceFrames.find(this, intent.getStringExtra(EXTRA_REFERENCE))
        savedInstanceState?.let { s ->
            s.getIntArray("dials")?.let { dials = it.toList() }
            s.getIntArray("cleanDials")?.let { cleanDials = it.toList() }
            s.getString("params")?.let { runCatching { params = LookParams.fromJson(JSONObject(it)) } }
            s.getString("clean")?.let { runCatching { cleanParams = LookParams.fromJson(JSONObject(it)) } }
            lookName = s.getString("name", lookName)
            s.getString("profile")?.let { name -> runCatching { LogProfile.valueOf(name) }.onSuccess { profile = it } }
            mixBand = s.getInt("band", mixBand)
            tab = s.getInt("tab", 0)
            curveShown = s.getBoolean("curve", false)
            reference = ReferenceFrames.find(this, s.getString("reference"))
        }
        window.apply {
            setDecorFitsSystemWindows(false)
            attributes = attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        }
        buildUi()
        // (After the content view: the window has no decor, and so no controller, before it.)
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        arrange()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { leave() }
        }
        val turn = intent.getIntExtra(EXTRA_TURN, 0)
        reference?.let { useReference(it, quiet = true) }
            ?: intent.getStringExtra(EXTRA_SAMPLE)?.let { path -> BitmapFactory.decodeFile(path)?.let { setSample(it, turn) } }
        if (source == null) say("No frame yet: \"Frame…\" has scenes to work on", stay = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("params", params.toJson().toString())
        outState.putString("clean", cleanParams.toJson().toString())
        outState.putString("name", lookName)
        outState.putString("profile", profile.name)
        outState.putInt("band", mixBand)
        outState.putInt("tab", tab)
        outState.putBoolean("curve", curveShown)
        outState.putString("reference", reference?.asset)
        dials?.let { outState.putIntArray("dials", it.toIntArray()) }
        cleanDials?.let { outState.putIntArray("cleanDials", it.toIntArray()) }
    }

    /** [base], or with the first number after it that no look of the user's has. */
    private fun freeName(base: String): String {
        fun taken(name: String) = File(lutDir(), Look.safeName(name) + Look.SUFFIX).exists()
        if (!taken(base)) return base
        val stem = base.replace(Regex(" \\d+$"), "")
        return (2..999).map { "$stem $it" }.firstOrNull { !taken(it) } ?: base
    }

    override fun onResume() {
        super.onResume()
        if (intent.getBooleanExtra(EXTRA_FOLLOW_POSE, false) && poseListener.canDetectOrientation()) poseListener.enable()
    }

    override fun onPause() {
        poseListener.disable()
        super.onPause()
    }

    override fun onDestroy() {
        workerHandler.post { dialPasses.release() }
        worker.quitSafely()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = leave()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    // ---- Pose: the screen turns with the phone, as the camera's does ----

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
                if (degrees == ORIENTATION_UNKNOWN) return // flat: as it is
                val snapped = ((degrees + 45) / 90 % 4) * 90
                // Near a diagonal the pose stays (the camera's rule), and it has to hold a moment.
                val off = abs(((degrees - heldDegrees + 540) % 360) - 180)
                if ((heldDegrees < 0 || off > 60) && snapped != heldDegrees) {
                    heldDegrees = snapped
                    main.removeCallbacks(applyPose)
                    main.postDelayed(applyPose, 250)
                }
            }
        }
    }

    // ---- Screen ----

    private fun lutDir() = File(getExternalFilesDir(null), "luts").apply { mkdirs() }

    private fun buildUi() {
        // Behind everything, the picture itself, blurred far and dark: something for the glass to
        // sit on that follows the grade (the camera's panels have the live image there).
        ambient = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setRenderEffect(RenderEffect.createBlurEffect(dp(60).toFloat(), dp(60).toFloat(), Shader.TileMode.MIRROR))
            alpha = 0.45f
            visibility = if (ambientOn) View.VISIBLE else View.GONE
        }
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { showingBefore = true; render(); showHint() }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { showingBefore = false; render(); showHint() }
                }
                true
            }
        }
        hint = kit.label("", 12f).apply {
            background = GlassDrawable(dp(14).toFloat(), solid = true).apply { baseColor = 0x99101418.toInt() }
            setPadding(dp(11), dp(5), dp(11), dp(6))
            maxLines = 2
        }
        pictureBox = FrameLayout(this).apply {
            addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(hint, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            })
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeHint() }
        }
        showHint()

        // Header: leave, the look's name, a step back, save.
        title = kit.label(lookName, 15f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener { askSave() }
        }
        undoButton = kit.button("Undo") { stepBack() }.apply { compact() }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.button("✕") { leave() }.apply {
                compact()
                contentDescription = "Close"
            })
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            // Make a look (from words or a picture) from here too; not when it is what opened this.
            if (intent.getBooleanExtra(EXTRA_AI, false)) addView(kit.button("AI") { openMaker() }.apply {
                compact()
                contentDescription = "Make a look from words or a picture"
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(undoButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(kit.button("Save") { askSave() }.apply {
                compact()
                kit.setOn(this, true)
            })
        }

        pages = listOf(tonePage(), colourPage(), toningPage(), mixerPage()) + listOfNotNull(dials?.let { detailPage() })
        val names = listOf("Tone", "Colour", "Toning", "Mixer") + listOfNotNull(dials?.let { "Detail" })
        val tabs: View?
        if (asList) {
            // Variant (adb editor=list): everything in one list under headings.
            tabs = null
            pager = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                pages.forEachIndexed { i, p ->
                    addView(kit.label(names[i], 12f, dim = true).apply {
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setPadding(dp(4), dp(if (i == 0) 2 else 12), 0, dp(2))
                    })
                    addView(p)
                }
            }
        } else {
            val (row, mark) = track(names, tabs = true) { showTab(it, animate = true) }
            // Five names in the width four had.
            if (names.size > 4) (0 until row.childCount).forEach { row.getChildAt(it).apply { setPadding(dp(10), paddingTop, dp(10), paddingBottom) } }
            tabs = row
            markTab = mark
            // All pages stay laid out, so the panel is as tall as the tallest and nothing jumps
            // (upright, the picture above would) when the tab changes.
            pager = FrameLayout(this).apply { pages.forEach { addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) } }
        }
        scroll = ScrollView(this).apply {
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
            isVerticalScrollBarEnabled = false
            addView(pager, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            fun add(text: String, onClick: () -> Unit) = addView(kit.button(text, onClick).apply { compact() },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            add("Start from…") { askStart() }
            add("Reset") { change { params = LookParams(); dials = dials?.map { 0 } }; say("Everything back to neutral") }
            add("Frame…") { askFrame() }
        }

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(dp(24).toFloat(), solid = true).apply { baseColor = if (ambientOn) 0x8C101418.toInt() else 0xFF15181C.toInt() }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            tabs?.let {
                addView(FrameLayout(this@LookEditorActivity).apply { addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)) },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            }
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
            addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }

        frame = LinearLayout(this).apply {
            addView(pictureBox)
            addView(panel)
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(ambient, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // A shade over the blur: the surround stays well under the picture's own brightness.
            addView(View(this@LookEditorActivity).apply { setBackgroundColor(0x66000000) }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // Clear of the camera cut-out, whichever side it is on.
            setOnApplyWindowInsetsListener { _, insets ->
                val cut = insets.getInsets(WindowInsets.Type.displayCutout())
                frame.setPadding(cut.left, cut.top, cut.right, cut.bottom)
                insets
            }
        }
        setContentView(root)
        showTab(tab, animate = false)
        refresh()
    }

    private fun TextView.compact() {
        setPadding(dp(13), dp(8), dp(13), dp(8))
    }

    /** Picture beside the panel in landscape, above it upright. */
    private fun arrange() {
        val size = windowManager.currentWindowMetrics.bounds
        val upright = size.height() > size.width()
        val m = dp(10)
        frame.orientation = if (upright) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (upright) {
            pictureBox.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { setMargins(m, m, m, 0) }
            // The panel is as tall as its rows; in one list (the variant) it takes the lower half and scrolls.
            panel.layoutParams = (if (asList) LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)).apply { setMargins(m, m, m, m) }
            scroll.layoutParams = (scroll.layoutParams as LinearLayout.LayoutParams).apply {
                height = if (asList) 0 else WRAP_CONTENT
                weight = if (asList) 1f else 0f
            }
        } else {
            val width = (size.width() * 0.4f).toInt().coerceIn(dp(320), dp(400))
            pictureBox.layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { setMargins(m, m, 0, m) }
            panel.layoutParams = LinearLayout.LayoutParams(width, MATCH_PARENT).apply { setMargins(m, m, m, m) }
            scroll.layoutParams = (scroll.layoutParams as LinearLayout.LayoutParams).apply {
                height = 0
                weight = 1f
            }
        }
        frame.requestLayout()
    }

    private fun showTab(i: Int, animate: Boolean) {
        if (asList) return
        tab = i
        markTab(i)
        pages.forEachIndexed { k, p ->
            p.animate().cancel()
            if (k == i) {
                p.visibility = View.VISIBLE
                if (animate) {
                    p.alpha = 0f
                    p.animate().alpha(1f).setDuration(180).start()
                } else p.alpha = 1f
            } else p.visibility = View.INVISIBLE
        }
        scroll.scrollTo(0, 0)
    }

    /** The line over the picture: what holding it does, or [message] for a few seconds. */
    private var message: String? = null
    private val clearMessage = Runnable { message = null; showHint() }

    private fun say(text: String, stay: Boolean = false) {
        message = text
        main.removeCallbacks(clearMessage)
        if (!stay) main.postDelayed(clearMessage, 4500)
        showHint()
    }

    /** The line sits in the picture's own corner, not the corner of the room left for it. */
    private fun placeHint() {
        if (sourceW == 0 || pictureBox.width == 0) return
        val scale = minOf(pictureBox.width / sourceW.toFloat(), pictureBox.height / sourceH.toFloat())
        hint.translationX = (pictureBox.width - sourceW * scale) / 2
        hint.translationY = -(pictureBox.height - sourceH * scale) / 2
    }

    private fun showHint() {
        hint.text = when {
            showingBefore -> "Plain Rec.709, without the look"
            message != null -> message
            else -> "Hold to compare"
        }
    }

    // ---- Controls ----

    private fun pct(v: Float) = "%.0f%%".format(v * 100)
    private fun signedPct(v: Float) = "%+.0f".format(v * 100).let { if (it == "+0" || it == "-0") "0" else it }
    private fun degrees(v: Float) = "%.0f°".format(v)

    private fun page(build: LinearLayout.() -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        build()
    }

    private fun tonePage() = page {
        val sliders = page {
            addView(slider("Exposure", -2f, 2f, 0f, { "%+.1f EV".format(it).replace("+0.0", "0.0").replace("-0.0", "0.0") }, { params.exposure }, row = TONE_ROW) { params = params.copy(exposure = it) })
            addView(slider("Contrast", -1f, 1f, 0f, ::signedPct, { params.contrast }, row = TONE_ROW) { params = params.copy(contrast = it) })
            addView(slider("Highlights", -1f, 1f, 0f, ::signedPct, { params.highlights }, row = TONE_ROW) { params = params.copy(highlights = it) })
            // Moved here, Shadows is the lift that keeps black black (LookParams.tone 2); a look made
            // before that keeps its first kind until this slider is touched.
            addView(slider("Shadows", -1f, 1f, 0f, ::signedPct, { params.shadows }, row = TONE_ROW) { params = params.copy(shadows = it, tone = if (it > 0) 2 else 1) })
            addView(slider("Fade", 0f, 1f, 0f, ::pct, { params.fade }, row = TONE_ROW) { params = params.copy(fade = it) })
        }
        // The custom curve, as tall as the sliders it takes the place of.
        val curve = LookCurveView(this@LookEditorActivity,
            onStart = {
                gestureStart = now()
                dragging = true
            },
            onChange = {
                params = params.copy(curve = it)
                render()
            },
            onEnd = {
                dragging = false
                gestureStart?.let { if (it != now()) push(it) }
                gestureStart = null
                render()
            })
        controls += { curve.set(params.curve) }
        val shapes = LinearLayout(this@LookEditorActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(kit.button("S-curve") { change { params = params.copy(curve = ToneCurve.S) } }.apply { compact() },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(kit.button("Straight") { change { params = params.copy(curve = emptyList()) } }.apply { compact() })
        }
        lateinit var mark: (Int) -> Unit
        fun show(curveOn: Boolean, tell: Boolean) {
            curveShown = curveOn
            mark(if (curveOn) 1 else 0)
            sliders.visibility = if (curveOn) View.INVISIBLE else View.VISIBLE
            curve.visibility = if (curveOn) View.VISIBLE else View.INVISIBLE
            shapes.visibility = curve.visibility
            if (curveOn && tell) say("Drag the line to bend it; double-tap a point to take it out")
        }
        val (switch, markSwitch) = track(listOf("Sliders", "Curve"), tabs = false) { show(it == 1, tell = true) }
        mark = markSwitch
        addView(LinearLayout(this@LookEditorActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(switch)
            addView(View(this@LookEditorActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(shapes)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(2) })
        addView(FrameLayout(this@LookEditorActivity).apply {
            addView(sliders, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(curve, FrameLayout.LayoutParams(MATCH_PARENT, dp(TONE_ROW * 5)))
        })
        show(curveShown, tell = false)
    }

    /** Texture, Clarity and Dehaze: the camera's, shown here because a look is judged with them. */
    private fun detailPage() = page {
        fun dial(i: Int, name: String) = addView(slider(name, -1f, 1f, 0f, ::signedPct, { (dials?.get(i) ?: 0) / 100f }) { v ->
            dials = dials?.toMutableList()?.also { it[i] = (v * 100).roundToInt() }
        })
        dial(0, "Texture")
        dial(1, "Clarity")
        dial(2, "Dehaze")
        val about = kit.label("", 11.5f, dim = true).apply {
            setLineSpacing(0f, 1.12f)
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        val notice = kit.label("These aren't colour, so a LUT can't hold them: Save makes a profile that keeps them with the look.", 11.5f).apply {
            setLineSpacing(0f, 1.12f)
            setTextColor(WARM)
            setPadding(dp(4), dp(6), dp(4), 0)
        }
        addView(about)
        addView(notice)
        controls += {
            about.text = if (dialsUnseen) "This device can't show them here: the picture is without them. The camera's viewfinder shows them."
                else "Shown by the camera's own passes. Texture works on detail finer than this small picture, so here it looks coarser than in the camera."
            // (Kept in the layout: the panel is as tall as its tallest page.)
            notice.visibility = if (dialsOn) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun colourPage() = page {
        addView(slider("Temperature", -1f, 1f, 0f, ::signedPct, { params.temperature }, tint = { if (params.temperature < 0) COOL else WARM }) { params = params.copy(temperature = it) })
        addView(slider("Tint", -1f, 1f, 0f, ::signedPct, { params.tint }, tint = { if (params.tint < 0) GREEN else MAGENTA }) { params = params.copy(tint = it) })
        // Black & white leaves these two (and the mixer) nothing to work on.
        val sat = slider("Saturation", 0f, 2f, 1f, ::pct, { params.saturation }) { params = params.copy(saturation = it) }
        val vib = slider("Vibrance", -1f, 1f, 0f, ::signedPct, { params.vibrance }) { params = params.copy(vibrance = it) }
        addView(sat)
        addView(vib)
        val (mono, markMono) = track(listOf("Colour", "Black & white"), tabs = false) { i -> change { params = params.copy(mono = i == 1) } }
        addView(LinearLayout(this@LookEditorActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ROW)
            addView(kit.label("Picture", 13f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
            addView(mono)
        })
        controls += {
            markMono(if (params.mono) 1 else 0)
            sat.alpha = if (params.mono) 0.4f else 1f
            vib.alpha = sat.alpha
        }
    }

    private fun toningPage() = page {
        fun hueColour(h: Float) = Color.HSVToColor(floatArrayOf(h, 0.7f, 1f))
        addView(slider("Shadow tint", 0f, 1f, 0f, ::pct, { params.shadowTint }, tint = { hueColour(params.shadowHue) }) { params = params.copy(shadowTint = it) })
        addView(slider("Shadow hue", 0f, 360f, null, ::degrees, { params.shadowHue }, rainbow = true, tint = { hueColour(params.shadowHue) }) { params = params.copy(shadowHue = it) })
        addView(slider("Highlight tint", 0f, 1f, 0f, ::pct, { params.highlightTint }, tint = { hueColour(params.highlightHue) }) { params = params.copy(highlightTint = it) })
        addView(slider("Highlight hue", 0f, 360f, null, ::degrees, { params.highlightHue }, rainbow = true, tint = { hueColour(params.highlightHue) }) { params = params.copy(highlightHue = it) })
    }

    /** Band the colour mixer's sliders edit (index into [Looks.MIX_BANDS]). */
    private var mixBand = 3

    /** Colour mixer: pick a hue band with the swatches, then its hue / saturation / lightness. */
    private fun mixerPage() = page {
        fun colourOf(i: Int) = Color.HSVToColor(floatArrayOf(Looks.MIX_BANDS[i].second, 0.75f, 0.95f))
        val bandName = kit.label("", 13f)
        val swatches = LinearLayout(this@LookEditorActivity).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = Looks.MIX_BANDS.mapIndexed { i, (name, _) ->
            Swatch(this@LookEditorActivity, colourOf(i)).apply {
                contentDescription = name
                setOnClickListener {
                    mixBand = i
                    refresh()
                }
                swatches.addView(this, LinearLayout.LayoutParams(0, dp(30), 1f))
            }
        }
        addView(LinearLayout(this@LookEditorActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(bandName, LinearLayout.LayoutParams(dp(LABEL), WRAP_CONTENT).apply { marginStart = dp(4) })
            addView(swatches, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4); bottomMargin = dp(4) })
        controls += {
            bandName.text = Looks.MIX_BANDS[mixBand].first
            chips.forEachIndexed { i, chip ->
                chip.chosen = i == mixBand
                chip.changed = params.mixHue[i] != 0f || params.mixSat[i] != 0f || params.mixLum[i] != 0f
                chip.invalidate()
            }
        }
        fun band(values: List<Float>) = values[mixBand]
        fun with(values: List<Float>, v: Float) = values.toMutableList().also { it[mixBand] = v }
        val tint = { colourOf(mixBand) }
        addView(slider("Hue", -30f, 30f, 0f, { "%+.0f°".format(it).let { s -> if (s == "+0°" || s == "-0°") "0°" else s } }, { band(params.mixHue) }, tint = tint) {
            params = params.copy(mixHue = with(params.mixHue, it))
        })
        addView(slider("Saturation", -1f, 1f, 0f, ::signedPct, { band(params.mixSat) }, tint = tint) { params = params.copy(mixSat = with(params.mixSat, it)) })
        addView(slider("Lightness", -1f, 1f, 0f, ::signedPct, { band(params.mixLum) }, tint = tint) { params = params.copy(mixLum = with(params.mixLum, it)) })
    }

    /**
     * A row: name, the bar, the value. The bar is the Adjust panel's ([DialBar]): a drag moves the
     * value from where it was, it catches at [neutral] and a double-tap puts it back there (null:
     * no such place, a hue). Its fill runs from the neutral point, in [tint]; [rainbow]: the track
     * is the hue circle.
     */
    private fun slider(
        label: String, min: Float, max: Float, neutral: Float?, format: (Float) -> String, get: () -> Float,
        rainbow: Boolean = false, tint: (() -> Int)? = null, row: Int = ROW, set: (Float) -> Unit,
    ): View {
        val steps = 1000
        fun toProgress(v: Float) = ((v - min) / (max - min) * steps + 0.5f).toInt().coerceIn(0, steps)
        val neutralStep = neutral?.let { toProgress(it) } ?: -1
        val value = kit.label("", 12f, dim = true).apply {
            gravity = Gravity.END
            fontFeatureSettings = "tnum"
        }
        val bar = DialBar(this, neutralStep).apply {
            this.max = steps
            progress = toProgress(get())
            splitTrack = false
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            // (The bar's own height is the row's: a lower row takes it from the padding.)
            val v = dp(10) - dp(ROW - row) / 2
            setPadding(dp(12), v, dp(12), v)
        }
        val trackDrawable = SliderTrack(bar, if (neutralStep >= 0) neutralStep / steps.toFloat() else -1f, rainbow, resources.displayMetrics.density)
        bar.progressDrawable = trackDrawable
        bar.minHeight = dp(4)
        bar.maxHeight = dp(4)
        fun show() {
            value.text = format(get())
            value.setTextColor(if (neutral != null && toProgress(get()) == neutralStep) Glass.TEXT_DIM else Glass.TEXT)
            trackDrawable.color = tint?.invoke() ?: Glass.ACCENT
            if (rainbow) bar.thumbTintList = ColorStateList.valueOf(trackDrawable.color)
            trackDrawable.invalidateSelf()
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                set(if (p == neutralStep && neutral != null) neutral else min + (max - min) * p / steps)
                // Others may show this one's colour (a tint's bar follows its hue).
                refresh(render = false)
                render()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {
                gestureStart = now()
                dragging = true
            }
            override fun onStopTrackingTouch(sb: SeekBar) {
                dragging = false
                gestureStart?.let { if (it != now()) push(it) }
                gestureStart = null
                render()
            }
        })
        controls += {
            val p = toProgress(get())
            if (bar.progress != p) bar.progress = p
            show()
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(row)
            addView(kit.label(label, 13f), LinearLayout.LayoutParams(dp(LABEL), WRAP_CONTENT).apply { marginStart = dp(4) })
            addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(value, LinearLayout.LayoutParams(dp(50), WRAP_CONTENT).apply { marginEnd = dp(4) })
        }
    }

    /** The settings sheet's track ([UiKit.track]): the chosen cell on a pill that slides; [tabs]: the light pill. */
    private fun track(options: List<String>, tabs: Boolean, onPick: (Int) -> Unit) = kit.track(options, tabs, onPick)

    /** Every control shows [params] again. */
    private fun refresh(render: Boolean = true) {
        controls.forEach { it() }
        title.text = lookName
        undoButton.isEnabled = undo.isNotEmpty()
        undoButton.alpha = if (undo.isNotEmpty()) 1f else 0.4f
        if (render) render()
    }

    /** A change made in one go (a tap): one step for Undo. */
    private fun change(action: () -> Unit) {
        val before = now()
        action()
        if (now() != before) push(before)
        refresh()
    }

    private fun push(before: Step) {
        undo.addLast(before)
        if (undo.size > 60) undo.removeFirst()
        undoButton.isEnabled = true
        undoButton.alpha = 1f
    }

    private fun stepBack() {
        val step = undo.removeLastOrNull() ?: return
        params = step.params
        dials = step.dials
        refresh()
    }

    // ---- Start from, frame, leaving ----

    private fun dialogTitle(text: String) = kit.label(text, 18f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }

    private fun listRow(text: String, onClick: () -> Unit) = kit.label(text, 14f).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(40)
        setPadding(dp(12), 0, dp(12), 0)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                setColor(Glass.PRESSED)
                cornerRadius = dp(12).toFloat()
            })
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        setOnClickListener { onClick() }
    }

    /** A built-in or one of the user's own looks as the starting point (the old button stepped through the built-ins only). */
    private fun askStart() {
        var dialog: Dialog? = null
        fun start(look: Look, mine: Boolean) {
            dialog?.dismiss()
            change { params = look.params }
            // An edit of a saved look keeps its name; a new one is named after where it started.
            if (openedFile == null) lookName = if (mine) "${look.name} 2" else "${look.name} (mine)"
            refresh(render = false)
            say("Starting from \"${look.name}\"")
        }
        val own = lutDir().listFiles().orEmpty().filter { it.name.endsWith(Look.SUFFIX) }.sortedBy { it.name.lowercase() }
            .mapNotNull { f -> runCatching { Look.load(f) }.getOrNull() }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(18), dp(12), dp(4))
            addView(dialogTitle("Start from").apply { setPadding(dp(12), 0, dp(12), dp(8)) })
            fun heading(text: String) = addView(kit.label(text, 12f, dim = true).apply { setPadding(dp(12), dp(8), dp(12), dp(2)) })
            // Two abreast: nine built-ins in one column are taller than a landscape screen.
            fun rows(looks: List<Look>, mine: Boolean) = looks.chunked(2).forEach { pair ->
                addView(LinearLayout(this@LookEditorActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    pair.forEach { look -> addView(listRow(look.name) { start(look, mine) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
                    if (pair.size == 1) addView(View(this@LookEditorActivity), LinearLayout.LayoutParams(0, 1, 1f))
                })
            }
            heading("Built in")
            rows(Looks.presets, mine = false)
            if (own.isNotEmpty()) {
                heading("Yours")
                rows(own, mine = true)
            }
        }
        dialog = GlassDialog.show(this, kit, ScrollView(this).apply { addView(list) }, listOf(GlassDialog.Action("Cancel")))
    }

    /** The picture the look is judged on: a frame of a clip instead of the camera's, and the log it is in. */
    private fun askFrame() {
        var dialog: Dialog? = null
        val (profiles, markProfile) = track(LogProfile.entries.map { it.label }, tabs = false) { i ->
            profile = LogProfile.entries[i]
            profileMark(i)
            // (A scene is made into whichever log is chosen; a camera or clip frame is read as it.)
            reference?.let { useReference(it, quiet = true) } ?: render()
        }
        profileMark = markProfile
        markProfile(profile.ordinal)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(4))
            addView(dialogTitle("Preview frame"))
            addView(kit.label("What the look is shown on: the camera's last frame, one of these scenes (a dark room is no place to judge a look), or a frame of a log clip (not of a clip with a look baked in).", 13f, dim = true).apply {
                setLineSpacing(0f, 1.15f)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(ReferenceFrames.strip(this@LookEditorActivity, kit, camera = intent.getStringExtra(EXTRA_SAMPLE) != null, chosen = reference) { picked ->
                dialog?.dismiss()
                if (picked != null) useReference(picked) else useCamera()
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
            addView(LinearLayout(this@LookEditorActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(kit.label("Frame's log", 13f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(profiles)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
            // It opens something: a row with a chevron, as in the settings sheet.
            addView(kit.action("Frame from a clip…") {
                dialog?.dismiss()
                pickClip()
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(8)
                marginStart = -dp(10)
                marginEnd = -dp(10)
            })
        }
        dialog = GlassDialog.show(this, kit, ScrollView(this).apply { addView(content) }, listOf(GlassDialog.Action("Done", main = true)))
    }
    private var profileMark: (Int) -> Unit = {}

    private fun useReference(frame: ReferenceFrames.Frame, quiet: Boolean = false) {
        val bmp = runCatching { ReferenceFrames.load(this, frame, profile) }.getOrNull() ?: return say("Couldn't read that scene")
        reference = frame
        setSample(bmp)
        if (!quiet) say("${frame.label}: a reference scene")
    }

    private fun useCamera() {
        val bmp = intent.getStringExtra(EXTRA_SAMPLE)?.let { BitmapFactory.decodeFile(it) } ?: return
        reference = null
        setSample(bmp, intent.getIntExtra(EXTRA_TURN, 0))
        say("The camera's frame")
    }

    private fun leave() = leaveThen { finish() }

    /** [go] at once, or after asking when there is something unsaved. */
    private fun leaveThen(go: () -> Unit) {
        if (params == cleanParams && dials == cleanDials) return go()
        GlassDialog.message(this, kit, "Leave without saving?", "The changes to \"$lookName\" would be lost.", listOf(
            GlassDialog.Action("Discard", danger = true) { go() },
            GlassDialog.Action("Keep editing", main = true),
        ))
    }

    /** Make a look in the editor's place: what it makes goes to whoever opened the editor. */
    private fun openMaker() = leaveThen {
        startActivity(Intent(this, com.authrec.lookgen.LookGenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            .putExtra(EXTRA_PROFILE, intent.getStringExtra(EXTRA_PROFILE))
            .putExtra(EXTRA_SAMPLE, intent.getStringExtra(EXTRA_SAMPLE))
            .putExtra(EXTRA_TURN, intent.getIntExtra(EXTRA_TURN, 0))
            .putExtra(EXTRA_ORIENTATION, requestedOrientation)
            .putExtra(EXTRA_FOLLOW_POSE, intent.getBooleanExtra(EXTRA_FOLLOW_POSE, false)))
        finish()
    }

    // ---- Preview ----

    /** [turn]: clockwise quarter turns (in degrees) that put the frame upright. */
    private fun setSample(bmp: Bitmap, turn: Int = 0) {
        val scaled = workingSize(bmp)
        val upright = if (turn % 360 != 0) Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, Matrix().apply { postRotate(turn.toFloat()) }, true) else scaled
        sourceW = upright.width
        sourceH = upright.height
        source = IntArray(sourceW * sourceH).also { upright.getPixels(it, 0, sourceW, 0, 0, sourceW, sourceH) }
        val half = Bitmap.createScaledBitmap(upright, (sourceW / 2).coerceAtLeast(1), (sourceH / 2).coerceAtLeast(1), true)
        smallW = half.width
        smallH = half.height
        small = IntArray(smallW * smallH).also { half.getPixels(it, 0, smallW, 0, 0, smallW, smallH) }
        // The picture's own shape with rounded corners, like every other pane here.
        image.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val scale = minOf(view.width / sourceW.toFloat(), view.height / sourceH.toFloat())
                val w = (sourceW * scale).toInt()
                val h = (sourceH * scale).toInt()
                val l = (view.width - w) / 2
                val t = (view.height - h) / 2
                outline.setRoundRect(l, t, l + w, t + h, dp(18).toFloat())
            }
        }
        image.clipToOutline = true
        image.invalidateOutline()
        placeHint()
        render()
    }

    /**
     * Re-renders off the main thread; only the newest request gets displayed. While a slider is
     * dragged a quarter of the pixels (it follows the finger), the whole frame once it rests.
     */
    private fun render() {
        val full = source ?: return
        val quick = dragging && small != null
        val src = if (quick) small!! else full
        val w = if (quick) smallW else sourceW
        val h = if (quick) smallH else sourceH
        val version = renderVersion.incrementAndGet()
        val p = if (showingBefore) Looks.REC709.params else params
        val prof = profile
        val d = dials?.takeIf { dialsOn && !showingBefore }
        workerHandler.post {
            if (version != renderVersion.get()) return@post
            val lut = Looks.bake("preview", p, prof, size = 25)
            val dst = IntArray(src.size)
            lut.applyTo(src, dst)
            val plain = Bitmap.createBitmap(dst, w, h, Bitmap.Config.ARGB_8888)
            // The dials on the finished picture, as in the camera (the quick picture is half the size: an octave on).
            val finished = d?.let { dialPasses.apply(plain, it[0] / 100f, it[1] / 100f, it[2] / 100f, octave = if (quick) 3 else 2) }
            val out = finished ?: plain
            val unseen = d != null && finished == null
            main.post {
                if (unseen != dialsUnseen) {
                    dialsUnseen = unseen
                    if (!isDestroyed) refresh(render = false)
                }
                if (version != renderVersion.get() || isDestroyed) return@post
                image.setImageBitmap(out)
                if (ambientOn) ambient.setImageBitmap(out)
            }
        }
    }

    // ---- Clip frame ----

    private fun pickClip() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }, REQ_CLIP)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_CLIP && resultCode == RESULT_OK && uri != null) loadClipFrame(uri)
    }

    private fun loadClipFrame(uri: Uri) {
        val clip = runCatching {
            MediaMetadataRetriever().use { r ->
                r.setDataSource(this, uri)
                val durUs = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0) * 1000
                r.getScaledFrameAtTime(durUs / 3, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1000, 1000)
            }
        }.getOrNull()
        if (clip == null) {
            say("Couldn't read a frame from that clip")
            return
        }
        reference = null
        // (The retriever has turned it upright already.)
        setSample(clip.copy(Bitmap.Config.ARGB_8888, false) ?: clip)
        say("Clip frame loaded, read as ${profile.label}: \"Frame…\" has the others")
    }

    // ---- Save ----

    /** The name, and whether a .cube goes out with it and for which log (it used to be the frame's, always). */
    private fun askSave() {
        val prefs = getSharedPreferences("authrec", MODE_PRIVATE)
        // Off, or a profile: the frame's unless another was chosen in this dialog before.
        var export: LogProfile? = if (prefs.getBoolean(PREF_EXPORT, true)) profile else null
        val input = EditText(this).apply {
            setText(lookName)
            setSelectAllOnFocus(true)
            isSingleLine = true
            hint = "e.g. Dusk Teal"
            filters = arrayOf(android.text.InputFilter.LengthFilter(40))
            // (No full-screen keyboard editor: in landscape it would hide the dialog.)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(Glass.TEXT)
            setHintTextColor(Glass.TEXT_DIM)
            backgroundTintList = ColorStateList.valueOf(Glass.TEXT_DIM)
        }
        val note = kit.label("", 13f, dim = true).apply { setLineSpacing(0f, 1.15f) }
        fun describe() {
            val e = export
            val editing = openedFile?.let { Look.safeName(input.text.toString().trim()) + Look.SUFFIX == it.name } == true
            val name = input.text.toString().trim().ifEmpty { "My look" }
            note.text = (if (editing) "Updates the look in your list." else if (openedFile != null) "Saved as a new look; \"${openedFile!!.name.removeSuffix(Look.SUFFIX)}\" stays as it is." else "Goes into your looks.") +
                (if (dialsOn) " ${dialsText()} can't go into a LUT, so the profile \"${profileFor(name)}\" keeps ${if (dials!!.count { it != 0 } == 1) "it" else "them"} with the look." else "") +
                (if (e != null) " A .cube for grading ${e.label} clips goes to Download/AuthRec" + (if (dialsOn) ", with the colour only." else ".") else "")
        }
        lateinit var markExport: (Int) -> Unit
        val (exports, mark) = track(listOf("Off") + LogProfile.entries.map { it.label }, tabs = false) { i ->
            export = LogProfile.entries.getOrNull(i - 1)
            markExport(i)
            describe()
        }
        markExport = mark
        mark(export?.let { it.ordinal + 1 } ?: 0)
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = describe()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        })
        describe()
        val exportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.label(".cube", 13f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(exports)
        }
        val buttonsWhileTyping = FrameLayout(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(4))
            addView(dialogTitle(if (dialsOn) "Save look and profile" else "Save look"))
            addView(LinearLayout(this@LookEditorActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(buttonsWhileTyping, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(exportRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(note, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        GlassDialog.show(this, kit, content, listOf(
            GlassDialog.Action("Cancel"),
            GlassDialog.Action("Save", main = true) {
                prefs.edit().putBoolean(PREF_EXPORT, export != null).apply()
                confirmAndSave(input.text.toString().trim().ifEmpty { "My look" }, export)
            },
        ), typing = GlassDialog.Typing(buttonsWhileTyping, listOf(exportRow, note)))
    }

    /** Another look of that name is asked about first (it used to be replaced without a word). */
    private fun confirmAndSave(name: String, export: LogProfile?) {
        val target = File(lutDir(), Look.safeName(name) + Look.SUFFIX)
        if (target.exists() && target != openedFile) {
            GlassDialog.message(this, kit, "Replace \"$name\"?", "A look of that name is in your list already.", listOf(
                GlassDialog.Action("Cancel") { askSave() },
                GlassDialog.Action("Replace", main = true, danger = true) { save(name, export) },
            ))
        } else save(name, export)
    }

    /** "Texture +20 and Dehaze −10": the dials that are set. */
    private fun dialsText() = listOf("Texture", "Clarity", "Dehaze").zip(dials.orEmpty()).filter { it.second != 0 }
        .map { "${it.first} ${"%+d".format(it.second).replace('-', '−')}" }
        .let { if (it.size > 1) it.dropLast(1).joinToString(", ") + " and " + it.last() else it.joinToString() }

    /**
     * The profile that keeps the dials with a look saved as [name]: the one in use, when this is an
     * edit of its look (its other settings stay); else one of the look's name.
     */
    private fun profileFor(name: String): String {
        val inPlace = openedFile?.name == Look.safeName(name) + Look.SUFFIX
        return intent.getStringExtra(EXTRA_PROFILE_NAME)?.takeIf { inPlace } ?: name
    }

    private fun save(name: String, export: LogProfile?) {
        val look = Look(name, params)
        val profileName = profileFor(name)
        val inPlace = openedFile?.name == Look.safeName(name) + Look.SUFFIX
        val file = runCatching { look.save(lutDir()) }.getOrElse {
            Toast.makeText(this, "Couldn't save: ${it.message}", Toast.LENGTH_LONG).show()
            return
        }
        lookName = name
        cleanParams = params
        cleanDials = dials
        val exported = export?.let { runCatching { exportCube(look, it) } }
        val text = "Saved \"$name\"" + (if (dialsOn) " and the profile \"$profileName\" with ${dialsText()}" else "") + when {
            exported == null -> ""
            exported.isSuccess -> "; .cube in Download/AuthRec/${exported.getOrNull()}" + if (dialsOn) " (the colour only)" else ""
            else -> "; the .cube couldn't be written"
        }
        // The camera shows it in its own line; anyone else who opened the editor gets a toast.
        if (callingActivity == null) Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        val result = Intent().putExtra(EXTRA_LOOK, file.absolutePath).putExtra(EXTRA_MESSAGE, text)
        // The dials go back when a profile has to keep them, or when they were moved (to nothing: the camera's go to 0 too).
        dials?.takeIf { dialsOn || it != startDials }?.let {
            result.putExtra(EXTRA_DIALS, it.toIntArray()).putExtra(EXTRA_EDITED, inPlace)
            if (dialsOn || profileName != name) result.putExtra(EXTRA_PROFILE_NAME, profileName)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    /** Writes the look as a 33³ .cube for [profile] to Download/AuthRec; returns the file name. */
    private fun exportCube(look: Look, profile: LogProfile): String {
        val fileName = "${Look.safeName(look.name)}_${profile.label.replace(" ", "")}.cube"
        // An earlier export of the same name goes: MediaStore would call this one "… (1).cube".
        runCatching {
            contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} = ?",
                arrayOf(fileName, Environment.DIRECTORY_DOWNLOADS + "/AuthRec/"))
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AuthRec")
        }) ?: error("can't create $fileName")
        contentResolver.openOutputStream(uri)!!.use { look.toLut(profile).write(it) }
        return fileName
    }

    /** A slider's track: a thin bar, filled from the neutral point to the value, or the hue circle. */
    private class SliderTrack(private val bar: SeekBar, private val neutral: Float, private val rainbow: Boolean, private val density: Float) : Drawable() {
        var color = Glass.ACCENT
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private var hues: LinearGradient? = null

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            hues = null
        }

        override fun onLevelChange(level: Int): Boolean {
            invalidateSelf()
            return true
        }

        override fun draw(c: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val rad = b.height() / 2f
            r.set(b)
            if (rainbow) {
                paint.shader = hues ?: LinearGradient(b.left.toFloat(), 0f, b.right.toFloat(), 0f,
                    IntArray(13) { Color.HSVToColor(0xD9, floatArrayOf(it * 30f % 360f, 0.75f, 1f)) }, null, Shader.TileMode.CLAMP).also { hues = it }
                c.drawRoundRect(r, rad, rad, paint)
                paint.shader = null
                return
            }
            paint.color = 0x38FFFFFF
            c.drawRoundRect(r, rad, rad, paint)
            val at = b.left + b.width() * bar.progress / bar.max.coerceAtLeast(1).toFloat()
            val from = b.left + b.width() * neutral.coerceAtLeast(0f)
            if (abs(at - from) >= 1f) {
                paint.color = color
                r.set(minOf(at, from), b.top.toFloat(), maxOf(at, from), b.bottom.toFloat())
                c.drawRoundRect(r, rad, rad, paint)
            }
            // The neutral point, where it isn't an end: a tick to aim for.
            if (neutral > 0f && neutral < 1f) {
                paint.color = 0x99FFFFFF.toInt()
                c.drawRect(from - density * 0.5f, b.top - density * 2, from + density * 0.5f, b.bottom + density * 2, paint)
            }
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** A colour mixer band: its colour, a ring when it is the one being edited, a dot when it has been changed. */
    private class Swatch(context: android.content.Context, private val colour: Int) : View(context) {
        var chosen = false
        var changed = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()

        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            val inset = if (chosen) 2f * d else 4.5f * d
            r.set(inset, inset, width - inset, height - inset)
            val rad = r.height() / 2
            paint.style = Paint.Style.FILL
            paint.color = colour
            paint.alpha = if (chosen) 255 else 200
            c.drawRoundRect(r, rad, rad, paint)
            if (chosen) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.6f * d
                paint.color = Color.WHITE
                r.inset(0.8f * d, 0.8f * d)
                c.drawRoundRect(r, rad, rad, paint)
            }
            if (changed) {
                paint.style = Paint.Style.FILL
                paint.color = 0xE6101418.toInt()
                c.drawCircle(width / 2f, height / 2f, 2.6f * d, paint)
            }
        }
    }

    companion object {
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_SAMPLE = "sample"
        const val EXTRA_LOOK = "look"
        const val EXTRA_PRESET = "preset"
        /** Clockwise degrees that put the sample upright (it is the sensor's image); 0 without it. */
        const val EXTRA_TURN = "turn"
        /** The opener's `requestedOrientation`: the editor starts the same way up. */
        const val EXTRA_ORIENTATION = "orientation"
        /** The editor's screen turns with the phone (the Glass camera's does). */
        const val EXTRA_FOLLOW_POSE = "followPose"
        /** Debug (adb `--es editor`): `old`, or variants joined by `+`: `list` (no tabs), `black` (no blurred surround). */
        const val EXTRA_STYLE = "style"
        /** A reference scene's asset path ([ReferenceFrames]) to show instead of the sample. */
        const val EXTRA_REFERENCE = "reference"
        /** In the result: what was saved and exported, for the opener to show. */
        const val EXTRA_MESSAGE = "message"
        /** Create: the look named ([EXTRA_LOOK] or [EXTRA_PRESET]) is only where the new one starts. */
        const val EXTRA_NEW = "new"
        /** Show the button that opens Make a look in the editor's place (its result goes to the opener). */
        const val EXTRA_AI = "ai"
        /**
         * Texture, Clarity and Dehaze, an IntArray of three (−100..100): given, the camera's now,
         * which the Detail tab starts from (not given: no such tab). In the result (the same key as
         * Make a look's): what the camera should set, when one is set or was moved; with
         * [EXTRA_PROFILE_NAME], the profile to keep them in with the look, and [EXTRA_EDITED].
         */
        const val EXTRA_DIALS = com.authrec.lookgen.LookGenActivity.EXTRA_DIALS
        /**
         * Given: the profile in use, when the look being edited is its look. In the result: the
         * profile to save or update with the look and the dials.
         */
        const val EXTRA_PROFILE_NAME = "profileName"
        /** In the result, with [EXTRA_DIALS]: the look was saved over the one opened, so the camera's strength and trims stay as they are. */
        const val EXTRA_EDITED = "edited"
        private const val PREF_EXPORT = "lookExportCube"
        private const val REQ_CLIP = 1
        private const val ROW = 38
        /** The Tone tab's rows: lower, so its five and the Sliders / Curve switch fit a 384 dp screen on its side. */
        private const val TONE_ROW = 34
        private const val LABEL = 96
        private const val WARM = 0xFFFFB45C.toInt()
        private const val COOL = 0xFF6FB6FF.toInt()
        private const val GREEN = 0xFF7BE08A.toInt()
        private const val MAGENTA = 0xFFF07BE0.toInt()
    }
}

/**
 * [bmp] at about a thousand pixels, which keeps the looks' preview quick on the CPU. Where a whole share of
 * its size is close to that, exactly that share, so that noise doesn't stand in a grid (see Renderer.captureLogFrame).
 */
internal fun workingSize(bmp: Bitmap): Bitmap {
    val share = maxOf(bmp.width, bmp.height) / 1000f
    if (share <= 1f) return bmp
    val whole = share.roundToInt()
    val by = if (abs(share - whole) < 0.12f) whole.toFloat() else share
    return Bitmap.createScaledBitmap(bmp, (bmp.width / by).roundToInt(), (bmp.height / by).roundToInt(), true)
}
