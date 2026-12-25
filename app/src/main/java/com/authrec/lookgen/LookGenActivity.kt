package com.authrec.lookgen

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.authrec.LookEditorActivity
import com.authrec.color.LogProfile
import com.authrec.color.Look
import com.authrec.color.LookParams
import com.authrec.color.Looks
import com.authrec.ui.Glass
import com.authrec.ui.GlassDialog
import com.authrec.ui.GlassDrawable
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import com.authrec.workingSize
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Make a look: from words (Gemma 4 E2B on the phone, [Llm]; the model is downloaded once, see
 * [ModelStore]) or from a picture's colours ([RefModel], in the app). Opened from Looks (Glass:
 * the sheet's "Make a look" row; Classic: the look menu) with the camera's last log frame, which
 * shows the look as it is made. "Use" saves it among the user's looks and hands it back to the
 * camera, which selects it; "Edit…" opens the look editor on it first.
 *
 * In the Glass look like the editor: the frame beside a glass panel (under it upright), the
 * panel's tabs Words | Picture. While the model works the stage shows with a bar and Cancel:
 * opening it (a few seconds), reading its instructions (~12 s, only the first time: the result is
 * kept in a file beside the model), then writing the look's settings one by one (14–22 s).
 *
 * Takes the editor's extras ([LookEditorActivity.EXTRA_SAMPLE], `EXTRA_PROFILE`, `EXTRA_TURN`,
 * `EXTRA_ORIENTATION`, `EXTRA_FOLLOW_POSE`) and returns its result (`EXTRA_LOOK`, `EXTRA_MESSAGE`).
 * adb: the camera's `--es cmd makelook`.
 */
class LookGenActivity : Activity() {

    private val kit by lazy { UiKit(this, glass = true) }
    private lateinit var store: ModelStore

    private val worker = HandlerThread("lookgen").apply { start() }
    private val work = Handler(worker.looper)
    private val main = Handler(Looper.getMainLooper())
    private var llm: Llm? = null                     // worker thread only
    private val progress = Llm.Progress()
    private val prompt by lazy { Llm.Prompt.read(this) }
    private val refModel by lazy { assets.open("lookgen/ref_model.bin").use { RefModel(it) } }

    /** What runs on the worker now (null: nothing), shown under the tabs; main thread only. */
    private enum class Job { PRELOAD, WORDS, PICTURE, CHECK, IMPORT }
    private var job: Job? = null
    private var jobStart = 0L
    /** Bumped by a cancel: work queued under an older number doesn't start. */
    private val jobId = AtomicInteger()
    /** The words a Make waits to describe while the model is still being opened. */
    private var queuedWords: String? = null
    /** How many looks each description has given on this screen: the next press gives another take. */
    private val takes = HashMap<String, Int>()

    /** The look made last (not yet used), with its suggested name and the dials. */
    private class Made(val name: String, val params: LookParams, val dials: Llm.Result?)
    private var made: Made? = null

    private var profile = LogProfile.APPLE_LOG

    // ---- Views ----
    private lateinit var root: FrameLayout
    private lateinit var frame: LinearLayout
    private lateinit var pictureBox: FrameLayout
    private lateinit var image: ImageView
    private lateinit var ambient: ImageView
    private lateinit var hint: TextView
    private lateinit var panel: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var useButton: TextView
    private lateinit var editButton: TextView
    private var markTab: (Int) -> Unit = {}
    private var tab = 0
    private lateinit var pages: List<View>

    private lateinit var modelBox: LinearLayout
    private lateinit var modelText: TextView
    private lateinit var modelBar: ProgressBar
    private lateinit var modelActions: LinearLayout
    private lateinit var words: EditText
    private lateinit var makeButton: TextView
    private lateinit var ideasView: View
    /** The page's part under the field: the ideas and the Make button. */
    private lateinit var wordsMore: View
    private lateinit var workBox: LinearLayout
    private lateinit var cancelButton: View
    private lateinit var workText: TextView
    private lateinit var workBar: ProgressBar
    private lateinit var resultText: TextView
    private lateinit var modelRow: View
    private lateinit var modelRowText: TextView

    /**
     * Typing the words in landscape: the keyboard leaves a strip about 140 dp high, which the title
     * row and the tabs filled, with the field scrolled out below them. While it's up only the field
     * shows, with a Make button beside it ([typingMake]), in a wide panel right above the keyboard;
     * [typingHides] steps aside. Upright there is room for everything, and nothing changes.
     */
    private var typing = false
    private lateinit var typingMake: TextView
    private lateinit var typingHides: List<View>
    private var keyboardUp = false

    // ---- The frame ----
    private var source: IntArray? = null
    private var sourceW = 0
    private var sourceH = 0
    private var showingBefore = false
    private val renderVersion = AtomicInteger()
    private val preview = HandlerThread("lookgen-preview").apply { start() }
    private val previewHandler = Handler(preview.looper)

    /** Download speed: the last reading (bytes, ms). */
    private var lastBytes = -1L
    private var lastAt = 0L
    private var speed = 0.0

    private val poll = object : Runnable {
        override fun run() {
            showModel()
            showWork()
            if (job != null || store.state() is ModelStore.State.Downloading) main.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ModelStore(this)
        requestedOrientation = intent.getIntExtra(LookEditorActivity.EXTRA_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            .takeIf { it != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } ?: ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        profile = (intent.getStringExtra(LookEditorActivity.EXTRA_PROFILE)
            ?: getSharedPreferences("authrec", MODE_PRIVATE).getString("profile", null))
            ?.let { runCatching { LogProfile.valueOf(it) }.getOrNull() } ?: LogProfile.APPLE_LOG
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
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        val samplePath = intent.getStringExtra(LookEditorActivity.EXTRA_SAMPLE)
        samplePath?.let { BitmapFactory.decodeFile(it) }?.let { setSample(it, intent.getIntExtra(LookEditorActivity.EXTRA_TURN, 0)) }
        if (source == null) say("No camera frame: the look shows once it's in use", stay = true)
        showModel()
        // The model is opened while the words are typed: most of its few seconds are gone by the
        // time Make is tapped.
        if (store.state() == ModelStore.State.Ready) preload()
    }

    override fun onResume() {
        super.onResume()
        main.post(poll)
        if (intent.getBooleanExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, false) && poseListener.canDetectOrientation()) poseListener.enable()
    }

    override fun onPause() {
        main.removeCallbacks(poll)
        poseListener.disable()
        super.onPause()
    }

    override fun onDestroy() {
        progress.cancel()
        jobId.incrementAndGet()
        work.post {
            llm?.close()
            llm = null
            progress.close()
        }
        worker.quitSafely()
        preview.quitSafely()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    /** Back closes the keyboard first, then the screen. */
    private fun back() = if (keyboardUp) hideKeyboard() else leave()

    /** While typing in landscape a tap beside the field and its button closes the keyboard, and does nothing else. */
    private var closingTap = false

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            closingTap = typing && listOf(words, typingMake).none { v ->
                val r = android.graphics.Rect()
                v.getGlobalVisibleRect(r) && r.apply { inset(-dp(8), -dp(8)) }.contains(e.x.toInt(), e.y.toInt())
            }
            if (closingTap) hideKeyboard()
        }
        return closingTap || super.dispatchTouchEvent(e)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        root.requestApplyInsets()  // a dialog's keyboard isn't this screen's: see the insets listener
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    // ---- Pose: the screen turns with the phone, as the camera's and the editor's do ----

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

    // ---- Screen ----

    private fun TextView.compact() = setPadding(dp(13), dp(8), dp(13), dp(8))

    private fun bar() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = ColorStateList.valueOf(Glass.ACCENT)
        progressBackgroundTintList = ColorStateList.valueOf(0x38FFFFFF)
        indeterminateTintList = ColorStateList.valueOf(Glass.ACCENT)
    }

    private fun buildUi() {
        // Behind everything the frame, blurred far and dark (as in the editor): something for the glass to sit on.
        ambient = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setRenderEffect(RenderEffect.createBlurEffect(dp(60).toFloat(), dp(60).toFloat(), Shader.TileMode.MIRROR))
            alpha = 0.45f
        }
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnTouchListener { _, e ->
                if (made == null) return@setOnTouchListener false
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
            // Another picture to see the look on than what the camera happened to face.
            addView(kit.button("Frame…") { askFrame() }.apply { compact() }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            })
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeHint() }
        }
        showHint()

        // Header: leave, the title, Edit…, Use (the main action, lit once there is a look).
        editButton = kit.button("Edit…") { openEditor() }.apply { compact() }
        useButton = kit.button("Use") { askUse() }.apply { compact() }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.button("✕") { leave() }.apply {
                compact()
                contentDescription = "Close"
            })
            addView(kit.label("Make a look", 15f).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(6), dp(6), dp(6))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(editButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(useButton)
        }

        pages = listOf(wordsPage(), picturePage())
        val (tabs, mark) = kit.track(listOf("Words", "Picture"), tabs = true) { showTab(it, animate = true) }
        markTab = mark
        // Both pages stay laid out, so the panel doesn't jump when the tab changes.
        val pager = FrameLayout(this).apply { pages.forEach { addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) } }

        // Under the pages, for both: what's being done, and what came out.
        workText = kit.label("", 13f).apply { setLineSpacing(0f, 1.1f) }
        workBar = bar()
        workBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(LinearLayout(this@LookGenActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(workText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                cancelButton = kit.button("Cancel") { cancelJob(); say("Stopped") }.apply { compact() }
                addView(cancelButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
            })
            addView(workBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(6)).apply { topMargin = dp(6) })
        }
        resultText = kit.label("", 13f, dim = true).apply { setLineSpacing(0f, 1.15f) }
        modelRowText = kit.label("", 13f)
        modelRow = kit.action("") { askModel() }.also {
            // (The action row's own label, replaced by one that changes with the model.)
            (it as LinearLayout).removeViewAt(0)
            it.addView(modelRowText, 0, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }

        val below = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(workBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
            addView(resultText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(modelRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pager, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(below, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        scroll = ScrollView(this).apply {
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
            isVerticalScrollBarEnabled = false
            addView(body, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val tabRow = FrameLayout(this).apply { addView(tabs, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)) }
        typingHides = listOf(pictureBox, header, tabRow, wordsMore, below)
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(dp(24).toFloat(), solid = true).apply { baseColor = 0x8C101418.toInt() }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(tabRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
        }

        frame = LinearLayout(this).apply {
            clipToPadding = false  // on the way into the typing layout: not cut where the keyboard is yet to be
            addView(pictureBox)
            addView(panel)
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(ambient, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(View(this@LookGenActivity).apply { setBackgroundColor(0x66000000) }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // Clear of the camera cut-out, and above the keyboard while the words are typed.
            setOnApplyWindowInsetsListener { _, insets ->
                val cut = insets.getInsets(WindowInsets.Type.displayCutout())
                // (Only this window's own keyboard: under a dialog that has one the screen stays as it is.)
                val ime = if (hasWindowFocus()) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
                keyboardUp = ime > 0
                setTyping(keyboardUp && words.hasFocus() && !upright())
                // (Typing: as much room on the side without the cut-out, so the panel is centred over the keyboard.)
                val side = maxOf(cut.left, cut.right)
                frame.setPadding(if (typing) side else cut.left, cut.top, if (typing) side else cut.right, maxOf(cut.bottom, ime))
                insets
            }
        }
        // Asks for nothing but the timing: with a callback the insets above come as the keyboard starts
        // to close, not once it has gone, so the screen comes back together with its slide.
        root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_STOP) {
            override fun onProgress(insets: WindowInsets, running: MutableList<WindowInsetsAnimation>) = insets
        })
        setContentView(root)
        showTab(0, animate = false)
        showResult()
    }

    private fun wordsPage() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Until the model is on the phone: what it is, and getting it.
        modelText = kit.label("", 13f, dim = true).apply { setLineSpacing(0f, 1.15f) }
        modelBar = bar().apply { visibility = View.GONE }
        modelActions = LinearLayout(this@LookGenActivity).apply { orientation = LinearLayout.VERTICAL }
        modelBox = LinearLayout(this@LookGenActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(modelText)
            addView(modelBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(6)).apply { topMargin = dp(8) })
            addView(modelActions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        addView(modelBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        words = EditText(this@LookGenActivity).apply {
            hint = "Describe it, e.g. grainy black and white, dreamy"
            textSize = 15f
            setTextColor(Glass.TEXT)
            setHintTextColor(Glass.TEXT_DIM)
            backgroundTintList = ColorStateList.valueOf(Glass.TEXT_DIM)
            // Wraps onto up to three lines, but Return makes the look instead of a new line.
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setHorizontallyScrolling(false)
            maxLines = 3
            filters = arrayOf(android.text.InputFilter.LengthFilter(200))
            // (No full-screen keyboard editor: in landscape it would cover everything.)
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_GO) { make(); true } else false
            }
        }
        typingMake = kit.button("Make the look") { make() }.apply {
            kit.setOn(this, true)
            visibility = View.GONE
        }
        addView(LinearLayout(this@LookGenActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(words, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(typingMake, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        ideasView = ideas()
        makeButton = kit.button("Make the look") { make() }.apply { kit.setOn(this, true) }
        wordsMore = LinearLayout(this@LookGenActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ideasView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(makeButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        addView(wordsMore, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** A few descriptions to start from: a tap puts one in the field. */
    private fun ideas() = kit.label("", 12f, dim = true).apply {
        val text = SpannableStringBuilder("Try: ")
        listOf("teal and orange blockbuster", "faded 70s film", "moody black and white", "warm golden hour").forEachIndexed { i, idea ->
            if (i > 0) text.append("  ·  ")
            val start = text.length
            text.append(idea)
            text.setSpan(object : ClickableSpan() {
                override fun onClick(v: View) {
                    words.setText(idea)
                    words.setSelection(idea.length)
                }
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = Glass.ACCENT
                    ds.isUnderlineText = false
                }
            }, start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        this.text = text
        movementMethod = LinkMovementMethod.getInstance()
        highlightColor = Color.TRANSPARENT
        setLineSpacing(0f, 1.25f)
    }

    private fun picturePage() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(kit.label("A photo's colours become a look: its tones, colour casts and saturation. " +
            "A small model in the app, nothing to download; quick.", 13f, dim = true).apply { setLineSpacing(0f, 1.15f) })
        addView(kit.action("Pick a picture") { pickPicture() }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    private fun upright() = windowManager.currentWindowMetrics.bounds.let { it.height() > it.width() }

    /** Into and out of the typing layout ([typing]), together with the keyboard's own slide. */
    private fun setTyping(on: Boolean) {
        if (on == typing) return
        typing = on
        TransitionManager.beginDelayedTransition(frame, TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(Fade(Fade.OUT).setDuration(90))
            addTransition(ChangeBounds().setDuration(220))
            addTransition(Fade(Fade.IN).setStartDelay(90).setDuration(160))
        })
        typingHides.forEach { it.visibility = if (on) View.GONE else View.VISIBLE }
        // (The other page keeps its room under this one otherwise.)
        pages[1].visibility = if (on) View.GONE else if (tab == 1) View.VISIBLE else View.INVISIBLE
        typingMake.visibility = if (on) View.VISIBLE else View.GONE
        if (on) scroll.scrollTo(0, 0)
        arrange()
    }

    /** Picture beside the panel in landscape, above it upright (as in the editor); see [typing]. */
    private fun arrange() {
        val size = windowManager.currentWindowMetrics.bounds
        val upright = upright()
        val m = dp(10)
        // (The gap under the tabs, which aren't there while typing.)
        scroll.layoutParams = (scroll.layoutParams as LinearLayout.LayoutParams).apply { topMargin = if (typing) 0 else dp(10) }
        if (typing) {
            frame.orientation = LinearLayout.HORIZONTAL
            frame.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            panel.layoutParams = LinearLayout.LayoutParams(minOf(size.width() - 2 * m, dp(720)), WRAP_CONTENT).apply { setMargins(m, dp(6), m, dp(6)) }
            frame.requestLayout()
            return
        }
        frame.orientation = if (upright) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (upright) {
            pictureBox.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { setMargins(m, m, m, 0) }
            panel.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.2f).apply { setMargins(m, m, m, m) }
        } else {
            val width = (size.width() * 0.42f).toInt().coerceIn(dp(330), dp(420))
            pictureBox.layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { setMargins(m, m, 0, m) }
            panel.layoutParams = LinearLayout.LayoutParams(width, MATCH_PARENT).apply { setMargins(m, m, m, m) }
        }
        frame.requestLayout()
    }

    private fun showTab(i: Int, animate: Boolean) {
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
        if (i != 0) hideKeyboard()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(words.windowToken, 0)
        words.clearFocus()
    }

    // ---- The line over the picture ----

    private var message: String? = null
    private val clearMessage = Runnable { message = null; showHint() }

    private fun say(text: String, stay: Boolean = false) {
        message = text
        main.removeCallbacks(clearMessage)
        if (!stay) main.postDelayed(clearMessage, 4500)
        showHint()
    }

    private fun showHint() {
        val text = when {
            showingBefore -> "Plain Rec.709, without the look"
            message != null -> message
            made != null -> "${made!!.name} · hold to compare"
            else -> "Your frame, plain Rec.709: the look shows here"
        }
        hint.text = text
        hint.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** The line sits in the picture's own corner, not the corner of the room left for it. */
    private fun placeHint() {
        if (sourceW == 0 || pictureBox.width == 0) return
        val scale = minOf(pictureBox.width / sourceW.toFloat(), pictureBox.height / sourceH.toFloat())
        hint.translationX = (pictureBox.width - sourceW * scale) / 2
        hint.translationY = -(pictureBox.height - sourceH * scale) / 2
    }

    // ---- The model: getting it ----

    /** Said before the download on phones with less than 8 GB: with the model at work the app takes 2.4 GB (Xiaomi 12, 8 GB: 2.3 stayed free). */
    private val tightMemory by lazy {
        val all = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem
        if (all >= 6.5e9) "" else " It takes about 2.5 GB of memory while it works, a lot for this phone's ${ceil(all / 1.074e9).toInt()}: it may be slow, or stop."
    }

    /** What [modelActions] holds now: rebuilt only when that changes ([showModel] runs five times a second). */
    private var actionsFor: String? = null

    private fun actions(key: String, vararg rows: View) {
        if (key == actionsFor) return
        actionsFor = key
        modelActions.removeAllViews()
        rows.forEach { modelActions.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    private fun showModel() {
        val i = store.info
        val s = store.state()
        val about = "Describing a look takes a model on the phone: ${i.name.substringBefore(" (")} by Google " +
            "(licence ${i.licence}), ${ModelStore.gb(i.size)}. Once it's here it works offline; nothing you type leaves the phone." + tightMemory
        modelBar.visibility = View.GONE
        if (s !is ModelStore.State.Downloading) lastBytes = -1L
        val copying = job == Job.CHECK || job == Job.IMPORT
        when {
            copying -> {
                modelText.text = if (job == Job.CHECK) "Checking the model file…" else "Copying the model file…"
                actions("none")
            }
            s == ModelStore.State.Absent -> {
                modelText.text = about
                actions("get",
                    kit.action("Download (${ModelStore.gb(i.size)})") { askDownload() },
                    kit.action("Import a file you already have") { pickModelFile() })
            }
            s is ModelStore.State.Downloading -> {
                val now = System.currentTimeMillis()
                if (lastBytes >= 0 && now > lastAt && s.done >= lastBytes) {
                    val instant = (s.done - lastBytes) * 1000.0 / (now - lastAt)
                    speed = if (speed <= 0) instant else speed * 0.8 + instant * 0.2
                }
                lastBytes = s.done
                lastAt = now
                val left = if (speed > 1e5 && s.done > 0) ((s.total - s.done) / speed).toInt() else -1
                modelText.text = "Downloading the model: ${ModelStore.gb(s.done)} of ${ModelStore.gb(s.total)}" + when {
                    s.reason.isNotEmpty() -> " (${s.reason})"
                    left >= 0 -> " · %.0f MB/s · %s left".format(speed / 1e6, duration(left))
                    else -> ""
                } + if (s.inApp) ". Keep AuthRec open; if it stops, it carries on from there when you come back here."
                    else ". It carries on if you leave this screen."
                modelBar.visibility = View.VISIBLE
                modelBar.isIndeterminate = s.done == 0L
                modelBar.progress = (s.done * 1000 / s.total.coerceAtLeast(1)).toInt()
                actions("downloading", LinearLayout(this).apply {
                    gravity = Gravity.END
                    addView(kit.button("Stop the download") { store.cancelDownload(); showModel() }.apply { compact() })
                })
            }
            s == ModelStore.State.Unchecked -> {
                modelText.text = "Checking the downloaded file…"
                actions("none")
                if (job == null || job == Job.PRELOAD) verify()
            }
            s == ModelStore.State.Ready -> actions("none")
            s is ModelStore.State.Failed -> {
                modelText.text = "The download didn't finish (${s.why}). " + about
                actions("failed",
                    kit.action("Try again") { askDownload() },
                    kit.action("Import a file you already have") { pickModelFile() })
            }
        }
        val ready = s == ModelStore.State.Ready
        modelBox.visibility = if (ready) View.GONE else View.VISIBLE
        words.visibility = if (ready) View.VISIBLE else View.GONE
        ideasView.visibility = words.visibility
        makeButton.visibility = words.visibility
        val busy = job != null && job != Job.PRELOAD
        listOf(makeButton, typingMake).forEach {
            it.isEnabled = !busy
            it.alpha = if (busy) 0.45f else 1f
        }
        cancelButton.visibility = if (job == Job.CHECK || job == Job.IMPORT) View.GONE else View.VISIBLE
        modelRowText.text = if (ready) "Look model · ${ModelStore.gb(store.file.length())} on the phone" else "About the look model"
    }

    private fun duration(s: Int) = if (s >= 90) "${(s + 30) / 60} min" else "$s s"

    private fun askDownload() {
        val i = store.info
        GlassDialog.message(this, kit, "Download the look model?",
            "${i.name.substringBefore(" (")} by Google, licence ${i.licence}: ${ModelStore.gb(i.size)} from Hugging Face " +
                "(${i.repo}). On mobile data that much counts against your plan.\n\nNow: straight away on any " +
                "network, while AuthRec is open (it carries on where it stopped). On Wi-Fi: waits for Wi-Fi and " +
                "goes on in the background with a notification. AuthRec checks the file when it's done.",
            listOf(
                GlassDialog.Action("Cancel"),
                GlassDialog.Action("On Wi-Fi") { store.download(wifiOnly = true); main.post(poll) },
                GlassDialog.Action("Now", main = true) { store.download(wifiOnly = false); main.post(poll) },
            ))
    }

    /** The model's details, and Delete. */
    private fun askModel() {
        val i = store.info
        val ready = store.state() == ModelStore.State.Ready
        val text = "${i.name}, from Hugging Face (${i.repo}). Made by Google; licence ${i.licence}. It runs on this " +
            "phone only: nothing you type leaves it.\n\n" +
            (if (ready) "On the phone: ${ModelStore.gb(store.file.length())}. Deleting it frees that; describing a look then needs it again."
            else "Not on the phone. The picture tab works without it.")
        GlassDialog.message(this, kit, "Look model", text,
            if (ready) listOf(
                GlassDialog.Action("Delete", danger = true) { deleteModel() },
                GlassDialog.Action("Done", main = true),
            ) else listOf(GlassDialog.Action("Done", main = true)))
    }

    private fun deleteModel() {
        cancelJob()
        actionsFor = null
        work.post {
            llm?.close()
            llm = null
            store.delete()
            main.post { showModel(); say("Look model deleted") }
        }
    }

    private fun verify() {
        if (job == Job.PRELOAD) cancelJob()
        val id = startJob(Job.CHECK)
        work.post {
            if (id != jobId.get()) return@post
            val ok = runCatching { store.verify { n -> workProgress = (n * 1000 / store.info.size).toInt() } }.getOrDefault(false)
            main.post {
                if (!finishJob(id)) return@post
                if (ok) {
                    say("Look model ready")
                    preload()
                } else problem("The model file didn't match its checksum and was removed: download it again.")
                showModel()
            }
        }
    }

    private fun pickModelFile() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, REQ_MODEL)
    }

    private fun importModel(uri: Uri) {
        if (job != null && job != Job.PRELOAD) return say("Wait for the work under way, or cancel it")
        if (job == Job.PRELOAD) cancelJob()
        val id = startJob(Job.IMPORT)
        work.post {
            // (The model is being replaced: close the open one.)
            llm?.close()
            llm = null
            val r = runCatching { store.import(uri) { n -> workProgress = (n * 1000 / store.info.size).toInt() } }
            main.post {
                if (!finishJob(id)) return@post
                r.exceptionOrNull()?.let { problem("Couldn't copy that file: ${it.message}") }
                showModel()  // Unchecked: the check starts
            }
        }
    }

    // ---- Work on the worker thread, with progress ----

    /** Determinate progress of the copy or the check (0..1000), set from the worker. */
    @Volatile private var workProgress = 0

    /** Returns the job's id, for [finishJob]. */
    private fun startJob(j: Job): Int {
        job = j
        jobStart = System.currentTimeMillis()
        workProgress = 0
        main.removeCallbacks(poll)
        main.post(poll)
        showWork()
        showModel()
        return jobId.get()
    }

    /** Ends job [id] on screen; false if it was cancelled meanwhile (its answer is dropped). */
    private fun finishJob(id: Int): Boolean {
        if (id != jobId.get()) return false
        job = null
        showWork()
        showModel()
        return true
    }

    /** The screen is free at once; the model stops within a second or two on the worker. */
    private fun cancelJob() {
        if (job == null) return
        jobId.incrementAndGet()
        queuedWords = null
        progress.cancel()
        job = null
        showWork()
        showModel()
    }

    /** Opens the model in the background (the first time also evaluates its instructions). */
    private fun preload() {
        if (job != null) return
        val id = startJob(Job.PRELOAD)
        work.post {
            if (id != jobId.get()) return@post
            val r = runCatching { ensureLoaded() }
            main.post {
                val words = queuedWords
                queuedWords = null
                if (!finishJob(id)) return@post
                r.exceptionOrNull()?.takeIf { it !is Llm.Cancelled }?.let { problem("Couldn't open the model: ${it.message}") }
                // Make was tapped while it opened.
                if (words != null && r.isSuccess) describe(words)
            }
        }
    }

    /** Worker thread. */
    private fun ensureLoaded(): Llm = llm ?: Llm.load(store.file, prompt, store.stateFile, progress).also {
        llm = it
        android.util.Log.i("lookgen", "loaded: ${it.stats()}")
    }

    private fun make() {
        val text = words.text.toString().trim()
        if (text.isEmpty()) {
            words.requestFocus()
            say("Describe the look first")
            return
        }
        hideKeyboard()
        when (job) {
            null -> describe(text)
            Job.PRELOAD -> {
                // Waits for the model to open; shown as part of the same job.
                queuedWords = text
                job = Job.WORDS
                showWork()
                showModel()
            }
            else -> Unit
        }
    }

    private fun describe(text: String) {
        val id = startJob(Job.WORDS)
        val take = 1 + (takes[text] ?: 0)
        work.post {
            if (id != jobId.get()) return@post
            val r = runCatching { ensureLoaded().describe(text, progress, take) }
            main.post {
                if (!finishJob(id)) return@post
                r.onSuccess {
                    takes[text] = take
                    android.util.Log.i("lookgen", "\"$text\" (take $take): ${it.stats} ${it.json}")
                    setMade(Made(freeName(nameFrom(text)), it.params, it))
                }.onFailure {
                    if (it !is Llm.Cancelled) problem("That didn't work: ${it.message}")
                }
            }
        }
    }

    /** The work line: the stage in words, the time so far, and a bar. */
    private fun showWork() {
        val j = job
        workBox.visibility = if (j == null || j == Job.PICTURE) View.GONE else View.VISIBLE
        if (j == null) return
        val secs = (System.currentTimeMillis() - jobStart) / 1000
        val p = progress.read()
        fun frac(d: Int, t: Int) = (d.toLong() * 1000 / t.coerceAtLeast(1)).toInt().coerceIn(0, 1000)
        var (text, value) = when (j) {
            Job.CHECK -> "Checking the model file" to workProgress
            Job.IMPORT -> "Copying the model file" to workProgress
            Job.PICTURE -> "Reading the picture" to -1
            Job.PRELOAD, Job.WORDS -> when (p.stage) {
                Llm.Progress.Stage.LOADING -> "Opening the model" to frac(p.done, p.total)
                Llm.Progress.Stage.READING_PROMPT -> "Reading its instructions (the first time only)" to frac(p.done, p.total)
                Llm.Progress.Stage.READING_WORDS -> "Reading your words" to frac(p.done, p.total)
                Llm.Progress.Stage.WRITING -> writing(progress.text())
                Llm.Progress.Stage.IDLE -> (if (j == Job.WORDS) "Starting" else "Model ready") to -1
            }
        }
        if (j == Job.PRELOAD) text = "Getting the model ready: $text"
        workText.text = "$text… ${secs} s"
        workBar.isIndeterminate = value < 0
        if (value >= 0) workBar.progress = value
    }

    /** From the answer so far: the setting being decided and how many of them are done. */
    private fun writing(partial: String): Pair<String, Int> {
        val keys = prompt.keys
        var last = -1
        var at = -1
        keys.forEachIndexed { i, k ->
            val pos = partial.lastIndexOf("\"$k\":")
            if (pos > at) { at = pos; last = i }
        }
        val what = when (keys.getOrNull(last)) {
            null, "mono" -> "colour or black and white"
            "temperature" -> "warmth"
            "shadowHue", "shadowTint" -> "the shadows' colour"
            "highlightHue", "highlightTint" -> "the highlights' colour"
            "mixer" -> "single colours"
            "texture", "clarity" -> "texture and clarity"
            "haze" -> "haze and glow"
            else -> keys[last]
        }
        return "Deciding $what" to ((last + 1).coerceAtLeast(0) * 1000 / keys.size)
    }

    // ---- From a picture ----

    private fun pickPicture() {
        // The system photo picker (no permission, the user's photos first) where there is one.
        val intent = if (android.os.Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
        else Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        runCatching { startActivityForResult(intent, REQ_PICTURE) }.onFailure { say("No picture picker on this phone") }
    }

    private fun fromPicture(uri: Uri) {
        if (job != null && job != Job.PRELOAD) return say("Wait for the look being made, or cancel it")
        // (Beside a model being opened: on its own thread, and that job stays on screen.)
        val id = if (job == null) startJob(Job.PICTURE) else -1
        // Its own thread: the model's worker may be busy opening the model.
        Thread {
            val r = runCatching {
                val t = System.nanoTime()
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    // ~256 px is plenty for a 64×64 thumbnail.
                    d.setTargetSampleSize(maxOf(1, minOf(info.size.width, info.size.height) / 256))
                }
                val p = refModel.predict(thumbnail(bmp))
                p to (System.nanoTime() - t) / 1e6
            }
            val name = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()?.substringBeforeLast('.')
                // (The photo picker's names are numbers: no name then.)
                ?.takeIf { n -> n.any { it.isLetter() } }
            main.post {
                if (id >= 0 && !finishJob(id)) return@post
                r.onSuccess { (p, ms) ->
                    android.util.Log.i("lookgen", "picture: %.0f ms".format(ms))
                    setMade(Made(freeName(if (name != null) "From ${name.take(30)}" else "From a picture"), p, null))
                }.onFailure { problem("Couldn't read that picture: ${it.message}") }
            }
        }.start()
    }

    // ---- The result ----

    private fun setMade(m: Made) {
        made = m
        message = null
        showResult()
        showHint()
        render()
    }

    /** A line saying what went wrong, where the result goes. */
    private fun problem(text: String) {
        resultText.text = text
        resultText.visibility = View.VISIBLE
    }

    private fun showResult() {
        val m = made
        resultText.visibility = if (m == null && resultText.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        useButton.isEnabled = m != null
        editButton.isEnabled = m != null
        useButton.alpha = if (m != null) 1f else 0.45f
        editButton.alpha = useButton.alpha
        kit.setOn(useButton, m != null)
        resultText.text = if (m == null) "" else buildString {
            append(describeLook(m.params))
            m.dials?.let { d ->
                val dials = listOf("Texture" to d.texture, "Clarity" to d.clarity, "Dehaze" to d.dehaze).filter { it.second != 0 }
                if (dials.isNotEmpty()) append("\nIt also suggests " + dials.joinToString(", ") { "${it.first} %+d".format(it.second) } +
                    " (not in the preview; Use keeps them in a profile with the look)")
                if (d.grain > 0) append(if (dials.isEmpty()) "\nIt also suggests grain ${d.grain} (not in the app yet)" else "; grain ${d.grain} isn't in the app yet")
                append(".")
            }
            append("\n\nUse puts it in your looks; Edit… opens the editor on it first.")
        }
    }

    /** The look in a line, for the user (the settings that differ from neutral). */
    private fun describeLook(p: LookParams): String {
        val parts = mutableListOf<String>()
        fun signed(name: String, v: Float, scale: Float = 100f) { if (abs(v) >= 0.03f) parts += "$name %+.0f".format(v * scale) }
        if (p.mono) parts += "black and white"
        if (abs(p.exposure) >= 0.05f) parts += "exposure %+.1f".format(p.exposure)
        signed("contrast", p.contrast)
        signed("highlights", p.highlights)
        signed("shadows", p.shadows)
        if (p.fade >= 0.03f) parts += "fade %.0f %%".format(p.fade * 100)
        if (!p.mono) {
            signed("warmth", p.temperature)
            signed("tint", p.tint)
            if (abs(p.saturation - 1f) >= 0.03f) parts += "saturation %.0f %%".format(p.saturation * 100)
            signed("vibrance", p.vibrance)
            if (p.shadowTint >= 0.03f) parts += "shadows tinted ${hueName(p.shadowHue)}"
            if (p.highlightTint >= 0.03f) parts += "highlights tinted ${hueName(p.highlightHue)}"
            if (p.hasMix) parts += "single colours shifted"
        }
        return if (parts.isEmpty()) "Hardly any change from plain Rec.709" else parts.joinToString(", ").replaceFirstChar { it.uppercase() }
    }

    private fun hueName(h: Float) = when (((h % 360f) + 360f) % 360f) {
        in 15f..45f -> "orange"
        in 45f..70f -> "yellow"
        in 70f..160f -> "green"
        in 160f..200f -> "teal"
        in 200f..250f -> "blue"
        in 250f..290f -> "purple"
        in 290f..340f -> "magenta"
        else -> "red"
    }

    /** A name from the words: the first few, capitalised (the user can change it at Use). */
    private fun nameFrom(text: String): String {
        val clean = text.replace(Regex("\\s+"), " ").trim().trimEnd('.', '!', ',')
        val cut = if (clean.length <= 32) clean else clean.take(32).substringBeforeLast(' ')
        return cut.replaceFirstChar { it.uppercase() }.ifEmpty { "My look" }
    }

    private fun lutDir() = File(getExternalFilesDir(null), "luts").apply { mkdirs() }

    /** [base], or "[base] 2", "… 3": the first name no look in the list has yet. */
    private fun freeName(base: String): String {
        fun taken(n: String) = File(lutDir(), Look.safeName(n) + Look.SUFFIX).exists()
        if (!taken(base)) return base
        return (2..99).map { "$base $it" }.firstOrNull { !taken(it) } ?: base
    }

    /** Name it, then save it among the user's looks and go back to the camera, which selects it. */
    private fun askUse() {
        val m = made ?: return
        val input = EditText(this).apply {
            setText(m.name)
            setSelectAllOnFocus(true)
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(40))
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(Glass.TEXT)
            setHintTextColor(Glass.TEXT_DIM)
            hint = "Name"
            backgroundTintList = ColorStateList.valueOf(Glass.TEXT_DIM)
        }
        val note = kit.label(if (dialsOf(m) != null)
            "It goes into your looks, and a profile of the same name keeps it with its Texture, Clarity and Dehaze; " +
                "the profile is chosen at once. Hold either in the list to delete it."
            else "It goes into your looks and is chosen at once. Hold it in the list to delete it.", 13f, dim = true)
            .apply { setLineSpacing(0f, 1.15f) }
        val buttonsWhileTyping = FrameLayout(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(4))
            addView(kit.label("Use this look", 18f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
            addView(LinearLayout(this@LookGenActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(buttonsWhileTyping, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(note, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        GlassDialog.show(this, kit, content, listOf(
            GlassDialog.Action("Cancel"),
            GlassDialog.Action("Use", main = true) { confirmAndSave(input.text.toString().trim().ifEmpty { m.name }) },
        ), typing = GlassDialog.Typing(buttonsWhileTyping, listOf(note)))
    }

    private fun confirmAndSave(name: String) {
        val target = File(lutDir(), Look.safeName(name) + Look.SUFFIX)
        if (target.exists()) {
            GlassDialog.message(this, kit, "Replace \"$name\"?", "A look of that name is in your list already.", listOf(
                GlassDialog.Action("Cancel") { askUse() },
                GlassDialog.Action("Replace", main = true, danger = true) { save(name) },
            ))
        } else save(name)
    }

    private fun save(name: String) {
        val m = made ?: return
        val file = runCatching { Look(name, m.params).save(lutDir()) }.getOrElse {
            say("Couldn't save: ${it.message}")
            return
        }
        made = null
        val dials = dialsOf(m)
        val message = if (dials != null) "\"$name\" is in your looks, with a profile of that name for its Texture, Clarity and Dehaze"
            else "\"$name\" is in your looks"
        setResult(RESULT_OK, Intent().putExtra(LookEditorActivity.EXTRA_LOOK, file.absolutePath)
            .putExtra(LookEditorActivity.EXTRA_MESSAGE, message)
            .apply { dials?.let { putExtra(EXTRA_DIALS, it) } })
        if (callingActivity == null) android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        finish()
    }

    /** The suggested Texture, Clarity, Dehaze for [EXTRA_DIALS]; null when all are 0 (or none came with the look). */
    private fun dialsOf(m: Made?): IntArray? {
        val d = m?.dials ?: return null
        return intArrayOf(d.texture, d.clarity, d.dehaze).takeIf { a -> a.any { it != 0 } }
    }

    /** The made look into the editor; what is saved there comes back to the camera through here. */
    private fun openEditor() {
        val m = made ?: return
        val f = runCatching { Look(m.name, m.params).save(File(cacheDir, "lookgen").apply { mkdirs() }) }.getOrElse {
            say("Couldn't open the editor: ${it.message}")
            return
        }
        val intent = Intent(this, LookEditorActivity::class.java)
            .putExtra(LookEditorActivity.EXTRA_LOOK, f.absolutePath)
            .putExtra(LookEditorActivity.EXTRA_PROFILE, profile.name)
            .putExtra(LookEditorActivity.EXTRA_REFERENCE, reference?.asset)
            // The suggested Texture, Clarity and Dehaze: the editor shows them and can change them.
            .putExtra(LookEditorActivity.EXTRA_DIALS, dialsOf(m) ?: intArrayOf(0, 0, 0))
            .putExtra(LookEditorActivity.EXTRA_TURN, intent.getIntExtra(LookEditorActivity.EXTRA_TURN, 0))
            .putExtra(LookEditorActivity.EXTRA_ORIENTATION, requestedOrientation)
            .putExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, intent.getBooleanExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, false))
        this.intent.getStringExtra(LookEditorActivity.EXTRA_SAMPLE)?.let { intent.putExtra(LookEditorActivity.EXTRA_SAMPLE, it) }
        startActivityForResult(intent, REQ_EDIT)
    }

    private fun leave() {
        if (made == null) {
            cancelJob()
            return finish()
        }
        GlassDialog.message(this, kit, "Leave without using it?", "The look you made isn't saved yet.", listOf(
            GlassDialog.Action("Leave", danger = true) { cancelJob(); finish() },
            GlassDialog.Action("Use it…", main = true) { askUse() },
        ))
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_MODEL -> data.data?.let { importModel(it) }
            REQ_PICTURE -> data.data?.let { fromPicture(it) }
            // Saved in the editor: that look goes back to the camera.
            REQ_EDIT -> {
                // The dials come back from the editor as it left them (the old editor: the suggested ones).
                if (!data.hasExtra(EXTRA_DIALS)) dialsOf(made)?.let { data.putExtra(EXTRA_DIALS, it) }
                made = null
                setResult(RESULT_OK, data)
                finish()
            }
        }
    }

    // ---- Preview ----

    /** The reference scene standing in for the camera's frame, if one was picked (the editor's own choice). */
    private var reference: com.authrec.ReferenceFrames.Frame? = null

    private fun askFrame() {
        var dialog: android.app.Dialog? = null
        val cameraPath = intent.getStringExtra(LookEditorActivity.EXTRA_SAMPLE)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(4))
            addView(kit.label("Preview frame", 18f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
            addView(kit.label("What the look is shown on: the camera's last frame, or one of these scenes (a dark room is no place to judge a look).", 13f, dim = true).apply {
                setLineSpacing(0f, 1.15f)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(com.authrec.ReferenceFrames.strip(this@LookGenActivity, kit, camera = cameraPath != null, chosen = reference) { picked ->
                dialog?.dismiss()
                if (picked == null) {
                    BitmapFactory.decodeFile(cameraPath)?.let {
                        reference = null
                        setSample(it, intent.getIntExtra(LookEditorActivity.EXTRA_TURN, 0))
                        say("The camera's frame")
                    }
                } else runCatching { com.authrec.ReferenceFrames.load(this@LookGenActivity, picked, profile) }.onSuccess {
                    reference = picked
                    setSample(it, 0)
                    say("${picked.label}: a reference scene")
                }.onFailure { say("Couldn't read that scene") }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        }
        dialog = com.authrec.ui.GlassDialog.show(this, kit, content, listOf(com.authrec.ui.GlassDialog.Action("Done", main = true)))
    }

    private fun setSample(bmp: Bitmap, turn: Int) {
        val scaled = workingSize(bmp)
        val upright = if (turn % 360 != 0) Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, Matrix().apply { postRotate(turn.toFloat()) }, true) else scaled
        sourceW = upright.width
        sourceH = upright.height
        source = IntArray(sourceW * sourceH).also { upright.getPixels(it, 0, sourceW, 0, 0, sourceW, sourceH) }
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

    /** The frame through the made look (plain Rec.709 before there is one, or while held). */
    private fun render() {
        val src = source ?: return
        val version = renderVersion.incrementAndGet()
        val p = made?.params?.takeIf { !showingBefore } ?: Looks.REC709.params
        val prof = profile
        val w = sourceW
        val h = sourceH
        previewHandler.post {
            if (version != renderVersion.get()) return@post
            val dst = IntArray(src.size)
            Looks.bake("preview", p, prof, size = 25).applyTo(src, dst)
            val out = Bitmap.createBitmap(dst, w, h, Bitmap.Config.ARGB_8888)
            main.post {
                if (version != renderVersion.get() || isDestroyed) return@post
                image.setImageBitmap(out)
                ambient.setImageBitmap(out)
            }
        }
    }

    companion object {
        private const val REQ_MODEL = 1
        private const val REQ_PICTURE = 2
        private const val REQ_EDIT = 3
        /**
         * Result extra: the Texture, Clarity and Dehaze the model suggested (an IntArray of three),
         * when any isn't 0. A look is colour only and these are camera settings, so the camera
         * saves them with the look as a profile of the same name and picks that (owner, 2026-12-21).
         */
        const val EXTRA_DIALS = "dials"

        /** 64×64 sRGB 0..1 by area averaging (learn_ref resizes with antialiased bilinear: close, not identical). */
        fun thumbnail(src: Bitmap): FloatArray {
            val w = src.width; val h = src.height
            val px = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
            val n = RefModel.SIZE
            val sum = DoubleArray(n * n * 3); val cnt = IntArray(n * n)
            for (y in 0 until h) {
                val ty = y * n / h
                for (x in 0 until w) {
                    val c = px[y * w + x]
                    val t = ty * n + x * n / w
                    sum[3 * t] += (c shr 16 and 255) / 255.0
                    sum[3 * t + 1] += (c shr 8 and 255) / 255.0
                    sum[3 * t + 2] += (c and 255) / 255.0
                    cnt[t]++
                }
            }
            return FloatArray(n * n * 3) { (sum[it] / maxOf(1, cnt[it / 3])).toFloat() }
        }
    }
}
