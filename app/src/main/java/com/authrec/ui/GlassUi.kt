package com.authrec.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.authrec.CameraActivity
import com.authrec.ExposureSlider
import com.authrec.camera.AeMode
import com.authrec.camera.AfMode
import com.authrec.color.LogProfile
import com.authrec.gl.GlassRect
import com.authrec.record.VideoCodec
import kotlin.math.abs
import kotlin.math.roundToInt

/** The settings sheet's side padding (dp). */
private const val SHEET_PAD_DP = 18

/**
 * How long the zoom ruler stays after the finger lifts, before it fades out: long enough to move
 * the thumb from the lens track over to it (owner, 2026-12-22: "it doesnt instantly go away"). A
 * touch anywhere else sends it off at once.
 */
private const val RULER_HOLD_MS = 1500L

/**
 * How long a zoom drag keeps the lens from changing as the ruler comes: time for the camera to
 * draw a few frames without the glass of the control the ruler lies over (see [GlassUi.setRulerShown]).
 */
private const val RULER_GLASS_MS = 250L

/**
 * The settings sheet with tabs and one track per row (the default), or the flat list of capsules
 * it replaced, to compare: adb `--ei settingssheet 0|1`. Read when the layout is built.
 */
internal var tabbedSettings = true

/**
 * adb `--es fakelenses "0.6x,1x,2.6x"`: the lens control drawn for these back lenses instead of the
 * phone's (a tap only moves the pill), to look at one, three or four lenses on any device.
 */
internal var fakeLensLabels: List<String>? = null

/** The tab the settings sheet was left on; it reopens there until the app's process ends. */
private var lastSettingsTab = 0

/**
 * The Glass layout. Controls live in the black margins beside the 4:3 image where they can:
 * on the right the lenses, the big record button and the EV slider (where the right thumb rests
 * while filming); on the left mode, look, eDR, adjustments and settings. Pro adds a bar along
 * the bottom of the image with the exposure, ISO, shutter, white balance, focus and frame rate;
 * ISO and shutter open a dial to drag through the stops. Photo (under Simple / Pro) has Pro's
 * controls without the video-only ones and makes the record button a shutter. Rarely changed
 * options (codec, bitrate,
 * profile, clean-up, layout, lens tools) sit in the settings sheet.
 */
internal class GlassUi(private val a: CameraActivity) : CameraUi {

    private val kit = a.kit
    private val dm = a.resources.displayMetrics
    private val screenW = maxOf(dm.widthPixels, dm.heightPixels)
    private val screenH = minOf(dm.widthPixels, dm.heightPixels)
    /** Width of each black margin beside the 4:3 image (the preview letterboxes to it). */
    private val side = ((screenW - screenH * 4f / 3f) / 2f).roundToInt().coerceAtLeast(0)
    private val imageW = screenW - 2 * side
    /** Right margin: the EV slider against the image, then a column with lenses / record / flip. */
    private val sliderW = a.dp(64)
    private val rightColumnW = (side - sliderW).coerceAtLeast(a.dp(96))
    /** Left margin: the column of chips (look, eDR, EVO, Adjust). */
    private val leftW = side.coerceAtLeast(a.dp(150))
    // The Adjust panel sits between the left column's chips and the EV slider: centred on the
    // screen at its old size it reached over both (the look chip, the slider's "+0.0": QA, 2026-11-13).
    private val adjustGapLeft = a.dp(20) + leftW - a.dp(44) + a.dp(8)
    private val adjustGapRight = rightColumnW + sliderW + a.dp(6)
    /**
     * It is centred on the screen, so on the image: as much room either side as the tighter side
     * leaves (the slider's). In the middle of the gap instead it sat 11 dp left of the image's
     * middle and 16 dp out over the left margin (owner, X14, 2026-12-19: "isn't centred on the x
     * axis"). Only a screen where even its smallest size wouldn't fit that way keeps the gap's middle.
     */
    private val adjustCentred = screenW - 2 * maxOf(adjustGapLeft, adjustGapRight) >= a.dp(150 + 280 + 46)
    private val adjustLeft = if (adjustCentred) maxOf(adjustGapLeft, adjustGapRight) else adjustGapLeft
    private val adjustRight = if (adjustCentred) maxOf(adjustGapLeft, adjustGapRight) else adjustGapRight
    /** Room inside it: less its padding (16 dp a side) and the gap between curve and sliders (14 dp). */
    private val adjustInner = screenW - adjustLeft - adjustRight - a.dp(46)
    private val adjustCurveW = (adjustInner * 0.38f).toInt().coerceIn(a.dp(150), a.dp(210))
    private val adjustSlidersW = (adjustInner - adjustCurveW).coerceIn(a.dp(280), a.dp(336))
    // Upright the screen's width is the limit, not the slider: the widths the whole gap gave, as before.
    private val adjustGapInner = screenW - adjustGapLeft - adjustGapRight - a.dp(46)
    private val adjustUprightCurveW = (adjustGapInner * 0.38f).toInt().coerceIn(a.dp(150), a.dp(210))
    private val adjustUprightSlidersW = (adjustGapInner - adjustUprightCurveW).coerceIn(a.dp(280), a.dp(336))
    /** Width of a slider's label: the longest, "LUT strength 100%", is 105 dp. */
    private val sliderLabelW = a.dp(112)
    private val recSize = a.dp(78)
    /**
     * The record button's centre is the screen's middle, level with the EV slider's knob at 0
     * beside it (it sat 24 dp lower, for the thumb, and looked misaligned: owner, 2026-12-19).
     */
    private val recTop = screenH / 2 - recSize / 2
    private val lensTop = a.dp(14)
    /** Width of the ISO / shutter dials (declared before the panels that use it). */
    private val dialWidth = minOf(a.dp(520), imageW - a.dp(60))
    /** Views sized to [dialWidth]: narrower when the phone is held upright. */
    private val dialViews = mutableListOf<View>()

    // ---- Right: lenses, record, flip ----
    private val recordButton = RecordButton(a) { a.toggleRecording() }
    private val lensColumn = SelectionLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        // In landscape it's at the screen's edge: a drag towards the picture is a zoom there, not Back.
        addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t)) }
    }
    private val flipButton = roundChip("") { flipCamera() }.apply {
        foreground = FlipIcon(this, a.dp(2).toFloat())
        contentDescription = "Front / back camera"
    }
    /** Pause / resume, in the flip button's place while a clip records (flip can't be used then). */
    private val pauseButton = roundChip("") { a.togglePause() }.apply {
        foreground = PauseIcon(this, a.dp(2).toFloat()) { a.paused }
        contentDescription = "Pause recording"
    }
    /** A still from the recording, above Pause while a clip records. */
    private val snapButton = roundChip("") { a.takeSnap() }.apply {
        foreground = SnapIcon(this, a.dp(2).toFloat())
        contentDescription = "Photo from the recording"
    }
    /** Selfie-style mirror, next to the flip button while the front camera is on. */
    private val mirrorButton = roundChip("") { a.setMirrorFront(!a.mirrorFront) }.apply {
        foreground = MirrorIcon(this, a.dp(2).toFloat())
        contentDescription = "Mirror front camera"
    }
    /** Torch, in the mirror button's place on back lenses with a flash unit. */
    private val torchButton = roundChip("") { a.setTorch(!a.capture.torch) }.apply {
        foreground = TorchIcon(this, a.dp(2).toFloat()) { a.capture.torch }
        contentDescription = "Torch"
    }
    /**
     * The gallery, above flip: between clips in the place Snap has during one (never both), so it
     * stays clear of the lens track and the zoom ruler above the record button and of flip / pause.
     * Its face is the newest clip or photo; it opens on that one's tab.
     */
    private val galleryThumb = GalleryThumb(a.dp(3.5f).toFloat(), a.dp(2).toFloat())
    private var galleryPictures = false
    private val galleryWatcher = com.authrec.GalleryMedia.Watcher(a, a.dp(46)) { latest, thumb ->
        galleryPictures = latest?.video == false
        galleryThumb.set(thumb, animate = true)
    }
    private val galleryButton = roundChip("") { a.openGallery(pictures = galleryPictures) }.apply {
        foreground = galleryThumb
        contentDescription = "Gallery"
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = galleryWatcher.start()
            override fun onViewDetachedFromWindow(v: View) = galleryWatcher.stop()
        })
    }
    private var lensKeys = emptyList<String>()
    /** Which lens of the list each chip stands for, in the chips' order ([rebuildLenses]). */
    private var chipOrder = emptyList<Int>()
    /** Which of [fakeLensLabels] is "in use" (their chips are keyed -1, -2, …). */
    private var fakeLens = -2
    /** The digital zoom a drag sets on [fakeLensLabels]' lens in use (nothing behind it: for the ruler and the chip's label). */
    private var fakeZoom = 1f
    private val lensChips = mutableMapOf<Int, TextView>()
    /** Beside the lens track while a drag along it zooms, and a drag on itself; [rulerShown] is how far it has faded in. */
    private val zoomRuler = ZoomRuler(a).apply {
        visibility = View.GONE
        onTurn = { zoomBy(Math.pow(2.0, it.toDouble()).toFloat()) }
        onHeld = { held -> if (held) fadeRuler(true) else postDelayed(hideRuler, RULER_HOLD_MS) }
        onTap = { fadeRuler(false, 120) }
    }
    private var rulerShown = 0f
    /** The ruler is coming or up (not fading out): the control it lies over stays out meanwhile. */
    private var rulerUp = false
    private var rulerFade: ValueAnimator? = null
    private val hideRuler = Runnable { fadeRuler(false) }
    /** The back lenses' factors and names, the ruler's marks ([rebuildLenses]). */
    private var rulerMarks: List<Pair<Float, String>> = emptyList()
    /** Back lens to return to from the front camera. */
    private var lastBack: String? = null

    // ---- Left: mode, look, eDR, adjust, settings ----
    // Simple | Pro, and Photo under them (owner: "under Pro/Simple … just 'Photo'"): one pill
    // slides between all three; a third button in the row would reach into the image.
    private val modeButtons = listOf("Simple", "Pro", "Photo").mapIndexed { i, label ->
        kit.button(label) { a.setModeIndex(i) }.apply {
            setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7))
            textSize = 12f
        }
    }
    private val modeBox = SelectionLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        // Wrapped explicitly: a vertical LinearLayout's default (match_parent) squeezed the row to
        // Photo's width ("Sim", no Pro).
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(modeButtons[0], LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(6) })
            addView(modeButtons[1])
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(modeButtons[2], LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = a.dp(6) })
    }
    // The look's name alone, one line like its neighbours.
    private val lookChip = kit.button("") { toggleLooks() }.apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        // Its width is known once laid out (and changes with the phone's pose): fit the name again.
        addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ -> if (r - l != oldR - oldL) post { setLookCaption() } }
    }
    /** How far the look's name is shrunk to fit its chip. */
    private var lookFit = 1f
    private val edrChip = kit.button("eDR") { a.setEdr(!a.edrOn) }.apply {
        setOnLongClickListener { if (!a.simple) toggle(adjustPanel); true }
    }
    /** EVO, with eDR (owner: "where eDR is"): lit while on, showing its shift while it acts. */
    private val evoChip = kit.button("EVO") { a.setEvo(!a.evoOn) }
    private val adjustChip = kit.button("Adjust") { toggle(adjustPanel) }.apply {
        // A long look name is set smaller: its chip stays as high as this one all the same.
        addOnLayoutChangeListener { _, _, t, _, b, _, _, _, _ -> if (b > t && lookChip.minHeight != b - t) post { lookChip.minHeight = b - t } }
    }
    private val resChip = kit.button("") { a.setSuperpixel(!a.superpixel) }
    private val settingsChip = kit.button("⚙  Settings") { toggle(settingsSheet) }

    // ---- Top: REC timer, hint ----
    private val recDot = View(a).apply { background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(Glass.REC) } }
    private val recTime = kit.label("00:00", 15f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.BOLD) }
    private val recPill = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GlassDrawable(a.dp(16).toFloat(), solid = true)
        setPadding(a.dp(12), a.dp(6), a.dp(14), a.dp(6))
        addView(recDot, LinearLayout.LayoutParams(a.dp(10), a.dp(10)).apply { marginEnd = a.dp(8) })
        addView(recTime)
        visibility = View.GONE
    }
    private var recPulse: Pulse? = null
    private val hintText = kit.label(size = 13f).apply { maxWidth = a.dp(420) }
    private val hintAction = kit.button("") { }
    /**
     * The hint's ✕: the round button as it was, inside a 48 dp square that takes the touch
     * (owner, 2026-12-21: "very difficult to close (x) when vertical mode"; the button alone is
     * 40 × 36 dp, and upright there was no room left for it at all, see [arrangeHint]).
     */
    private val hintCloseBox = FrameLayout(a).apply {
        contentDescription = "Close"
        setOnClickListener { closeHint() }
        val cross = kit.button("✕") { }.apply {
            isClickable = false
            isFocusable = false
            isDuplicateParentStateEnabled = true
            // Its own press animation would see the finger come down and never go up (the box
            // takes the touch), and leave it shrunk: the box animates it instead.
            setOnTouchListener(null)
        }
        addView(cross, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> cross.animate().scaleX(0.94f).scaleY(0.94f).setDuration(70).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    cross.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
    }
    private val hintRow = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val hint = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        background = GlassDrawable(a.dp(20).toFloat(), solid = true)
        setPadding(a.dp(16), a.dp(4), a.dp(4), a.dp(4))
        addView(hintRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        visibility = View.GONE
    }
    private var hintClose: (() -> Unit)? = null

    /** The hint's top from the layout's top with nothing in its way, and where it is now. */
    private var hintBase = 0
    private var hintTop = 0
    private var hintFollowsInfo = false

    /**
     * The hint goes under the info text, whatever its length: upright on the X14 that text is
     * four lines, and the banner's first line was drawn over its last (in landscape it touched
     * the third). While a hint shows it only moves down, so a line of the info text that comes
     * and goes doesn't make the banner jump; [fresh] places it anew (a new hint, a new pose).
     */
    private fun settleHint(fresh: Boolean) {
        val info = a.info
        val under = if (info.visibility == View.VISIBLE && info.height > 0 && info.text.isNotEmpty()) info.bottom + a.dp(8) else 0
        val top = maxOf(hintBase, under, if (fresh) 0 else hintTop)
        hintTop = top
        val lp = hint.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.topMargin != top) {
            lp.topMargin = top
            hint.layoutParams = lp
        }
    }

    /**
     * The hint banner for the pose, [top] from the layout's top. Landscape: one row, text, action,
     * ✕, centred. Upright that row is wider than the screen (the ✕, last in it, was left no
     * width), so the text and the ✕ share the row, the action goes under them, and the banner
     * ends before the EV slider's capsule.
     */
    private fun arrangeHint(top: Int, uprightWidth: Int = 0) {
        hintBase = top
        hintTop = top
        // Under the info text again once the new pose is laid out.
        hint.post { settleHint(fresh = true) }
        val stacked = uprightWidth > 0
        (hintAction.parent as? android.view.ViewGroup)?.removeView(hintAction)
        hintRow.removeAllViews()
        val box = a.dp(48)
        if (stacked) {
            hintText.maxWidth = Int.MAX_VALUE
            hintRow.addView(hintText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            hintRow.addView(hintCloseBox, LinearLayout.LayoutParams(box, box))
            hint.addView(hintAction, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.END
                marginEnd = a.dp(10)
                bottomMargin = a.dp(6)
            })
            place(hint, uprightWidth, WRAP_CONTENT, Gravity.TOP or Gravity.START, left = a.dp(12), top = top)
        } else {
            hintText.maxWidth = a.dp(420)
            hintRow.addView(hintText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            hintRow.addView(hintAction, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = a.dp(12) })
            hintRow.addView(hintCloseBox, LinearLayout.LayoutParams(box, box))
            place(hint, WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = top)
        }
    }

    // ---- Bottom (Pro): exposure bar and its panels ----
    private val aeChip = captionChip("EXPOSURE") { toggle(aePanel) }
    private val isoChip = captionChip("ISO") { toggle(isoPanel) }
    private val shutterChip = captionChip("SHUTTER") { toggle(shutterPanel) }
    private val wbChip = captionChip("WB") { toggle(wbPanel) }
    private val focusChip = captionChip("FOCUS") {
        a.cycleAf()
        // The focus bar opens where the panels do: it has the place to itself.
        if (a.manualFocus) dismissPanels()
    }
    private val fpsChip = captionChip("FPS") { toggle(fpsPanel) }
    /** Exposure, white balance and focus back to automatic (dimmed while they are). */
    private val resetChip = captionChip("RESET") {
        listOf(aePanel, isoPanel, shutterPanel, wbPanel).forEach { it.visibility = View.GONE }
        a.resetCapture()
    }
    private val proBar = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        listOf(aeChip, isoChip, shutterChip, wbChip, focusChip, fpsChip, resetChip).forEach {
            addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = a.dp(4); marginEnd = a.dp(4) })
        }
    }

    private val aeModes = listOf(AeMode.AUTO, AeMode.PRIORITY, AeMode.LOCKED, AeMode.MANUAL)
    private val aeRow = kit.track(listOf("Auto", "Priority", "Locked", "Manual")) { a.setAe(aeModes[it]) }
    // One panel (owner, 2026-12-21: "Priority exposure menu is a mess, button galore. Plausible to
    // make it smoothly (Exposure element) expant northwards … revealing the options if person
    // wants them"): Priority's limits open inside it, over the mode row, which stays where it is.
    private val limitsButton = kit.button("") { a.togglePriorityPanel() }.apply {
        textSize = 12f
        setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6))
    }
    private val shutterRange = kit.label("", 13f)
    private val isoRange = kit.label("", 13f)
    private var limitShutters = emptyList<Long>()
    private var limitIsos = emptyList<Int>()
    private val shutterBar: RangeBar = RangeBar(a) { lo, hi ->
        a.setShutterLimits(limitShutters[lo], limitShutters[hi])
        showLimitValues()
    }
    private val isoBar: RangeBar = RangeBar(a) { lo, hi ->
        a.setIsoLimits(limitIsos[lo], limitIsos[hi])
        showLimitValues()
    }
    private val preferRow = kit.track(listOf("Low ISO", "Fast shutter")) { a.setPreferLowIso(it == 0); showLimitValues() }
    private val limitsBox = Reveal(a, LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, a.dp(8))
        fun heading(name: String, value: TextView) = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.label(name, 12f, dim = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(value)
        }
        addView(heading("Shutter", shutterRange), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(shutterBar, LinearLayout.LayoutParams(MATCH_PARENT, a.dp(40)))
        addView(heading("ISO", isoRange), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(isoBar, LinearLayout.LayoutParams(MATCH_PARENT, a.dp(40)))
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.label("When it gets darker, keep", 12f, dim = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(preferRow.first)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = a.dp(2) })
    })

    private fun showLimitValues() {
        val (shutter, iso) = a.limitsText()
        shutterRange.text = shutter
        isoRange.text = iso
        preferRow.second(if (a.limitPreferLowIso) 0 else 1)
        limitsButton.text = "Limits  $shutter  ·  ISO $iso  " + if (limitsBox.open) "▾" else "▴"
    }

    /** The bars at the limits in use (the stops depend on the frame rate and the lens). */
    private fun syncLimits() {
        if (!shutterBar.dragging) {
            limitShutters = a.limitShutterStops()
            val (fast, slow) = a.limitShutter
            fun at(ns: Long) = limitShutters.indices.minByOrNull { kotlin.math.abs(kotlin.math.ln(limitShutters[it].toDouble() / ns)) } ?: 0
            shutterBar.set(limitShutters.size, at(fast), at(slow))
            shutterBar.isEnabled = limitShutters.size > 1
        }
        if (!isoBar.dragging) {
            limitIsos = a.isoStops()
            val (min, max) = a.limitIso
            fun at(iso: Int) = limitIsos.indices.minByOrNull { kotlin.math.abs(limitIsos[it] - iso) } ?: 0
            isoBar.set(limitIsos.size, at(min), at(max))
            isoBar.isEnabled = limitIsos.size > 1
        }
        showLimitValues()
    }

    // The modes' explanation folds away while the limits are open: with both, the panel reached
    // up into the info lines in landscape.
    private val aeNote = Reveal(a, kit.label("Auto and Locked follow the phone's metering; Priority keeps shutter and ISO inside your limits; " +
        "Manual is yours (drag ISO or shutter).", 11f, dim = true).apply { maxWidth = a.dp(460) })

    private val aePanel = panel(
        LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title("Exposure").apply { setPadding(0, 0, 0, 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(limitsButton)
            minimumHeight = a.dp(34)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        },
        limitsBox.apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT) },
        aeRow.first,
        aeNote,
    )

    private var isoValues = emptyList<Int>()
    private val isoDial = ValueDial(a) { i -> isoValues.getOrNull(i)?.let { a.setManualIso(it) } }
    private val isoAuto = kit.button("Auto") { a.setAe(AeMode.AUTO) }
    private val isoTitle = title("ISO")
    private val isoPanel = panel(dialHeader("ISO", isoAuto, isoTitle).fullWidth(), isoDial.sized())

    private var shutterValues = emptyList<Long>()
    private val shutterDial = ValueDial(a) { i -> shutterValues.getOrNull(i)?.let { a.setManualShutter(it) } }
    private val shutterAuto = kit.button("Auto") { a.setAe(AeMode.AUTO) }
    private val shutterPanel = panel(dialHeader("Shutter", shutterAuto).fullWidth(), shutterDial.sized())

    private val wbRow = kit.segmented(listOf("Auto", "Locked")) { if ((it == 1) != a.capture.awbLock) a.toggleAwbLock() }
    private val warmthBar = kit.seekBar(200, a.wbWarmth + 100, neutral = 100)
    private val tintBar = kit.seekBar(200, a.wbTint + 100, neutral = 100)
    private val warmthLabel = kit.label(size = 12f)
    private val tintLabel = kit.label(size = 12f)
    private val wbPanel = panel(
        title("White balance"),
        wbRow.first,
        sliderRow(warmthLabel, warmthBar) { a.setWbShift(it - 100, a.wbTint) },
        sliderRow(tintLabel, tintBar) { a.setWbShift(a.wbWarmth, it - 100) },
        kit.button("Reset trim") { a.setWbShift(0, 0) },
    )

    private val fpsOptions = listOf(24, 25, 30)
    private val fpsRow = kit.segmented(fpsOptions.map { "$it" }) { a.setFps(fpsOptions[it]) }
    private val fpsPanel = panel(title("Frame rate"), fpsRow.first)

    // ---- Adjust: eDR curve (Pro) and view sliders ----
    private val curve = ToneCurveView(a, onChange = { h, s -> a.setEdrCurve(h, s) }, onReset = { a.resetEdrCurve() })
    private val edrSwitch = kit.segmented(listOf("eDR off", "eDR on")) { a.setEdr(it == 1) }
    private val curveBox = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(edrSwitch.first)
        addView(curve, LinearLayout.LayoutParams(adjustCurveW, a.dp(150)).apply { topMargin = a.dp(6) })
        addView(kit.label("Drag a dot; double-tap resets", 10.5f, dim = true))
    }
    private val strengthBar = kit.seekBar(100, a.lutStrength, neutral = 100)
    private val saturationBar = kit.seekBar(200, a.saturationPct, neutral = 100)
    private val vibranceBar = kit.seekBar(200, a.vibrancePct + 100, neutral = 100)
    private val adjWarmthBar = kit.seekBar(200, a.wbWarmth + 100, neutral = 100)
    private val adjTintBar = kit.seekBar(200, a.wbTint + 100, neutral = 100)
    private val strengthLabel = kit.label(size = 12f)
    private val saturationLabel = kit.label(size = 12f)
    private val vibranceLabel = kit.label(size = 12f)
    private val adjWarmthLabel = kit.label(size = 12f)
    private val adjTintLabel = kit.label(size = 12f)
    // Texture / Clarity / Dehaze (Lightroom's Presence dials): Pro and Photo.
    private val textureBar = kit.seekBar(200, a.photoTexture + 100, neutral = 100)
    private val clarityBar = kit.seekBar(200, a.photoClarity + 100, neutral = 100)
    private val dehazeBar = kit.seekBar(200, a.photoDehaze + 100, neutral = 100)
    private val textureLabel = kit.label(size = 12f)
    private val clarityLabel = kit.label(size = 12f)
    private val dehazeLabel = kit.label(size = 12f)
    private val photoDials = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(sliderRow(textureLabel, textureBar, adjustSlidersW - sliderLabelW) { a.setPhotoFinish(texture = it - 100) })
        addView(sliderRow(clarityLabel, clarityBar, adjustSlidersW - sliderLabelW) { a.setPhotoFinish(clarity = it - 100) })
        addView(sliderRow(dehazeLabel, dehazeBar, adjustSlidersW - sliderLabelW) { a.setPhotoFinish(dehaze = it - 100) })
    }
    private val adjustPanel = kit.panel().apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
        addView(curveBox, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(14) })
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(sliderRow(strengthLabel, strengthBar, adjustSlidersW - sliderLabelW) { a.setLookAdjust(strength = it) })
            addView(sliderRow(saturationLabel, saturationBar, adjustSlidersW - sliderLabelW) { a.setLookAdjust(saturation = it) })
            addView(sliderRow(vibranceLabel, vibranceBar, adjustSlidersW - sliderLabelW) { a.setLookAdjust(vibrance = it - 100) })
            addView(sliderRow(adjWarmthLabel, adjWarmthBar, adjustSlidersW - sliderLabelW) { a.setWbShift(it - 100, a.wbTint) })
            addView(sliderRow(adjTintLabel, adjTintBar, adjustSlidersW - sliderLabelW) { a.setWbShift(a.wbWarmth, it - 100) })
            addView(photoDials)
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(kit.button("Reset") {
                    a.setLookAdjust(100, 100, 0)
                    a.setWbShift(0, 0)
                    a.resetEdrCurve()
                    if (!a.simple) a.setPhotoFinish(0, 0, 0)
                })
                addView(kit.button("Edit look…") { a.openLookEditor() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginStart = a.dp(8)
                })
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = a.dp(6) })
        }, LinearLayout.LayoutParams(adjustSlidersW, WRAP_CONTENT))
    }

    // ---- Look sheet: profiles, looks, LUTs ----
    // In place of the system's grey pop-up list (owner: "the scroll for LUTs/looks looks a bit
    // ehhh", 2026-11-08). Stays open while looks are tried, so they can be compared on the image.
    private val lookRows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val lookScroll = FadingScroll(a).apply {
        isVerticalScrollBarEnabled = false
        addView(lookRows)
    }
    // Two tabs (owner, 2026-12-21: "it is a lot of scrolling … another tab where one's luts are +
    // presets/profiles (bookshelf) where they can 'store them', in-and-out"): Looks, the everyday
    // list, and Shelf, what was stored away from it. Stored away rather than favourites: a look
    // just made or imported shows up without having to be starred first, and the list gets
    // shorter by putting away what isn't used.
    private val shelfRows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val shelfScroll = FadingScroll(a).apply {
        isVerticalScrollBarEnabled = false
        visibility = View.GONE
        addView(shelfRows)
    }
    private val lookPager = SheetPager(a).apply {
        addView(lookScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(shelfScroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }
    private var lookTab = 0
    private val lookTabs = kit.track(listOf("Looks", "Shelf"), tabs = true) { showLookTab(it, animate = true) }

    private fun showLookTab(tab: Int, animate: Boolean) {
        val from = lookTab
        lookTab = tab
        lookTabs.second(tab)
        lookPager.show(if (tab == 0) lookScroll else shelfScroll, Integer.signum(tab - from), animate)
    }

    /** Each pill and whether it's the current choice (re-marked on [update]). */
    private val lookMarks = mutableListOf<Pair<Button, () -> Boolean>>()
    /** What the list was built from: rebuilt when it changes (a LUT imported, a profile saved). */
    private var lookKey: List<Any?> = emptyList()
    private val lookSheet: View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        background = GlassDrawable(a.dp(24).toFloat(), solid = true).apply { baseColor = 0x99101418.toInt() }
        setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(8))
        visibility = View.GONE
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // (The tabs a little closer, so the two buttons and the cross have air at the sheet's 320 dp.)
            addView(lookTabs.first.apply { (0 until childCount).forEach { getChildAt(it).apply { setPadding(a.dp(12), paddingTop, a.dp(12), paddingBottom) } } })
            // Making a look, where it is seen at once (owner, 2026-12-21: "Finding your way around
            // 'look' is a bit eh still, especially if one wants to create their own look"): Create,
            // the editor on a new look; AI, Make a look from words or a picture.
            fun small(text: String, says: String, onClick: () -> Unit) = addView(kit.button(text, onClick).apply {
                setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8))
                contentDescription = says
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = a.dp(6) })
            small("Create", "Create a look") { a.createLook() }
            small("AI", "Make a look from words or a picture") { a.openLookMaker() }
            addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
            addView(kit.button("✕") { toggle(lookSheet) })
        })
        addView(lookPager, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = a.dp(4) })
        showLookTab(0, animate = false)
    }

    private fun toggleLooks() {
        if (lookSheet.visibility != View.VISIBLE) {
            // The everyday list each time; the Shelf is a visit.
            showLookTab(0, animate = false)
            rebuildLooks(showCurrent = true)
        }
        toggle(lookSheet)
    }

    private fun currentLookKey(): List<Any?> = listOf(System.identityHashCode(a.views), System.identityHashCode(a.profiles), a.simple,
        a.shelved, a.profilesUsable(), (a.currentView() as? CameraActivity.ViewEntry.CubeFile)?.let { it.file.path + a.lutInputOf(it.file) })

    /** [showCurrent]: scroll to the look in use (on opening); otherwise keep the scroll where it was. */
    private fun rebuildLooks(showCurrent: Boolean = false) {
        lookKey = currentLookKey()
        val scrollY = lookScroll.scrollY
        lookRows.removeAllViews()
        shelfRows.removeAllViews()
        lookMarks.clear()
        fun section(into: LinearLayout, name: String) = into.addView(kit.label(name.uppercase(), 11f, dim = true).apply {
            letterSpacing = 0.08f
            setPadding(a.dp(4), a.dp(12), 0, a.dp(6))
        })
        fun note(into: LinearLayout, text: String) = into.addView(kit.label(text, 11f, dim = true).apply { setPadding(a.dp(4), 0, a.dp(4), a.dp(6)) })
        /** [takeOut]: a Shelf row, with a button that puts it back in the list. */
        fun pill(into: LinearLayout, text: String, enabled: Boolean = true, current: () -> Boolean, onLong: (() -> Unit)? = null,
                 takeOut: (() -> Unit)? = null, onClick: () -> Unit) {
            val b = kit.button(text) { onClick() }.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.45f
                onLong?.let { f -> setOnLongClickListener { f(); true } }
            }
            kit.setOn(b, current())
            lookMarks += b to current
            if (takeOut == null) return into.addView(b, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = a.dp(6) })
            into.addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = a.dp(6) })
                addView(kit.button("Take out") { takeOut() }.apply {
                    textSize = 12f
                    setPadding(a.dp(11), a.dp(9), a.dp(11), a.dp(9))
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = a.dp(6) })
        }

        // A new look from words or a picture: first, a row of its own (an action row, like the
        // settings sheet's); under the lists it was found only by scrolling past every look.
        lookRows.addView(kit.action("Make a look from words or a picture") { a.openLookMaker() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = a.dp(4) })

        val usable = a.profilesUsable()
        val stored = a.profiles.count { a.isShelved(it) } + a.views.count { a.isShelved(it) && !(a.simple && it is CameraActivity.ViewEntry.LogView) }
        note(shelfRows, if (stored == 0) "Nothing is stored away. Hold a look, LUT or profile in Looks and choose Store away: it leaves the " +
            "list, stays on the phone, and comes back from here."
            else "Out of the list, still on the phone. Tap one to use it as it is; Take out puts it back in Looks.")

        section(lookRows, "Profiles")
        if (a.profiles.any { a.isShelved(it) }) section(shelfRows, "Profiles")
        a.profiles.forEach { p ->
            if (a.isShelved(p)) pill(shelfRows, p.name, usable, { a.profileActive(p) }, onLong = { a.promptEditProfile(p) }, takeOut = { a.setShelved(p, false) }) { a.applyProfile(p) }
            else pill(lookRows, p.name, usable, { a.profileActive(p) }, onLong = { a.promptEditProfile(p) }) { a.applyProfile(p) }
        }
        note(lookRows, when {
            a.profiles.isEmpty() -> "The look with its adjustments and dials and the video format, under a name."
            !usable -> "Profiles change the format: after the clip."
            else -> "Hold one to rename, share, store away or delete it."
        })
        lookRows.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(kit.button("+  Save current") { a.promptSaveProfile() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(8) })
            // A preset file from someone else: the profile with its look inside.
            addView(kit.button("Import…") { a.pickLut() })
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        val groups = listOf<Pair<String, (CameraActivity.ViewEntry) -> Boolean>>(
            "Looks" to { it is CameraActivity.ViewEntry.LogView || it is CameraActivity.ViewEntry.BuiltIn },
            "Your looks" to { it is CameraActivity.ViewEntry.UserLook },
            "LUTs" to { it is CameraActivity.ViewEntry.CubeFile },
        )
        for ((name, inGroup) in groups) {
            val items = a.views.withIndex().filter { (_, v) -> inGroup(v) && !(a.simple && v is CameraActivity.ViewEntry.LogView) }
            // The section says what they are: no "★ " / "LUT " in front, nor ".cube.txt" behind.
            for ((into, away) in listOf(lookRows to false, shelfRows to true)) {
                val shown = items.filter { (_, v) -> a.isShelved(v) == away }
                if (shown.isEmpty()) continue
                section(into, name)
                shown.forEach { (i, v) ->
                    pill(into, a.plainName(v), current = { a.viewIndex == i }, onLong = { a.promptView(v) },
                        takeOut = if (away) ({ a.setShelved(v, false) }) else null) { a.selectView(i) }
                }
            }
        }
        note(lookRows, "Hold one to store it away" + if (a.views.any { a.deletable(it) && !a.isShelved(it) }) "; your own can be deleted too." else ".")

        // An imported LUT is built for one log format; ours is converted to it before the lookup.
        (a.currentView() as? CameraActivity.ViewEntry.CubeFile)?.takeIf { !a.simple }?.let { cube ->
            section(lookRows, "This LUT expects")
            val options = listOf<Pair<String, LogProfile?>>("Our log" to null) + LogProfile.entries.map { it.label to it }
            options.chunked(2).forEach { pair ->
                val (seg, mark) = kit.segmented(pair.map { it.first }) { k -> a.setLutInput(cube.file, pair[k].second) }
                mark(pair.indexOfFirst { it.second == a.lutInputOf(cube.file) })
                lookRows.addView(seg, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = a.dp(6) })
            }
        }

        lookRows.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, a.dp(12), 0, a.dp(8))
            if (!a.simple) addView(kit.button("Import .cube…") { a.pickLut() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(8) })
            addView(kit.button("Edit look…") { a.openLookEditor() })
        })
        // Once laid out (on opening the sheet is still hidden here).
        lookScroll.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (lookScroll.height == 0) return
                lookScroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                val current = lookMarks.lastOrNull { (b, isCurrent) -> b.parent === lookRows && isCurrent() }?.first
                if (showCurrent && current != null) {
                    // The look in use about a third of the way down; but all the way to an end where
                    // that's nearly there (it stopped with the last row, "Edit look…", cut in half).
                    // In between, a whole row first, starting where the top's fade ends (owner,
                    // 2026-12-21: a sliver of a row under the tabs): the row above is then at most
                    // half way into the fade, where it's all but gone. Not a row straight under a
                    // heading or a note, though: that line first, or the list starts without it.
                    // The nearest such start that keeps the look in use in view.
                    val fade = lookScroll.fadeAbove
                    val want = current.top - lookScroll.height / 3
                    val rows = (0 until lookRows.childCount).map { lookRows.getChildAt(it) }
                    fun text(row: View) = row is TextView && row !is Button
                    fun start(i: Int) = rows[i].top + (if (text(rows[i])) rows[i].paddingTop else 0) - fade
                    val inView = (current.bottom + lookScroll.fade - lookScroll.height)..(current.top - fade)
                    val clean = rows.indices.filter { i -> start(i) in inView && (i == 0 || !text(rows[i - 1])) }
                        .minByOrNull { kotlin.math.abs(start(it) - want) }?.let { start(it) }
                        ?: rows.indices.lastOrNull { start(it) <= want }?.let { start(it) } ?: want
                    val end = (lookRows.height - lookScroll.height).coerceAtLeast(0)
                    lookScroll.scrollTo(0, when {
                        clean < a.dp(60) -> 0
                        clean > end - a.dp(60) -> end
                        else -> clean
                    })
                } else lookScroll.scrollTo(0, scrollY)
            }
        })
    }

    // ---- Settings sheet ----
    private val settingsRows = mutableListOf<() -> Unit>()
    /** The settings' label + options rows: options beside the label, or under it when upright. */
    private val settingsLines = mutableListOf<LinearLayout>()
    private val proSettings = mutableListOf<View>()
    /** Rows only video uses (hidden in Photo mode), and Photo's own. */
    private val videoRows = mutableListOf<View>()
    private val photoRows = mutableListOf<View>()
    /** The ISP source's own rows: only there while it is the source. */
    private val ispRows = mutableListOf<View>()
    private lateinit var settingsScroll: ScrollView
    /** The sheet is about to open. */
    private var settingsOpened: () -> Unit = { settingsScroll.scrollTo(0, 0) }
    /** The tabbed sheet's tabs and page, brought in line with the mode ([update]). */
    private var settingsSync: () -> Unit = { }
    private val tabbed = tabbedSettings
    private val settingsSheet: View = if (tabbed) buildTabbedSettings() else buildSettings()

    private val panels: List<View> = listOf(aePanel, isoPanel, shutterPanel, wbPanel, fpsPanel, adjustPanel, settingsSheet, lookSheet)

    // The info lines step back while a panel lies over them (owner, 2026-12-21, of the Exposure
    // panel grown over them: "when it expands imo that should fade away from the back … itd look
    // more clean"): they showed through the frosted panel, behind its title and rows.
    private var infoCovered = false
    private fun fadeCoveredInfo() {
        val info = a.info
        val covered = (panels + a.focusBar).any {
            it.visibility == View.VISIBLE && it.width > 0 && it.left < info.right && it.right > info.left && it.top < info.bottom && it.bottom > info.top
        }
        if (covered == infoCovered) return
        infoCovered = covered
        info.animate().alpha(if (covered) 0f else 1f).setDuration(if (covered) 120 else 200).start()
    }
    private val coverWatch = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fadeCoveredInfo() }.also { watch ->
        (panels + a.focusBar + a.info).forEach { it.addOnLayoutChangeListener(watch) }
    }

    override val lensAnchor: View get() = lensColumn
    override val lookAnchor: View get() = lookChip

    /** The left column's chips: stacked beside the image, a row above it when the phone is upright. */
    private val leftColumn = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        listOf(lookChip, edrChip, evoChip, adjustChip, resChip).forEach { addView(it) }
    }
    /** The Pro bar scrolls sideways where it's wider than the screen (upright). */
    private val proBarScroll = android.widget.HorizontalScrollView(a).apply {
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(a.dp(20))
        addView(proBar)
    }
    /**
     * Every control, in one layer the phone's pose turns as a whole (the image and the focus
     * square stay as they are): laid out for landscape, or for the phone held upright, so text
     * reads the right way up (owner, 2026-11-08: "when phone gets tilted vertical, elements could
     * go vertical (and text readable properly) and be rearranged if needed").
     */
    private val controls = object : FrameLayout(a) {
        /**
         * With a SurfaceView in the window, every view takes the rectangle it draws out of the
         * window's "transparent region", and the system skips the window where none did. Views
         * work that rectangle out from their position and size, not their rotation, so turned
         * upright the controls claimed the wrong places and a strip of them vanished whenever the
         * stats line and Pro bar (which happened to cover it) were hidden (X14, 2026-11-08). The
         * turned layer claims its whole turned bounds instead (it covers the screen).
         */
        override fun gatherTransparentRegion(region: android.graphics.Region?): Boolean {
            if (region == null || rotation == 0f) return super.gatherTransparentRegion(region)
            val box = RectF(0f, 0f, width.toFloat(), height.toFloat())
            matrix.mapRect(box)
            val parentLoc = IntArray(2)
            (parent as? View)?.getLocationInWindow(parentLoc)
            box.offset(left + parentLoc[0].toFloat(), top + parentLoc[1].toFloat())
            region.op(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt(), android.graphics.Region.Op.DIFFERENCE)
            return true
        }

        /** The zoom ruler goes as soon as anything else is touched: the control it lies over is wanted back. */
        override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN && rulerUp &&
                listOf(zoomRuler, lensColumn).none { e.x >= it.left && e.x < it.right && e.y >= it.top && e.y < it.bottom }) fadeRuler(false, 120)
            return super.dispatchTouchEvent(e)
        }
    }
    /** The pose the controls are laid out for: quarter turns clockwise from the screen's landscape. */
    private var turn = 0
    /**
     * The controls are laid out for a tall screen: the screen itself is upright (the activity
     * turns with the phone since 2026-12-19, so screenshots, dialogs and menus come out the way
     * the phone is held), or the layer is turned a quarter on a landscape screen ([setTurn], the
     * way it was done before; still what adb `layerturn` does).
     */
    private val upright get() = (a.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT) != (turn == 90 || turn == 270)

    override val root: View = FrameLayout(a).apply {
        setBackgroundColor(Color.BLACK)
        addView(a.surfaceView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(a.focusSquare, FrameLayout.LayoutParams(a.dp(52), a.dp(52)))
        (a.focusSquare.background as? android.graphics.drawable.GradientDrawable)?.cornerRadius = a.dp(10).toFloat()
        addView(controls, FrameLayout.LayoutParams(screenW, screenH, Gravity.CENTER))
        // Back to front. The REC pill sits in the mode switch's place (locked while recording):
        // over the image it covered Pro's statistics (owner, 2026-10-21).
        // The hint after the EV slider: the slider's view reaches 130 px left of its capsule (room
        // for its number) and takes touches from 40 px left of it, which is where the hint's ✕ is.
        // The zoom ruler after both controls it can lie over (EV slider, Pro bar), for its drags.
        listOf(a.info, recPill, modeBox, leftColumn, settingsChip, a.exposureSlider, hint, recordButton, lensColumn,
            flipButton, pauseButton, snapButton, galleryButton, mirrorButton, torchButton, proBarScroll, zoomRuler,
            aePanel, isoPanel, shutterPanel, wbPanel, fpsPanel, a.focusBar, a.priorityPanel, adjustPanel, settingsSheet, lookSheet,
        ).forEach { controls.addView(it) }
        listOf(aePanel, isoPanel, shutterPanel, wbPanel, fpsPanel).forEach { it.visibility = View.GONE }
        arrange()
        // Before every UI frame: tell the renderer where the glass is, for the blur behind it.
        viewTreeObserver.addOnPreDrawListener {
            publishGlass()
            true
        }
    }

    /** Where [setTurn] is heading (the layout changes once the controls have faded out). */
    private var targetTurn = 0

    override val heldTurn: Int get() = targetTurn

    override val rotatesWithScreen: Boolean get() = true

    override fun onScreenTurned() {
        arrange()
        update()
    }

    override fun setTurn(turn: Int) {
        if (turn == targetTurn) return
        targetTurn = turn
        // A quick fade rather than a spin: mid-turn the frosted backdrop (drawn square to the
        // screen) wouldn't match the controls.
        controls.animate().cancel()
        controls.animate().alpha(0f).setDuration(90).withEndAction {
            this.turn = targetTurn
            arrange()
            update()
            controls.animate().alpha(1f).setDuration(140).start()
        }.start()
    }

    private fun place(v: View, w: Int, h: Int, gravity: Int, left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
        v.layoutParams = FrameLayout.LayoutParams(w, h, gravity).apply { setMargins(left, top, right, bottom) }
    }

    /** Lays the controls out for the screen's shape and [turn]: landscape, or upright (the layer turned a quarter if the screen isn't). */
    private fun arrange() {
        val w = if (upright) screenH else screenW
        val h = if (upright) screenW else screenH
        controls.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        controls.rotation = -turn.toFloat()
        // The ruler steps the control it covers back while it shows; that one may change with the pose.
        rulerFade?.cancel()
        zoomRuler.removeCallbacks(hideRuler)
        rulerUp = false
        zoomRuler.grabbable = false
        setRulerShown(0f)
        if (upright) arrangeUpright(w, h) else arrangeLandscape()
        lensKeys = emptyList()
        rebuildLenses()
        controls.requestLayout()
    }

    private fun tightenProBar(tight: Boolean) {
        for (i in 0 until proBar.childCount) {
            val chip = proBar.getChildAt(i) as Button
            chip.textSize = if (tight) 12f else 13f
            chip.setPadding(a.dp(if (tight) 5 else 14), a.dp(6), a.dp(if (tight) 5 else 14), a.dp(6))
            (chip.layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = a.dp(if (tight) 2 else 4)
                marginEnd = a.dp(if (tight) 2 else 4)
            }
        }
        // Wide enough for what another lens shows there, so the row keeps its place across a lens change.
        steadyWidth(isoChip, "0000")
        steadyWidth(focusChip, "Auto", "Fixed")
    }

    /** [chip] never narrower than any of [values] needs under its caption (see [setCaption]). */
    private fun steadyWidth(chip: Button, vararg values: String) {
        val bold = android.graphics.Paint(chip.paint).apply { typeface = Typeface.create(chip.typeface, Typeface.BOLD) }
        chip.minWidth = kotlin.math.ceil(values.maxOf { bold.measureText(it) }).toInt() + chip.paddingLeft + chip.paddingRight
    }

    private fun arrangeLandscape() {
        val top = Gravity.TOP
        val bottom = Gravity.BOTTOM
        val start = Gravity.START
        val end = Gravity.END
        val centreH = Gravity.CENTER_HORIZONTAL
        a.info.maxWidth = Int.MAX_VALUE
        place(a.info, WRAP_CONTENT, WRAP_CONTENT, top or start, left = side + a.dp(14), top = a.dp(10))
        place(recPill, WRAP_CONTENT, WRAP_CONTENT, top or start, left = a.dp(20), top = a.dp(16))
        arrangeHint(top = a.dp(52))

        // Left margin.
        place(modeBox, WRAP_CONTENT, WRAP_CONTENT, top or start, left = a.dp(20), top = a.dp(16))
        leftColumn.orientation = LinearLayout.VERTICAL
        for (i in 0 until leftColumn.childCount) {
            val chip = leftColumn.getChildAt(i)
            chip.layoutParams = LinearLayout.LayoutParams(leftW - a.dp(44), WRAP_CONTENT).apply { bottomMargin = a.dp(7) }
            val pad = a.dp(if (chip === lookChip) 10 else 14)
            chip.setPadding(pad, a.dp(9), pad, a.dp(9))
        }
        // Centred between the mode switch (~100 dp) and Settings (~54 dp), i.e. 23 dp below the
        // screen's middle: five chips (Simple) just fit there.
        place(leftColumn, WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL or start, left = a.dp(20), top = a.dp(23))
        place(settingsChip, WRAP_CONTENT, WRAP_CONTENT, bottom or start, left = a.dp(20), bottom = a.dp(16))

        // Right margin: the EV slider against the image, then the lens column / record / flip.
        place(a.exposureSlider, sliderW + ExposureSlider.LABEL_ROOM, (screenH * 0.66f).toInt(), Gravity.CENTER_VERTICAL or end, right = rightColumnW)
        place(recordButton, recSize, recSize, top or end, right = (rightColumnW - recSize) / 2, top = recTop)
        val roundRight = (rightColumnW - a.dp(46)) / 2
        place(flipButton, a.dp(46), a.dp(46), bottom or end, right = roundRight, bottom = a.dp(18))
        place(pauseButton, a.dp(46), a.dp(46), bottom or end, right = roundRight, bottom = a.dp(18))
        place(snapButton, a.dp(46), a.dp(46), bottom or end, right = roundRight, bottom = a.dp(18 + 46 + 14))
        place(galleryButton, a.dp(46), a.dp(46), bottom or end, right = roundRight, bottom = a.dp(18 + 46 + 14))
        // Under the EV slider (which ends 17 % of the height above the bottom), level with flip.
        place(mirrorButton, a.dp(40), a.dp(40), bottom or end, right = rightColumnW + (sliderW - a.dp(40)) / 2, bottom = a.dp(21))
        place(torchButton, a.dp(40), a.dp(40), bottom or end, right = rightColumnW + (sliderW - a.dp(40)) / 2, bottom = a.dp(21))

        // Bottom of the image (Pro), with its panels above it.
        tightenProBar(false)
        place(proBarScroll, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, bottom = a.dp(10))
        val aboveBar = a.dp(76)
        for (p in listOf(aePanel, isoPanel, shutterPanel, wbPanel, fpsPanel)) place(p, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, bottom = aboveBar)
        dialViews.forEach { it.layoutParams = (it.layoutParams as LinearLayout.LayoutParams).apply { width = dialWidth } }
        place(a.focusBar, (imageW * 0.7f).toInt(), WRAP_CONTENT, bottom or centreH, bottom = aboveBar)
        place(a.priorityPanel, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, bottom = aboveBar + a.dp(130))
        adjustPanel.orientation = LinearLayout.HORIZONTAL
        sizeAdjust(adjustCurveW, adjustSlidersW)
        curveBox.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(14) }
        // In the middle of its room, which is the screen's middle wherever it fits (a centred view
        // moves by its left margin less its right).
        val shift = (adjustLeft - adjustRight) / 2
        place(adjustPanel, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, left = maxOf(shift, 0), right = maxOf(-shift, 0), bottom = aboveBar)
        // Tabbed, it's as tall as the open tab's rows (from the top, so the tabs stay put).
        if (tabbed) place(settingsSheet, minOf(a.dp(480), imageW - a.dp(24)), WRAP_CONTENT, centreH, top = a.dp(12), bottom = a.dp(12))
        else place(settingsSheet, minOf(a.dp(560), imageW - a.dp(24)), MATCH_PARENT, centreH, top = a.dp(12), bottom = a.dp(12))
        fitSettingsLines(minOf(a.dp(560), imageW - a.dp(24)))
        // Over the image's left side, beside the column with the Look chip (which stays lit).
        place(lookSheet, minOf(a.dp(320), imageW - a.dp(24)), MATCH_PARENT, start, left = side + a.dp(8), top = a.dp(12), bottom = a.dp(12))
    }

    /**
     * The phone upright: the image fills the width between two bands. Above it the mode switch
     * and settings, with look / eDR / adjust in a row; below it the lens track over the record
     * button, flip and gallery on the side that is landscape's bottom, torch / mirror on the other. The EV slider runs down the image's
     * right edge, the Pro bar along its bottom (scrolling where it's too wide), panels above that.
     */
    private fun arrangeUpright(w: Int, h: Int) {
        val top = Gravity.TOP
        val bottom = Gravity.BOTTOM
        val start = Gravity.START
        val end = Gravity.END
        val centreH = Gravity.CENTER_HORIZONTAL
        val imgTop = side
        val imgBottom = side + imageW
        val below = h - imgBottom  // the band under the image
        a.info.maxWidth = w - a.dp(28)
        place(a.info, WRAP_CONTENT, WRAP_CONTENT, top or start, left = a.dp(14), top = imgTop + a.dp(10))
        // Turned this way the screen's top right corner, where Android shows its green "camera in
        // use" dot, is this layout's top left: the mode switch starts beside the dot, not under it.
        val cornerLeft = a.dp(if (turn == 270) 42 else 16)
        place(recPill, WRAP_CONTENT, WRAP_CONTENT, top or start, left = cornerLeft, top = a.dp(14))
        arrangeHint(top = imgTop + a.dp(52), uprightWidth = w - a.dp(12) - sliderW - a.dp(4))

        place(modeBox, WRAP_CONTENT, WRAP_CONTENT, top or start, left = cornerLeft, top = a.dp(14))
        place(settingsChip, WRAP_CONTENT, WRAP_CONTENT, top or end, right = a.dp(16), top = a.dp(14))
        leftColumn.orientation = LinearLayout.HORIZONTAL
        for (i in 0 until leftColumn.childCount) {
            val chip = leftColumn.getChildAt(i)
            // Narrow chips: less padding, so "Adjust" stays on one line with five in the row.
            val pad = a.dp(if (chip === lookChip) 8 else 4)
            chip.setPadding(pad, a.dp(9), pad, a.dp(9))
            leftColumn.getChildAt(i).layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, if (chip === lookChip) 1.5f else 1f).apply {
                if (i < leftColumn.childCount - 1) marginEnd = a.dp(6)
            }
        }
        place(leftColumn, w - a.dp(32), WRAP_CONTENT, top or start, left = a.dp(16), top = (imgTop - a.dp(62)).coerceAtLeast(a.dp(100)))

        // The same spots on the phone as in landscape, only turned (owner, 2026-12-21: "When
        // switching vertical/horizontal view, the shutter button changes position (slightly)?",
        // "Front camera switch & gallery buttons could stay in the same position vertically and
        // horizontal, no?"). Landscape's right column is this band: the record button as far from
        // the phone's end as there (half the column), flip / Pause 18 dp and gallery / Snap 78 dp
        // from the long edge that is landscape's bottom. That edge is this layout's left, or its
        // right when the phone is held the other way up (turn 270), where the band is at the
        // phone's other end and only the long edge can match.
        val recCentre = h - rightColumnW / 2
        place(recordButton, recSize, recSize, top or centreH, top = recCentre - recSize / 2)
        val nearEdge = if (turn == 270) end else start
        fun round(v: View, fromEdge: Int) = place(v, a.dp(46), a.dp(46), top or nearEdge, left = if (turn == 270) 0 else fromEdge,
            right = if (turn == 270) fromEdge else 0, top = recCentre - a.dp(23))
        round(flipButton, a.dp(18))
        round(pauseButton, a.dp(18))
        round(snapButton, a.dp(18 + 46 + 14))
        round(galleryButton, a.dp(18 + 46 + 14))
        // Torch / mirror on the record button's other side, in the middle of the room there.
        val smallIn = (w / 2 - recSize / 2 - a.dp(40)) / 2
        for (b in listOf(mirrorButton, torchButton)) place(b, a.dp(40), a.dp(40), top or (if (turn == 270) start else end),
            left = if (turn == 270) smallIn else 0, right = if (turn == 270) 0 else smallIn, top = recCentre - a.dp(20))

        val sliderH = (imageW * 0.6f).toInt()
        place(a.exposureSlider, sliderW + ExposureSlider.LABEL_ROOM, sliderH, top or end, top = imgTop + (imageW - sliderH) / 2 - a.dp(30))
        // Tighter chips, so the whole bar fits the width (FPS and RESET were scrolled out of sight).
        tightenProBar(true)
        place(proBarScroll, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, left = a.dp(4), right = a.dp(4), bottom = below + a.dp(10))
        val aboveBar = below + a.dp(76)
        // Clear of the screen's sides, as the sheets are (Exposure is as wide as it may be).
        for (p in listOf(aePanel, isoPanel, shutterPanel, wbPanel, fpsPanel)) place(p, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH,
            left = a.dp(12), right = a.dp(12), bottom = aboveBar)
        dialViews.forEach { it.layoutParams = (it.layoutParams as LinearLayout.LayoutParams).apply { width = w - a.dp(64) } }
        place(a.focusBar, (w * 0.88f).toInt(), WRAP_CONTENT, bottom or centreH, bottom = aboveBar)
        place(a.priorityPanel, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, bottom = aboveBar + a.dp(130))
        // The curve over the sliders: side by side it's wider than the phone.
        adjustPanel.orientation = LinearLayout.VERTICAL
        sizeAdjust(adjustUprightCurveW, adjustUprightSlidersW)
        curveBox.layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = a.dp(10) }
        place(adjustPanel, WRAP_CONTENT, WRAP_CONTENT, bottom or centreH, bottom = aboveBar)
        // Both sheets over the image only: across the bands they covered the controls there.
        // Inside it by the same 12 dp as at the sides (and in landscape): flush with the image's top
        // and bottom their rims ran along the border to the black bands and looked sliced off there
        // (owner, 2026-12-21: "the elements can be 'cut' off").
        val edge = a.dp(12)
        if (tabbed) place(settingsSheet, w - 2 * edge, WRAP_CONTENT, top or centreH, top = imgTop + edge, bottom = below + edge)
        else place(settingsSheet, w - 2 * edge, imageW - 2 * edge, top or centreH, top = imgTop + edge)
        fitSettingsLines(w - 2 * edge)
        place(lookSheet, w - 2 * edge, imageW - 2 * edge, top or centreH, top = imgTop + edge)
    }

    // ---- Backdrop blur ----

    private var publishedGlass: List<GlassRect> = emptyList()
    private val toScreen = android.graphics.Matrix()
    private val screenToSurface = android.graphics.Matrix()

    /**
     * [r], in [v]'s own pixels, as a rectangle in the surface's: through every transform on the
     * way (the controls' layer turned a quarter when the phone is upright, a panel's grow-in).
     * Leaves [toScreen] holding the transform (for radii).
     */
    private fun toSurface(v: View, r: RectF): RectF {
        toScreen.reset()
        v.transformMatrixToGlobal(toScreen)
        toScreen.postConcat(screenToSurface)
        return RectF(r).also { toScreen.mapRect(it) }
    }

    /** Every visible glass shape (capsules, the record button, the EV slider) in surface pixels. */
    private fun publishGlass() {
        val out = ArrayList<GlassRect>(48)
        screenToSurface.reset()
        a.surfaceView.transformMatrixToGlobal(screenToSurface)
        screenToSurface.invert(screenToSurface)
        collectGlass(root, 1f, RectF(-1e6f, -1e6f, 1e6f, 1e6f), RectF(-1e6f, -1e6f, 1e6f, 1e6f), 1f, false, false, out)
        val same = out.size == publishedGlass.size && out.indices.all { i ->
            val p = out[i]
            val q = publishedGlass[i]
            p.left == q.left && p.top == q.top && p.right == q.right && p.bottom == q.bottom && p.alpha == q.alpha &&
                p.clip == q.clip && p.solid == q.solid && p.fadePower == q.fadePower && (p.pane == null) == (q.pane == null)
        }
        if (same) return
        publishedGlass = out
        a.setGlassRects(out)
    }

    /**
     * [clip]: what the view's ancestors let it show, in surface pixels. The views clip themselves;
     * the GL backdrop has to be told, or a settings row scrolled past the sheet's top still drew
     * its glass over the image. [onGlass]: an ancestor is glass already; its buttons sit on that
     * pane as tinted shapes instead of each opening its own clear window through the frost (owner:
     * the settings pills showed the scene sharper than the sheet around them). [solid]: the part of
     * [clip] where it shows in full; towards [clip]'s edges a scrolling list fades its rows out
     * (strength = the share of the way in, to [power]), and their glass has to fade with them
     * (owner, 2026-12-21, of the Looks sheet: "the elements can be 'cut' off": a pill's glass and
     * rim ended at a straight line under the tabs while its label faded). [scrolls]: it is in a
     * scrolling list. A row there is no lens: the glass is drawn with the camera's image, a frame
     * at a time, and trailed the row while the list moved (or jumped to the look in use on
     * opening), which left the outline of a pill where the row had been.
     */
    private fun collectGlass(v: View, parentAlpha: Float, clip: RectF, solid: RectF, power: Float, onGlass: Boolean, scrolls: Boolean,
                             out: MutableList<GlassRect>, pane: GlassRect? = null) {
        if (v.visibility != View.VISIBLE) return
        val alpha = parentAlpha * v.alpha
        if (alpha < 0.02f) return
        val box: android.graphics.RectF?
        val radius: Float
        when {
            v === recordButton -> { box = recordButton.glassBox(); radius = box.width() / 2f }
            v === a.exposureSlider -> { box = a.exposureSlider.glassBox(); radius = 30f }
            v.background is GlassDrawable -> { box = android.graphics.RectF(0f, 0f, v.width.toFloat(), v.height.toFloat()); radius = (v.background as GlassDrawable).radius }
            else -> { box = null; radius = 0f }
        }
        // On a pane: only as a lens in it, and only round controls (`GlassBackdrop.bendStyle`).
        val lens = onGlass && !scrolls && pane != null && com.authrec.gl.GlassBackdrop.bendStyle >= 2 && box != null &&
            minOf(box.width(), box.height()) <= a.dp(56)
        var own: GlassRect? = null
        if (box != null && v.width > 0 && (!onGlass || lens)) {
            val b = toSurface(v, box)
            val r = GlassRect(b.left, b.top, b.right, b.bottom, toScreen.mapRadius(radius), alpha, clip, solid, power, if (lens) pane else null)
            if (r.right > clip.left && r.left < clip.right && r.bottom > clip.top && r.top < clip.bottom) out += r
            if (!onGlass) own = r
        }
        if (v !is android.view.ViewGroup) return
        var inner = clip
        if (v.clipChildren) {
            val pad = v.clipToPadding
            inner = toSurface(v, RectF((if (pad) v.paddingLeft else 0).toFloat(), (if (pad) v.paddingTop else 0).toFloat(),
                (v.width - if (pad) v.paddingRight else 0).toFloat(), (v.height - if (pad) v.paddingBottom else 0).toFloat()))
            if (!inner.intersect(clip)) return
        }
        var full = solid
        var curve = power
        fadingEdges(v)?.let { f ->
            full = toSurface(v, RectF(f[0], f[1], v.width - f[2], v.height - f[3]))
            // (Nothing of it left: an empty rectangle at its middle, everything fades.)
            if (!full.intersect(solid)) full = RectF(inner.centerX(), inner.centerY(), inner.centerX(), inner.centerY())
            curve = if (v is FadingScroll) FadingScroll.FADE_POWER else 1f
        }
        val moves = scrolls || v is ScrollView || v is android.widget.HorizontalScrollView
        for (i in 0 until v.childCount) collectGlass(v.getChildAt(i), alpha, inner, full, curve, onGlass || box != null, moves, out, own ?: pane)
    }

    /**
     * How far a scrolling list's fading edges reach into it right now (left, top, right, bottom,
     * in its own pixels): a sheet's [FadingScroll], or Android's own fading edge as it draws it
     * (the full length once it's scrolled that far from an end, less nearer to it, nothing at the
     * end). Null for any other view.
     */
    private fun fadingEdges(v: View): FloatArray? {
        val content = (v as? android.view.ViewGroup)?.takeIf { it.childCount > 0 }?.getChildAt(0) ?: return null
        return when {
            v is FadingScroll -> floatArrayOf(0f, v.fadeTop.toFloat(), 0f, v.fadeBottom.toFloat())
            v is ScrollView && v.isVerticalFadingEdgeEnabled -> {
                val length = v.verticalFadingEdgeLength.toFloat().coerceAtMost(v.height / 2f)
                val below = content.bottom - v.scrollY - (v.height - v.paddingBottom)
                floatArrayOf(0f, v.scrollY.toFloat().coerceIn(0f, length), 0f, below.toFloat().coerceIn(0f, length))
            }
            v is android.widget.HorizontalScrollView && v.isHorizontalFadingEdgeEnabled -> {
                val length = v.horizontalFadingEdgeLength.toFloat().coerceAtMost(v.width / 2f)
                val after = content.right - v.scrollX - (v.width - v.paddingRight)
                floatArrayOf(v.scrollX.toFloat().coerceIn(0f, length), 0f, after.toFloat().coerceIn(0f, length), 0f)
            }
            else -> null
        }
    }

    // ---- Building blocks ----

    /** A glass chip with a small caption over its value (pro bar, look). */
    private fun captionChip(caption: String, onClick: (View) -> Unit): Button {
        val b = kit.button("") { }
        b.setOnClickListener { onClick(it) }
        b.tag = caption
        b.gravity = Gravity.CENTER
        b.setLines(2)
        b.setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6))
        b.ellipsize = TextUtils.TruncateAt.END
        return b
    }

    private fun setCaption(b: Button, value: String, auto: Boolean = false, valueSize: Float = 1f, force: Boolean = false) {
        val caption = b.tag as String
        val text = android.text.SpannableStringBuilder()
        text.append(caption + if (auto) " · A" else "")
        text.setSpan(android.text.style.RelativeSizeSpan(0.72f), 0, text.length, 0)
        text.setSpan(android.text.style.ForegroundColorSpan(if (auto) Glass.ACCENT else Glass.TEXT_DIM), 0, text.length, 0)
        text.append("\n")
        val start = text.length
        text.append(value)
        text.setSpan(android.text.style.StyleSpan(Typeface.BOLD), start, text.length, 0)
        if (valueSize != 1f) text.setSpan(android.text.style.RelativeSizeSpan(valueSize), start, text.length, 0)
        if (force || b.text.toString() != text.toString()) b.text = text
    }

    /**
     * The look chip shows the name as the look sheet does (no "★ " / "LUT ", no ".cube"), a little
     * smaller where it's long: "★ Intense-Gre…" said less than the chip has room for (QA, 2026-11-13).
     */
    private fun setLookCaption() {
        val name = a.currentView()?.let { a.plainName(it) } ?: ""
        val room = lookChip.width - lookChip.paddingLeft - lookChip.paddingRight
        val wide = lookChip.paint.measureText(name)
        val fit = if (room > 0 && wide > room) (room / wide).coerceAtLeast(0.8f) else 1f
        if (fit != lookFit || lookChip.text.toString() != name) lookChip.text =
            if (fit == 1f) name else android.text.SpannableString(name).apply { setSpan(android.text.style.RelativeSizeSpan(fit), 0, length, 0) }
        lookChip.contentDescription = "Look: $name"
        lookFit = fit
    }

    private fun roundChip(text: String, onClick: () -> Unit): Button = kit.button(text, onClick).apply {
        background = GlassDrawable(a.dp(23).toFloat())
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, 0)
        textSize = 13f
    }

    private fun title(text: String) = kit.label(text, 14f).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(0, 0, 0, a.dp(6))
    }

    private fun panel(vararg children: View): LinearLayout = kit.panel().apply {
        children.forEach {
            // Keep a size the child already asked for (the dials: a custom view would fill the screen).
            val lp = (it.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
            addView(it, lp.apply { bottomMargin = a.dp(6) })
        }
    }

    private fun dialHeader(name: String, auto: Button, titleView: TextView = title(name)) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(kit.label("drag", 11f, dim = true).apply { setPadding(0, 0, a.dp(10), 0) })
        addView(auto)
    }

    private fun ValueDial.sized(): View = this.apply { layoutParams = LinearLayout.LayoutParams(dialWidth, a.dp(64)); dialViews += this }

    private fun View.fullWidth(): View = this.apply { layoutParams = LinearLayout.LayoutParams(dialWidth, WRAP_CONTENT); dialViews += this }

    /** The Adjust panel's curve and sliders at these widths (they differ between the poses). */
    private fun sizeAdjust(curveW: Int, slidersW: Int) {
        curve.layoutParams = (curve.layoutParams as LinearLayout.LayoutParams).apply { width = curveW }
        for (bar in listOf(strengthBar, saturationBar, vibranceBar, adjWarmthBar, adjTintBar, textureBar, clarityBar, dehazeBar)) {
            bar.layoutParams = (bar.layoutParams as LinearLayout.LayoutParams).apply { width = slidersW - sliderLabelW }
        }
        val sliders = adjustPanel.getChildAt(1)
        sliders.layoutParams = (sliders.layoutParams as LinearLayout.LayoutParams).apply { width = slidersW }
    }

    private fun sliderRow(label: TextView, bar: SeekBar, width: Int = a.dp(232), onChange: (Int) -> Unit) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // One width for every label, so the bars start in line ("LUT strength 100%" was wider than
        // the 96 dp the labels had, and its bar began further right than the rest).
        label.minWidth = sliderLabelW
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(sb: SeekBar) = Unit
            override fun onStopTrackingTouch(sb: SeekBar) = Unit
        })
        addView(label)
        addView(bar, LinearLayout.LayoutParams(width, WRAP_CONTENT))
    }

    private fun toggle(panel: View) {
        val show = panel.visibility != View.VISIBLE
        panels.forEach { if (it !== panel) it.visibility = View.GONE }
        if (show && panel === adjustPanel) a.priorityPanelOpen = false
        // From the top each time: it reopened where it was left, with Mode and Resolution out of view.
        if (show && panel === settingsSheet) settingsOpened()
        panel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) kit.reveal(panel, grow = false)
        update()
    }

    /**
     * Each settings row on one line where its options fit beside its name in a sheet [sheetW]
     * wide, else the options under the name: upright, every row used to take two lines whatever
     * its width, and the sheet ran to twice the screen (owner, 2026-12-19: "a bit large").
     */
    private fun fitSettingsLines(sheetW: Int) {
        val room = sheetW - 2 * a.dp(SHEET_PAD_DP)
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        settingsLines.forEach { line ->
            val name = line.getChildAt(0)
            val options = line.getChildAt(1)
            name.measure(unspecified, unspecified)
            options.measure(unspecified, unspecified)
            val beside = name.measuredWidth + options.measuredWidth <= room
            line.orientation = if (beside) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            line.gravity = if (beside) Gravity.CENTER_VERTICAL else Gravity.START
            (options.layoutParams as? LinearLayout.LayoutParams)?.topMargin = if (beside) 0 else a.dp(3)
        }
    }

    /** Under Viewfinder: why Fill changes nothing with a 4:3 frame (Renderer.place). */
    private fun viewFillNote(note: TextView) {
        note.text = if (a.viewFill && a.aspect == CameraActivity.FrameAspect.OPEN_GATE)
            "A 4:3 frame already reaches the screen's edges: Fill shows it as Fit does." else ""
        note.visibility = if (note.text.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * The settings sheet (owner, 2026-12-19, of the flat list: "so cluttered and just looks
     * confusing"): three tabs, each short enough to show whole in landscape. The first is the
     * mode's own (Video, or Photo in Photo mode), then Picture (what the image is made of) and App.
     * A row is a name with one track of its values; what opens or does something is a plain list
     * row under a hairline, the rarely used ones last in App. The mode switch isn't repeated here:
     * it's on the screen beside the sheet.
     */
    private fun buildTabbedSettings(): View {
        class Page {
            val content = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            /** Scrolls only where a screen is too short for the tab (fading at the edges, as the old sheet). */
            val scroll = FadingScroll(a).apply {
                isVerticalScrollBarEnabled = false
                visibility = View.GONE
                addView(content)
            }
        }
        val video = Page()
        val photo = Page()
        val picture = Page()
        val app = Page()
        var into = video.content
        val inset = a.dp(10)

        fun <T> choice(label: String, pro: Boolean, options: List<Pair<String, T>>, current: () -> T,
                       offered: ((T) -> Boolean)? = null, usable: ((T) -> Boolean)? = null, note: TextView? = null,
                       pick: (T) -> Unit): View {
            val (seg, mark) = kit.track(options.map { it.first }) { i -> pick(options[i].second) }
            val r = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(inset, a.dp(3), inset, a.dp(3))
                addView(kit.label(label, 13f).apply {
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = a.dp(8) })
                addView(seg)
            }
            into.addView(r)
            if (pro) proSettings += r
            note?.let {
                it.setPadding(inset, 0, inset, a.dp(4))
                into.addView(it)
            }
            settingsRows += {
                offered?.let { show -> options.forEachIndexed { i, o -> seg.getChildAt(i).visibility = if (show(o.second)) View.VISIBLE else View.GONE } }
                usable?.let { can ->
                    options.forEachIndexed { i, o ->
                        seg.getChildAt(i).isEnabled = can(o.second)
                        seg.getChildAt(i).alpha = if (can(o.second)) 1f else 0.4f
                    }
                }
                // Nothing lit where no option can be used (Colour NR with the colour clean-up off);
                // [current] runs either way: it also shows or hides the row's note.
                val now = current()
                mark(if (usable != null && options.none { usable(it.second) }) -1 else options.indexOfFirst { it.second == now })
            }
            return r
        }
        /** A hairline between a tab's options and its actions. */
        fun divider(pro: Boolean) {
            val line = View(a).apply { setBackgroundColor(0x1FFFFFFF) }
            into.addView(line, LinearLayout.LayoutParams(MATCH_PARENT, maxOf(1, a.dp(1) / 2)).apply { setMargins(inset, a.dp(6), inset, a.dp(4)) })
            if (pro) proSettings += line
        }
        fun action(pro: Boolean, text: String, run: () -> Unit) {
            val r = kit.action(text, run)
            into.addView(r)
            if (pro) proSettings += r
        }
        fun frame() {
            choice("Frame", false, CameraActivity.FrameAspect.entries.map { it.label to it }, { a.aspect }) { a.setAspect(it) }
            val note = kit.label("", 11f, dim = true)
            choice("Viewfinder", false, listOf("Fit" to false, "Fill" to true), { viewFillNote(note); a.viewFill }, note = note) { a.setViewFill(it) }
        }

        // Video.
        val resNote = kit.label("", 11f, dim = true)
        choice("Resolution", false, listOf("4K open gate" to false, "2K superpixel" to true), {
            val limit = a.fourKLimit()
            resNote.text = when {
                !a.twoKOffered() -> "This lens has a small sensor: it records all of it, ${a.camera?.info?.size?.let { "${it.width}×${it.height}" }}."
                limit == null -> ""
                !a.fourKOffered() -> "This phone's video encoder takes ${limit.first}×${limit.second} at most here: 2K superpixel " +
                    "records that with a quarter of the work, so it's used instead of 4K."
                a.limitedByHeat() -> "4K records at ${limit.first}×${limit.second} while the phone is this warm: at full size its video encoder falls behind."
                else -> "4K records at ${limit.first}×${limit.second} on this phone (its video encoder's limit)."
            }
            resNote.visibility = if (resNote.text.isEmpty()) View.GONE else View.VISIBLE
            a.effectiveSuperpixel()
        }, usable = { if (it) a.twoKOffered() else a.fourKOffered() }, note = resNote) { a.setSuperpixel(it) }
        // Where the picture comes from (the ISP source, feedback item 114): as in the flat list.
        val sourceNote = kit.label("", 11f, dim = true)
        choice("Source", true, CameraActivity.Source.entries.map { it.label to it }, {
            sourceNote.text = when {
                !a.ispOffered() -> "ISP needs the camera's own 10-bit HLG video, which this lens doesn't offer."
                a.source == CameraActivity.Source.ISP -> "The camera's own 10-bit video with your log and look on top: little work for the phone, " +
                    "but its noise reduction, sharpening and tone are in the picture. Exposure and focus are automatic (EV and the locks work)."
                else -> ""
            }
            sourceNote.visibility = if (sourceNote.text.isEmpty() || a.simple) View.GONE else View.VISIBLE
            a.source
        }, usable = { it == CameraActivity.Source.RAW || a.ispOffered() }, note = sourceNote) { a.setSource(it) }
        // How much of the phone's own look the ISP source keeps: as in the flat list.
        val ispLookNote = kit.label("", 11f, dim = true)
        ispRows += choice("ISP picture", true, CameraActivity.IspLook.entries.map { it.label to it }, {
            ispLookNote.text = if (a.source == CameraActivity.Source.ISP) "Natural: the phone's sharpening off, its noise reduction at the least, its colour boost down. " +
                    "Clean keeps the full noise reduction. Phone's own is the camera's look as it comes." else ""
            ispLookNote.visibility = if (ispLookNote.text.isEmpty() || a.simple) View.GONE else View.VISIBLE
            a.ispLook
        }, usable = { a.source == CameraActivity.Source.ISP }, note = ispLookNote) { a.setIspLook(it) }
        frame()
        choice("Frame rate", false, listOf("24" to 24, "25" to 25, "30" to 30), { a.capture.fps }) { a.setFps(it) }
        val codecNote = kit.label("", 11f, dim = true)
        choice("Codec", true, VideoCodec.entries.map { it.label to it }, {
            codecNote.text = if (a.codec != a.effectiveCodec()) "This phone can't record 10-bit: it records ${a.effectiveCodec().label}." else ""
            codecNote.visibility = if (codecNote.text.isEmpty() || a.simple) View.GONE else View.VISIBLE
            a.effectiveCodec()
        }, usable = { a.codecOffered(it) }, note = codecNote) { a.setCodec(it) }
        choice("Bitrate (Mbps)", true, (CameraActivity.BITRATES_2K + CameraActivity.BITRATES_4K).distinct().sorted().map { "$it" to it },
            { a.bitrateMbps }, offered = { it in a.bitrateOptions() }) { a.setBitrate(it) }
        choice("Audio", false, listOf("On" to true, "Off" to false), { a.audioOn }) { if (it != a.audioOn) a.toggleAudio() }

        // Photo (in the first tab's place in Photo mode).
        into = photo.content
        choice("Format", false, listOf("JPEG" to false, "JPEG + RAW" to true), { a.photoRaw }) { a.setPhotoRaw(it) }
        frame()
        choice("Colour NR", false, listOf("Off" to 0, "Low" to 1, "Normal" to 2, "High" to 3), { a.photoNr }) { a.setPhotoNr(it) }

        // Picture. Photos always get the full clean-up (Renderer.takePhoto), so its rows are video's.
        into = picture.content
        videoRows += choice("Record", true, listOf("Look" to true, "Log" to false), { a.bakeLut }) { a.setBake(it) }
        choice("Log profile", true, LogProfile.entries.map { it.label to it }, { a.profile }) { a.setProfile(it) }
        videoRows += choice("Clean-up", true, listOf("Off" to 0, "Pixels" to 1, "+ Colour" to 2, "+ Colour+" to 3), { a.cleanup }) { a.setCleanup(it) }
        // It's the colour clean-up's: greyed out while Clean-up is Off or Pixels.
        videoRows += choice("Colour NR", true, listOf("Quality" to false, "Fast" to true), { a.nrFast }, usable = { a.cleanup >= 2 }) { a.setNrFast(it) }
        // How readily EVO darkens the picture to hold bright surfaces (the chip by eDR switches it on).
        choice("EVO", false, listOf("Gentle" to 0, "Balanced" to 1, "Strong" to 2, "Extra" to 3), { a.evoStrength }) { a.setEvoStrength(it) }
        // Looks that jump between neighbouring colours (LutSoften): as made, or with the jumps spread
        // out. As in the flat list; the tabbed sheet had lost it in the merge (found at 1.0).
        choice("Hard looks", false, listOf("As made" to false, "Softened" to true), { a.lutSoften }) { a.setLutSoften(it) }
        divider(true)
        action(true, "Import .cube LUT") { a.pickLut() }
        action(true, "Edit look / make LUT") { a.openLookEditor() }

        // App.
        into = app.content
        // Zooming past the next lens's field of view switches to it (in a clip too), or stays on this lens.
        choice("Zoom changes lens", false, listOf("On" to true, "Off" to false), { a.zoomLens }) { a.setZoomLens(it) }
        choice("Haptics", false, listOf("On" to true, "Off" to false), { a.haptics }) { a.setHaptics(it) }
        // The text over the image (Simple has none, only warnings and messages).
        choice("Info on screen", true, CameraActivity.InfoLevel.entries.map { it.label to it }, { a.infoLevel }) { a.setInfoLevel(it) }
        choice("Layout", false, listOf("Glass" to false, "Classic" to true), { a.classicUi }) { a.setClassicUi(it) }
        divider(false)
        action(false, "Gallery") { a.openGallery() }
        action(false, "Lenses") { a.showLensMenu(settingsChip) }
        divider(false)
        action(false, "Rescan lenses") { toggle(settingsSheet); a.rescanLenses() }
        action(false, "Send diagnostics") { a.sendDiagnostics() }
        action(false, "Check for updates") { com.authrec.Updates.check(a, heldTurn) }
        action(false, "About & licences") { com.authrec.About.show(a, kit, heldTurn) }
        into.addView(kit.label("AuthRec ${a.packageManager.getPackageInfo(a.packageName, 0).versionName}", 11f, dim = true).apply {
            setPadding(inset, a.dp(6), inset, a.dp(2))
        })

        val pager = SheetPager(a)
        listOf(video, photo, picture, app).forEach { pager.addView(it.scroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        fun pageOf(tab: Int) = when (tab) {
            0 -> if (a.photo) photo else video
            1 -> picture
            else -> app
        }
        var tab = lastSettingsTab
        lateinit var markTab: (Int) -> Unit
        val (tabs, mark) = kit.track(listOf("Video", "Picture", "App"), tabs = true) { i ->
            val from = tab
            tab = i
            lastSettingsTab = i
            markTab(i)
            pager.show(pageOf(i).scroll, Integer.signum(i - from), animate = true)
        }
        markTab = mark
        val first = tabs.getChildAt(0) as TextView
        settingsSync = {
            val name = if (a.photo) "Photo" else "Video"
            if (first.text.toString() != name) first.text = name
            markTab(tab)
            // The mode changed under the open sheet (its switch is beside it): Video's rows fade to Photo's.
            pager.show(pageOf(tab).scroll, 0, animate = settingsSheet.visibility == View.VISIBLE)
        }
        settingsOpened = { listOf(video, photo, picture, app).forEach { it.scroll.scrollTo(0, 0) } }

        val close = kit.label("✕", 13f).apply {
            gravity = Gravity.CENTER
            contentDescription = "Close settings"
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Glass.TRACK)
            }
            setOnClickListener { toggle(settingsSheet) }
            UiKit.pressAnimation(this)
        }
        val header = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tabs)
            addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
            addView(close, LinearLayout.LayoutParams(a.dp(36), a.dp(36)))
        }
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(a.dp(24).toFloat(), solid = true).apply { baseColor = 0x99101418.toInt() }
            setPadding(a.dp(10), a.dp(10), a.dp(10), a.dp(10))
            visibility = View.GONE
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = a.dp(6) })
            addView(pager, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    /** The flat sheet the tabbed one replaced, kept to compare (adb `settingssheet=0`); to go with the switch. */
    private fun buildSettings(): View {
        val content = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        fun row(label: String, pro: Boolean, control: View): View {
            val r = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, a.dp(3), 0, a.dp(3))
                addView(kit.label(label, 13f).apply { minWidth = a.dp(96) })
                addView(control)
            }
            settingsLines += r
            content.addView(r)
            if (pro) proSettings += r
            return r
        }
        /** [offered]: which options show right now (the rest hide), e.g. bitrates per resolution. */
        /** [offered]: options shown; [usable]: options shown but greyed out where this phone can't. */
        fun <T> choice(label: String, pro: Boolean, options: List<Pair<String, T>>, current: () -> T,
                       offered: ((T) -> Boolean)? = null, usable: ((T) -> Boolean)? = null, note: TextView? = null,
                       pick: (T) -> Unit): View {
            val (seg, mark) = kit.segmented(options.map { it.first }) { i -> pick(options[i].second) }
            val r = row(label, pro, seg)
            // Its own visibility (shown only when it has something to say), so not in proSettings.
            note?.let { content.addView(it) }
            settingsRows += {
                offered?.let { show -> options.forEachIndexed { i, o -> seg.getChildAt(i).visibility = if (show(o.second)) View.VISIBLE else View.GONE } }
                usable?.let { can ->
                    options.forEachIndexed { i, o ->
                        seg.getChildAt(i).isEnabled = can(o.second)
                        seg.getChildAt(i).alpha = if (can(o.second)) 1f else 0.4f
                    }
                }
                // Nothing lit where no option can be used (Colour NR with the colour clean-up off);
                // [current] runs either way: it also shows or hides the row's note.
                val now = current()
                mark(if (usable != null && options.none { usable(it.second) }) -1 else options.indexOfFirst { it.second == now })
            }
            return r
        }
        // Fixed above the rows, which scroll beneath it.
        val header = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title("Settings"), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(kit.button("✕") { toggle(settingsSheet) })
        }
        choice("Mode", false, listOf("Simple" to 0, "Pro" to 1, "Photo" to 2), { a.modeIndex }) { a.setModeIndex(it) }
        photoRows += choice("Photo", false, listOf("JPEG" to false, "JPEG + RAW" to true), { a.photoRaw }) { a.setPhotoRaw(it) }
        photoRows += choice("Colour NR", false, listOf("Off" to 0, "Low" to 1, "Normal" to 2, "High" to 3), { a.photoNr }) { a.setPhotoNr(it) }
        val resNote = kit.label("", 11f, dim = true)
        videoRows += resNote
        videoRows += choice("Resolution", false, listOf("4K open gate" to false, "2K superpixel" to true), {
            val limit = a.fourKLimit()
            resNote.text = when {
                !a.twoKOffered() -> "This lens has a small sensor: it records all of it, ${a.camera?.info?.size?.let { "${it.width}×${it.height}" }}."
                limit == null -> ""
                !a.fourKOffered() -> "This phone's video encoder takes ${limit.first}×${limit.second} at most here: 2K superpixel " +
                    "records that with a quarter of the work, so it's used instead of 4K."
                a.limitedByHeat() -> "4K records at ${limit.first}×${limit.second} while the phone is this warm: at full size its video encoder falls behind."
                else -> "4K records at ${limit.first}×${limit.second} on this phone (its video encoder's limit)."
            }
            resNote.visibility = if (resNote.text.isEmpty()) View.GONE else View.VISIBLE
            a.effectiveSuperpixel()
        }, usable = { if (it) a.twoKOffered() else a.fourKOffered() }, note = resNote) { a.setSuperpixel(it) }
        val sourceNote = kit.label("", 11f, dim = true)
        videoRows += sourceNote
        videoRows += choice("Source", true, CameraActivity.Source.entries.map { it.label to it }, {
            sourceNote.text = when {
                !a.ispOffered() -> "ISP needs the camera's own 10-bit HLG video, which this lens doesn't offer."
                a.source == CameraActivity.Source.ISP -> "The camera's own 10-bit video with your log and look on top: little work for the phone, " +
                    "but its noise reduction, sharpening and tone are in the picture. Exposure and focus are automatic (EV and the locks work)."
                else -> ""
            }
            sourceNote.visibility = if (sourceNote.text.isEmpty() || a.simple) View.GONE else View.VISIBLE
            a.source
        }, usable = { it == CameraActivity.Source.RAW || a.ispOffered() }, note = sourceNote) { a.setSource(it) }
        val ispLookNote = kit.label("", 11f, dim = true)
        videoRows += ispLookNote
        ispRows += choice("ISP picture", true, CameraActivity.IspLook.entries.map { it.label to it }, {
            ispLookNote.text = if (a.source == CameraActivity.Source.ISP) "Natural: the phone's sharpening off, its noise reduction at the least, its colour boost down. " +
                    "Clean keeps the full noise reduction. Phone's own is the camera's look as it comes." else ""
            ispLookNote.visibility = if (ispLookNote.text.isEmpty() || a.simple) View.GONE else View.VISIBLE
            a.ispLook
        }, usable = { a.source == CameraActivity.Source.ISP }, note = ispLookNote) { a.setIspLook(it) }
        choice("Frame", false, CameraActivity.FrameAspect.entries.map { it.label to it }, { a.aspect }) { a.setAspect(it) }
        val viewNote = kit.label("", 11f, dim = true)
        choice("Viewfinder", false, listOf("Fit" to false, "Fill" to true), { viewFillNote(viewNote); a.viewFill }, note = viewNote) { a.setViewFill(it) }
        videoRows += choice("Frame rate", false, listOf("24" to 24, "25" to 25, "30" to 30), { a.capture.fps }) { a.setFps(it) }
        val codecNote = kit.label("", 11f, dim = true)
        videoRows += codecNote
        videoRows += choice("Codec", true, VideoCodec.entries.map { it.label to it }, {
            codecNote.text = if (a.codec != a.effectiveCodec()) "This phone can't record 10-bit: it records ${a.effectiveCodec().label}." else ""
            codecNote.visibility = if (codecNote.text.isEmpty() || a.simple) View.GONE else View.VISIBLE
            a.effectiveCodec()
        }, usable = { a.codecOffered(it) }, note = codecNote) { a.setCodec(it) }
        videoRows += choice("Bitrate (Mbps)", true, (CameraActivity.BITRATES_2K + CameraActivity.BITRATES_4K).distinct().sorted().map { "$it" to it },
            { a.bitrateMbps }, offered = { it in a.bitrateOptions() }) { a.setBitrate(it) }
        videoRows += choice("Record", true, listOf("Look" to true, "Log" to false), { a.bakeLut }) { a.setBake(it) }
        choice("Log profile", true, LogProfile.entries.map { it.label to it }, { a.profile }) { a.setProfile(it) }
        // Photos always get the full clean-up (Renderer.takePhoto).
        videoRows += choice("Clean-up", true, listOf("Off" to 0, "Pixels" to 1, "+ Colour" to 2, "+ Colour+" to 3), { a.cleanup }) { a.setCleanup(it) }
        // Quality: the history checked against each pixel's neighbours (best against trails, the
        // GPU's heaviest pass gets ~7 ms more at 4K); Fast: against the pixel's own noise.
        // It's the colour clean-up's: greyed out while Clean-up is Off or Pixels.
        videoRows += choice("Colour NR", true, listOf("Quality" to false, "Fast" to true), { a.nrFast }, usable = { a.cleanup >= 2 }) { a.setNrFast(it) }
        videoRows += choice("Audio", false, listOf("On" to true, "Off" to false), { a.audioOn }) { if (it != a.audioOn) a.toggleAudio() }
        // How readily EVO darkens the picture to hold bright surfaces (the chip by eDR switches it on).
        choice("EVO", false, listOf("Gentle" to 0, "Balanced" to 1, "Strong" to 2, "Extra" to 3), { a.evoStrength }) { a.setEvoStrength(it) }
        // Looks that jump between neighbouring colours (LutSoften): as made, or with the jumps spread out.
        choice("Hard looks", false, listOf("As made" to false, "Softened" to true), { a.lutSoften }) { a.setLutSoften(it) }
        choice("Zoom changes lens", false, listOf("On" to true, "Off" to false), { a.zoomLens }) { a.setZoomLens(it) }
        choice("Haptics", false, listOf("On" to true, "Off" to false), { a.haptics }) { a.setHaptics(it) }
        // The text over the image (Simple has none, only warnings and messages).
        choice("Info on screen", true, CameraActivity.InfoLevel.entries.map { it.label to it }, { a.infoLevel }) { a.setInfoLevel(it) }
        choice("Layout", false, listOf("Glass" to false, "Classic" to true), { a.classicUi }) { a.setClassicUi(it) }
        fun buttons(pro: Boolean, vararg items: Pair<String, () -> Unit>) {
            val r = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, a.dp(8), 0, 0)
                items.forEach { (t, f) ->
                    addView(kit.button(t) { f() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(8) })
                }
            }
            content.addView(r)
            if (pro) proSettings += r
        }
        buttons(true, "Import .cube LUT…" to { a.pickLut() }, "Edit look / make LUT…" to { a.openLookEditor() })
        buttons(false, "Gallery…" to { a.openGallery() }, "About & licences" to { com.authrec.About.show(a, kit, heldTurn) })
        buttons(false, "Lenses…" to { a.showLensMenu(settingsChip) }, "Rescan lenses" to { toggle(settingsSheet); a.rescanLenses() })
        // On its own row: as a third button it wrapped onto two lines in the upright sheet (QA, 2026-11-13).
        buttons(false, "Send diagnostics…" to { a.sendDiagnostics() })
        buttons(false, "Check for updates…" to { com.authrec.Updates.check(a, heldTurn) })
        content.addView(kit.label("AuthRec ${a.packageManager.getPackageInfo(a.packageName, 0).versionName}", 11f, dim = true).apply {
            setPadding(0, a.dp(12), 0, a.dp(10))
        })
        // Rows fade out towards the sheet's edges instead of being cut by a straight line just
        // under its rounded rim (owner: scrolled rows looked clipped, poking past the corners).
        val rows = FadingScroll(a).apply {
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        settingsScroll = rows
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(a.dp(24).toFloat(), solid = true).apply { baseColor = 0x99101418.toInt() }
            setPadding(a.dp(SHEET_PAD_DP), a.dp(10), a.dp(SHEET_PAD_DP), a.dp(6))
            visibility = View.GONE
            addView(header)
            addView(rows, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    // ---- Lenses ----

    /** "3x (backup AF)" → "3×"; a lens told apart by its megapixels ("1x 2MP") → "2MP". */
    private fun lensChipText(label: String) = label.split(" ").let { parts -> parts.firstOrNull { it.endsWith("MP") } ?: parts[0] }.replace("x", "×")

    /** A tap on a lens: that lens; on the one in use while zoomed: back to its whole frame. */
    private fun lensChipTapped(i: Int) {
        if (i != a.lensIndex) a.switchLens(i) else if (a.zoom > 1.005f) a.setZoom(1f)
    }

    /**
     * A drag that starts on a lens chip zooms: along the chips (up in landscape, towards the end
     * of the row upright), a doubling every 90 dp, with the zoom ruler up beside the track until
     * shortly after the finger lifts. In landscape towards the picture zooms in as well: the track
     * is at the screen's top, where a drag up soon runs out of glass (four lenses, 15 Ultra: 1×
     * to 1.2× from the upper row). Whichever way a drag sets out, it keeps to. A touch that stays
     * put is still the chip's tap or long press.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun zoomDrag(chip: View) {
        var startX = 0f
        var startY = 0f
        var last = 0f
        var dragging = false
        var sideways = false
        val slop = android.view.ViewConfiguration.get(a).scaledTouchSlop
        chip.setOnTouchListener { v, e ->
            // The finger's travel towards more zoom, in screen pixels (raw: the chip itself may be turned).
            fun along() = if (upright) e.rawX - startX else if (sideways) startX - e.rawX else startY - e.rawY
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX
                    startY = e.rawY
                    last = 0f
                    dragging = false
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(70).start()
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!dragging) sideways = abs(e.rawX - startX) > abs(e.rawY - startY)
                    val d = along()
                    if (!dragging && kotlin.math.abs(d) > slop) {
                        dragging = true
                        last = d
                        v.cancelLongPress()
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        fadeRuler(true)
                    }
                    if (dragging) {
                        zoomBy(Math.pow(2.0, ((d - last) / a.dp(90)).toDouble()).toFloat())
                        last = d
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                    if (dragging) zoomRuler.postDelayed(hideRuler, RULER_HOLD_MS)
                }
            }
            // A drag keeps the touch from becoming the chip's click.
            dragging
        }
    }

    override fun onZoom() {
        val fake = fakeLensLabels
        lensChips.forEach { (i, chip) ->
            val text = when {
                fake != null -> if (i == fakeLens && fakeZoom > 1.005f) zoomText(fakeTotal()) else lensChipText(fake.getOrNull(-1 - i) ?: return@forEach)
                i == a.lensIndex && a.zoom > 1.005f -> a.zoomLabel()
                else -> lensChipText(a.lenses.getOrNull(i)?.label ?: return@forEach)
            }
            if (chip.text != text) chip.text = text
        }
        if (zoomRuler.visibility == View.VISIBLE || rulerFade?.isRunning == true) updateRuler()
    }

    private fun zoomBy(factor: Float) = if (fakeLensLabels != null) fakeZoomBy(factor) else a.zoomBy(factor)

    /** "2.6x" → 2.6, as [CameraActivity.lensFactor] reads a lens's label. */
    private fun factorOf(label: String) = label.substringBefore('x').trim().toFloatOrNull()?.takeIf { it > 0f } ?: 1f

    private fun zoomText(total: Float) = (if (total >= 9.95f) "%.0f×" else "%.1f×").format(java.util.Locale.US, total)

    private fun fakeTotal() = factorOf(fakeLensLabels?.getOrNull(-1 - fakeLens) ?: "1x") * fakeZoom

    /**
     * adb fakelenses: a drag zooms the drawn lenses as the camera would, handing over to the
     * longest lens the zoom has reached (no camera changes), so the ruler can be looked at anywhere.
     */
    private fun fakeZoomBy(factor: Float) {
        val factors = fakeLensLabels?.map { factorOf(it) } ?: return
        val total = (fakeTotal() * factor).coerceIn(factors.min(), factors.max() * CameraActivity.MAX_ZOOM)
        val i = factors.indices.filter { factors[it] <= total * 1.0001f }.maxByOrNull { factors[it] } ?: factors.indices.minBy { factors[it] }
        fakeLens = -1 - i
        fakeZoom = total / factors[i]
        lensColumn.select(lensChips[fakeLens])
        onZoom()
    }

    /** The ruler fades in as a drag starts and out [RULER_HOLD_MS] after it ends (quicker when a touch sends it off). */
    private fun fadeRuler(show: Boolean, ms: Long = if (show) 140 else 280) {
        zoomRuler.removeCallbacks(hideRuler)
        // Upright the Looks sheet (or a tall settings tab) reaches down over the ruler's place: no
        // ruler under it; the zoom still works and the chip under the finger shows it.
        if (show && upright && (lookSheet.visibility == View.VISIBLE || settingsSheet.visibility == View.VISIBLE)) return
        // The control under the ruler is about to leave: no lens change until the camera has drawn
        // without its glass ([setRulerShown]).
        if (show && !rulerUp) a.holdLensChange(RULER_GLASS_MS)
        rulerUp = show
        zoomRuler.grabbable = show
        val target = if (show) 1f else 0f
        if (rulerShown == target && rulerFade?.isRunning != true) {
            setRulerShown(target)
            return
        }
        if (show) updateRuler()
        rulerFade?.cancel()
        rulerFade = ValueAnimator.ofFloat(rulerShown, target).apply {
            duration = ms
            addUpdateListener { setRulerShown(it.animatedValue as Float) }
            start()
        }
    }

    /**
     * The ruler at [f] (0..1), and the control it lies over: the EV slider beside the track in
     * landscape (the readout sits over its top), upright the Pro bar along the image's foot; neither
     * is in use while a finger zooms, and a touch on what still shows of them sends the ruler off. That control leaves at once as the ruler comes,
     * its glass with it, and comes back with the ruler's fade-out. Faded out alongside the ruler, it
     * left its glass behind (owner, 2026-12-21: "the elements can overlap … reproducible when lens
     * is switching"): the GL glass changes only with the camera's next frame, and a lens change
     * leaves the old lens's last frame on the screen for most of a second, so a change in a drag's
     * first moments kept the Pro bar's capsules under the ruler. Hence also [RULER_GLASS_MS].
     */
    private fun setRulerShown(f: Float) {
        rulerShown = f
        zoomRuler.alpha = f
        val under = if (rulerUp) 0f else 1f - f
        a.exposureSlider.alpha = if (upright) 1f else under
        proBarScroll.alpha = if (upright) under else 1f
        zoomRuler.visibility = if (f > 0f) View.VISIBLE else View.GONE
    }

    private fun updateRuler() {
        if (fakeLensLabels != null) {
            val f = rulerMarks.map { it.first }
            val total = fakeTotal()
            // A 24 mm main lens, as most phones have.
            zoomRuler.set(total, 24f * total, f.minOrNull() ?: 1f, (f.maxOrNull() ?: 1f) * CameraActivity.MAX_ZOOM, rulerMarks)
            return
        }
        val cur = a.lenses.getOrNull(a.lensIndex) ?: return
        val own = a.lensFactor(cur)
        // With "Zoom changes lens" the drum runs over every back lens; else over this one's zoom only.
        val all = a.zoomLens && cur.zooms && rulerMarks.size > 1
        val from = if (all) rulerMarks.minOf { it.first } else own
        val to = (if (all) rulerMarks.maxOf { it.first } else own) * CameraActivity.MAX_ZOOM
        zoomRuler.set(a.zoomTotal(), a.zoomEquivMm(), from, to, if (cur.zooms) rulerMarks else emptyList())
    }

    private fun rebuildLenses() {
        val fake = fakeLensLabels
        val order = fake?.indices?.map { -1 - it } ?: a.lensOrder().filter { !a.lenses[it].front }
        val keys = fake?.map { "fake $it" } ?: order.map { a.lenses[it].sensorId }
        fun label(i: Int) = if (i < 0) fake!![-1 - i] else a.lenses[i].label
        fun pick(i: Int) {
            if (i < 0) { fakeLens = i; fakeZoom = 1f; update() } else lensChipTapped(i) // the lens in use while zoomed: back to its whole frame
        }
        if (keys == lensKeys && lensChips.size == order.size) {
            // A lens opened the other way it has (camera.LensRoutes) is another one in the list, and the same
            // to the controls: its chip stays, or a zoom drag that changed the lens would lose the chip under the finger.
            if (order != chipOrder) {
                val chips = chipOrder.map { lensChips.getValue(it) }
                lensChips.clear()
                order.forEachIndexed { n, i -> lensChips[i] = chips[n] }
                chipOrder = order
            }
            return
        }
        lensKeys = keys
        chipOrder = order
        lensColumn.reset()
        lensColumn.removeAllViews()
        lensChips.clear()
        rulerMarks = order.filter { it < 0 || a.lenses[it].zooms }.map { factorOf(label(it)) to lensChipText(label(it)) }
        val imgBottom = side + imageW  // upright: the image's lower edge
        if (order.isEmpty()) {
            lensColumn.background = null
            lensColumn.setPadding(0, 0, 0, 0)
            lensColumn.addView(kit.button("Lens") { a.showLensMenu(lensColumn) })
            if (upright) place(lensColumn, WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = imgBottom + a.dp(10))
            else place(lensColumn, rightColumnW, WRAP_CONTENT, Gravity.TOP or Gravity.END, top = lensTop)
            return
        }
        // One track with the lenses as its segments and the pill sliding between them (the
        // settings rows' control, top-level here: one glass shape instead of a chip per lens).
        // No gaps, so three fit one column above the record button now that it sits in the
        // middle: X14 131 dp of room, 15 Ultra 123. The room ends 16 dp above the button, so a
        // lens tap can't land on record. Segments under 36 dp (a fourth back lens) go two abreast.
        val pad = a.dp(3)
        val n = order.size
        val cols: Int
        val cellW: Int
        val cellH: Int
        if (upright) {
            // A row over the record button.
            cols = n
            cellW = minOf(a.dp(48), (screenH - a.dp(48) - 2 * pad) / n)
            cellH = a.dp(40)
        } else {
            val room = recTop - a.dp(16) - lensTop - 2 * pad
            cols = if (room / n >= a.dp(36)) 1 else 2
            cellW = minOf(a.dp(46), (rightColumnW - a.dp(8) - 2 * pad) / cols)
            cellH = minOf(a.dp(44), room / ((n + cols - 1) / cols))
        }
        lensColumn.orientation = if (upright) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        lensColumn.background = GlassDrawable((minOf(cellW, cellH) / 2 + pad).toFloat()).apply { baseColor = Glass.TRACK }
        lensColumn.setPadding(pad, pad, pad, pad)
        fun cell(i: Int) = TextView(a).apply {
            text = lensChipText(label(i))
            textSize = 13f
            setTextColor(Glass.TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setShadowLayer(3f, 0f, 1f, 0x80000000.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            val place = order.indexOf(i)
            setOnClickListener { pick(chipOrder[place]) }
            setOnLongClickListener { a.showLensMenu(it); true }
            UiKit.pressAnimation(this)
            zoomDrag(this)
            lensChips[i] = this
        }
        if (cols == 1 || upright) order.forEach { lensColumn.addView(cell(it), LinearLayout.LayoutParams(cellW, cellH)) }
        else order.chunked(cols).forEach { rowLenses ->
            lensColumn.addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                rowLenses.forEach { addView(cell(it), LinearLayout.LayoutParams(cellW, cellH)) }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        val trackW = cols * cellW + 2 * pad
        if (upright) {
            place(lensColumn, WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = imgBottom + a.dp(10))
        } else place(lensColumn, WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END, right = (rightColumnW - trackW) / 2, top = lensTop)

        // The zoom ruler, against the track on the side the thumb isn't: upright a row over it (on
        // the image's foot, where the Pro bar steps back), its mark over the track's middle; in
        // landscape a column on its left (over the EV slider's top, which steps back), its mark
        // level with the track's middle and its foot clear of the record button (the top may run
        // off the screen: the drum fades out there anyway).
        zoomRuler.vertical = !upright
        if (upright) {
            val h = a.dp(78)
            place(zoomRuler, minOf(screenH - a.dp(24), a.dp(340)), h, Gravity.TOP or Gravity.CENTER_HORIZONTAL, top = imgBottom + a.dp(9) - h)
        } else {
            val trackH = (n + cols - 1) / cols * cellH + 2 * pad
            val mid = lensTop + trackH / 2
            val half = recTop - a.dp(6) - mid
            place(zoomRuler, a.dp(78), 2 * half, Gravity.TOP or Gravity.END, right = (rightColumnW - trackW) / 2 + trackW + a.dp(2), top = mid - half)
        }
    }

    private fun flipCamera() {
        val current = a.lenses.getOrNull(a.lensIndex) ?: return
        val target = if (current.front) {
            a.lenses.indexOfFirst { it.key == lastBack }.takeIf { it >= 0 }
                ?: a.lenses.indexOfFirst { it.label == "1x" }.takeIf { it >= 0 }
                ?: a.lenses.indexOfFirst { !it.front }
        } else {
            a.lenses.indexOfFirst { it.front }
        }
        if (target >= 0 && target != a.lensIndex) a.switchLens(target)
    }

    // ---- State → controls ----

    override fun update() {
        // After this pass's layout: a panel that closed lays nothing out.
        controls.post { fadeCoveredInfo() }
        a.syncBack()
        val recording = a.recording
        val busy = recording || a.stopping || a.warmingUp || a.photoBusy
        recordButton.photo = a.photo
        recordButton.state = when {
            a.stopping || a.photoBusy -> RecordButton.State.SAVING
            a.warmingUp -> RecordButton.State.STARTING
            recording -> RecordButton.State.RECORDING
            else -> RecordButton.State.IDLE
        }
        updateRecPill()

        modeBox.select(modeButtons[a.modeIndex])
        modeBox.visibility = if (recording) View.INVISIBLE else View.VISIBLE // the REC pill sits there
        modeButtons.forEach { it.isEnabled = !busy }
        setLookCaption()
        kit.setOn(lookChip, lookSheet.visibility == View.VISIBLE)
        if (lookSheet.visibility == View.VISIBLE) {
            if (currentLookKey() != lookKey) rebuildLooks()
            lookMarks.forEach { (b, current) -> kit.setOn(b, current()) }
        }
        kit.setOn(edrChip, a.edrOn && a.edrAvailable())
        edrChip.isEnabled = a.edrAvailable()
        // The lit chip says "on", in Simple and Pro alike.
        edrChip.contentDescription = if (a.edrOn) "eDR, on" else "eDR, off"
        updateEvoChip()
        kit.setOn(adjustChip, adjustPanel.visibility == View.VISIBLE)
        resChip.text = if (!a.twoKOffered()) "Full" else if (a.effectiveSuperpixel()) "2K" else "4K"
        // Beside the image its place is kept in Pro and Photo, so the chips above it don't move
        // when the mode changes (they jumped half a chip: QA, 2026-11-13).
        resChip.visibility = if (a.simple) View.VISIBLE else if (upright) View.GONE else View.INVISIBLE
        resChip.isEnabled = !busy && a.fourKOffered() && a.twoKOffered()
        settingsChip.isEnabled = !busy
        kit.setOn(settingsChip, settingsSheet.visibility == View.VISIBLE)
        if (busy && settingsSheet.visibility == View.VISIBLE) settingsSheet.visibility = View.GONE

        rebuildLenses()
        val current = a.lenses.getOrNull(a.lensIndex)
        if (current != null && !current.front) lastBack = current.key
        // While recording the lenses stay live: the zoom drag, and a lens change inside the clip.
        lensChips.values.forEach {
            it.isEnabled = (!busy || recording) && !a.scanning
            it.alpha = if (it.isEnabled) 1f else 0.45f
        }
        // The accent pill rides from the old lens to the new one (none on the front camera).
        lensColumn.select(lensChips[if (fakeLensLabels != null) fakeLens else a.lensIndex])
        onZoom()
        flipButton.visibility = if (a.lenses.any { it.front } && !recording) View.VISIBLE else View.GONE
        kit.setOn(flipButton, current?.front == true)
        pauseButton.visibility = if (recording) View.VISIBLE else View.GONE
        pauseButton.isEnabled = !a.stopping
        kit.setOn(pauseButton, a.paused)
        pauseButton.contentDescription = if (a.paused) "Resume recording" else "Pause recording"
        pauseButton.invalidate()
        snapButton.visibility = if (recording && !a.warmingUp) View.VISIBLE else View.GONE
        snapButton.isEnabled = !a.snapBusy && !a.stopping
        snapButton.alpha = if (snapButton.isEnabled) 1f else 0.5f
        flipButton.isEnabled = !busy && !a.scanning
        // Snap has its place during a clip. (Not dimmed for a photo's burst: it would blink at every shot.)
        galleryButton.visibility = if (recording) View.GONE else View.VISIBLE
        galleryButton.isEnabled = !busy && !a.scanning
        galleryButton.alpha = if (galleryButton.isEnabled || a.photoBusy) 1f else 0.5f
        mirrorButton.visibility = if (current?.front == true) View.VISIBLE else View.GONE
        kit.setOn(mirrorButton, a.mirrorFront)
        mirrorButton.isEnabled = !busy
        torchButton.visibility = if (current?.front != true && a.torchAvailable()) View.VISIBLE else View.GONE
        kit.setOn(torchButton, a.capture.torch)
        torchButton.contentDescription = if (a.capture.torch) "Torch on" else "Torch off"
        torchButton.invalidate()

        // Pro bar.
        val pro = !a.simple
        val sheetOpen = settingsSheet.visibility == View.VISIBLE || lookSheet.visibility == View.VISIBLE
        proBar.visibility = if (pro && !sheetOpen) View.VISIBLE else View.GONE
        // The info line sits behind the sheet's rows and showed through its glass.
        // (Upright, Adjust reaches the top of the image, where the stats line is.)
        a.info.visibility = if (sheetOpen || (upright && adjustPanel.visibility == View.VISIBLE)) View.INVISIBLE else View.VISIBLE
        // So did a hint that was up, and in landscape it stuck out from under the Looks sheet: it
        // waits out of sight (its time still running) and is back when the sheet closes.
        if (hint.visibility != View.GONE && (hint.visibility == View.INVISIBLE) != sheetOpen) {
            hint.visibility = if (sheetOpen) View.INVISIBLE else View.VISIBLE
            if (!sheetOpen) hint.post { settleHint(fresh = false) }
        }
        // The focus bar sits where the panels open, and showed through them (QA, 2026-11-13): it
        // waits while one is open. ([CameraActivity.updateUi] shows it; this runs after, and on its own.)
        a.focusBar.visibility = if (a.manualFocus && panels.none { it.visibility == View.VISIBLE }) View.VISIBLE else View.GONE
        // Upright the EV slider runs down the image, where the panels open.
        a.exposureSlider.visibility = if (upright && panels.any { it.visibility == View.VISIBLE }) View.INVISIBLE else View.VISIBLE
        if (!pro) listOf(aePanel, isoPanel, shutterPanel, wbPanel, fpsPanel).forEach { it.visibility = View.GONE }
        val ae = a.capture.ae
        setCaption(aeChip, when (ae) {
            AeMode.AUTO -> "Auto"
            AeMode.PRIORITY -> "Priority"
            AeMode.LOCKED -> "Locked"
            AeMode.MANUAL -> "Manual"
        })
        aeRow.second(aeModes.indexOf(ae))
        limitsButton.visibility = if (ae == AeMode.PRIORITY) View.VISIBLE else View.GONE
        val limitsOpen = ae == AeMode.PRIORITY && a.priorityPanelOpen
        limitsBox.set(limitsOpen, animate = aePanel.visibility == View.VISIBLE)
        aeNote.set(!limitsOpen, animate = aePanel.visibility == View.VISIBLE)
        kit.setOn(limitsButton, limitsOpen)
        syncLimits()
        updateExposureValues()
        setCaption(wbChip, (if (a.capture.awbLock) "Locked" else "Auto") + if (a.wbWarmth != 0 || a.wbTint != 0) " ±" else "")
        wbRow.second(if (a.capture.awbLock) 1 else 0)
        warmthLabel.text = "Warmth %+d".format(a.wbWarmth)
        tintLabel.text = "Tint %+d".format(a.wbTint)
        if (warmthBar.progress != a.wbWarmth + 100) warmthBar.progress = a.wbWarmth + 100
        if (tintBar.progress != a.wbTint + 100) tintBar.progress = a.wbTint + 100
        // On a lens without focus (the X14's 0.6x) it stays, dimmed: gone, the row closed up and moved
        // while the picture, held for the lens change, still had the old row's glass in it (owner,
        // 2026-12-21: "the pills overlay eachother for a frame or two").
        val focuses = a.hasAfLens()
        setCaption(focusChip, if (focuses) a.afLabel().removePrefix("AF: ").let { if (it == "MF") "Manual" else it } else "Fixed")
        focusChip.isEnabled = focuses
        focusChip.alpha = if (focuses) 1f else 0.45f
        kit.setOn(focusChip, focuses && a.capture.af == AfMode.MANUAL)
        setCaption(fpsChip, "${a.capture.fps}")
        fpsChip.visibility = if (a.photo) View.GONE else View.VISIBLE
        fpsRow.second(fpsOptions.indexOf(a.capture.fps))
        fpsChip.isEnabled = !busy
        setCaption(resetChip, "All auto")
        resetChip.isEnabled = !a.captureAtDefaults()
        resetChip.alpha = if (resetChip.isEnabled) 1f else 0.45f
        listOf(aeChip to aePanel, isoChip to isoPanel, shutterChip to shutterPanel, wbChip to wbPanel, fpsChip to fpsPanel)
            .forEach { (chip, panel) -> if (chip !== focusChip) kit.setOn(chip, panel.visibility == View.VISIBLE) }

        // Adjust.
        curveBox.visibility = if (pro) View.VISIBLE else View.GONE
        curve.set(a.edrHighlights, a.edrShadows)
        curve.active = a.edrOn
        edrSwitch.second(if (a.edrOn) 1 else 0)
        strengthLabel.text = "LUT strength ${a.lutStrength}%"
        saturationLabel.text = "Saturation ${a.saturationPct}%"
        vibranceLabel.text = "Vibrance %+d".format(a.vibrancePct)
        adjWarmthLabel.text = "Warmth %+d".format(a.wbWarmth)
        adjTintLabel.text = "Tint %+d".format(a.wbTint)
        photoDials.visibility = if (a.simple) View.GONE else View.VISIBLE
        textureLabel.text = "Texture %+d".format(a.photoTexture)
        clarityLabel.text = "Clarity %+d".format(a.photoClarity)
        dehazeLabel.text = "Dehaze %+d".format(a.photoDehaze)
        fun sync(bar: SeekBar, p: Int) { if (bar.progress != p) bar.progress = p }
        sync(strengthBar, a.lutStrength)
        sync(saturationBar, a.saturationPct)
        sync(vibranceBar, a.vibrancePct + 100)
        sync(adjWarmthBar, a.wbWarmth + 100)
        sync(adjTintBar, a.wbTint + 100)
        sync(textureBar, a.photoTexture + 100)
        sync(clarityBar, a.photoClarity + 100)
        sync(dehazeBar, a.photoDehaze + 100)

        // Settings.
        settingsSync()
        settingsRows.forEach { it() }
        proSettings.forEach { it.visibility = if (pro) View.VISIBLE else View.GONE }
        // After the rows' own updates (the resolution note shows itself when it has something to say).
        if (a.photo) videoRows.forEach { it.visibility = View.GONE }
        else videoRows.forEach { if (it is LinearLayout && it !in proSettings) it.visibility = View.VISIBLE }
        photoRows.forEach { it.visibility = if (a.photo) View.VISIBLE else View.GONE }
        ispRows.forEach { it.visibility = if (pro && !a.photo && a.source == CameraActivity.Source.ISP) View.VISIBLE else View.GONE }
    }

    /** ISO / shutter chips and dials: the camera's own values while auto exposure runs. */
    /** The camera's ISO and shutter as last shown: kept until a lens just opened reports its own. */
    private var meteredIso: Int? = null
    private var meteredNs: Long? = null

    private fun updateExposureValues() {
        val manual = a.capture.ae == AeMode.MANUAL
        // (Before a lens's first frame there is no metadata: the row showed Manual's stored values,
        // "400" and "1/60", as if metered.)
        a.metered()?.let { (iso, ns) ->
            meteredIso = iso
            meteredNs = ns
        }
        val iso = if (manual) a.capture.iso else meteredIso ?: a.capture.iso
        val ns = if (manual) a.capture.exposureNs else meteredNs ?: a.capture.exposureNs
        val effective = a.lastEffectiveIso
        setCaption(isoChip, "$iso", auto = !manual)
        isoTitle.text = if (effective != null && effective > iso * 1.4) "ISO  ·  ≈${a.isoText(effective)} with gain" else "ISO"
        setCaption(shutterChip, shutterText(ns), auto = !manual)

        val isoStops = a.isoStops()
        if (isoStops != isoValues) {
            isoValues = isoStops
            isoDial.labels = isoStops.map { "$it" }
        }
        isoDial.show(isoValues.indices.minByOrNull { abs(isoValues[it] - iso) } ?: 0)
        isoDial.auto = !manual
        isoDial.live = "$iso"
        kit.setOn(isoAuto, !manual)

        val shutterStops = a.shutterStops()
        if (shutterStops != shutterValues) {
            shutterValues = shutterStops
            shutterDial.labels = shutterStops.map { shutterText(it) }
            val half = 1_000_000_000L / (2 * a.capture.fps)
            shutterDial.marked = shutterStops.indices.filter { abs(shutterStops[it] - half) < half / 50 }.toSet()
        }
        shutterDial.show(shutterValues.indices.minByOrNull { abs(shutterValues[it] - ns) } ?: 0)
        shutterDial.auto = !manual
        shutterDial.live = shutterText(ns)
        kit.setOn(shutterAuto, !manual)
    }

    private fun shutterText(ns: Long): String {
        if (ns <= 0) return "–"
        val denom = 1e9 / ns
        return if (denom >= 1.5) "1/${denom.roundToInt()}" else "%.1f s".format(ns / 1e9)
    }

    private val recTick = object : Runnable {
        override fun run() {
            updateRecPill()
            if (a.recording) recPill.postDelayed(this, 500)
        }
    }

    private fun updateRecPill() {
        val on = a.recording
        if (on && recPill.visibility != View.VISIBLE) {
            recPill.visibility = View.VISIBLE
            recPulse?.cancel()
            recPulse = Pulse(recDot)
            recPill.removeCallbacks(recTick)
            recPill.postDelayed(recTick, 500)
        } else if (!on && recPill.visibility == View.VISIBLE) {
            recPill.visibility = View.GONE
            recPulse?.cancel()
            recPulse = null
            recDot.alpha = 1f
        }
        if (on) {
            // Just the time: Pro's info line has the frames, size and drops.
            val secs = a.recordedMs() / 1000
            recTime.text = (if (a.paused) "PAUSED  " else "") + "%02d:%02d".format(secs / 60, secs % 60)
            // A paused clip's dot stops pulsing and dims.
            if (a.paused && recPulse != null) {
                recPulse?.cancel()
                recPulse = null
                recDot.alpha = 0.4f
            } else if (!a.paused && recPulse == null) {
                recDot.alpha = 1f
                recPulse = Pulse(recDot)
            }
        }
    }

    private fun updateEvoChip() {
        // In Manual exposure EVO has nothing to shift: the chip isn't lit as if it were working
        // (the stats said "EVO off in Manual" beside a blue "EVO on": QA, 2026-11-13).
        val idle = a.evoIdle()
        kit.setOn(evoChip, a.evoOn && !idle)
        evoChip.alpha = if (idle) 0.6f else 1f
        evoChip.contentDescription = if (!a.evoOn) "EVO, off" else if (idle) "EVO, paused" else "EVO, on"
        val text = (if (a.evoOn && !idle) a.evoShift() else null)?.let { "%+.1f".format(it).replace('-', '−') } ?: "EVO"
        if (evoChip.text.toString() != text) evoChip.text = text
    }

    override fun onStats() {
        updateEvoChip()
        if (!a.simple) updateExposureValues()
    }

    override fun openForTest(name: String) {
        when (name) {
            "settings" -> settingsSheet
            "looks" -> lookSheet.also { rebuildLooks(showCurrent = true) }
            "adjust" -> adjustPanel
            "ae" -> aePanel
            "iso" -> isoPanel
            "shutter" -> shutterPanel
            "wb" -> wbPanel
            "fps" -> fpsPanel
            else -> null
        }?.let { if (it.visibility != View.VISIBLE) toggle(it) }
    }

    override val panelOpen get() = panels.any { it.visibility == View.VISIBLE }

    override fun dismissPanels(): Boolean {
        var closed = false
        panels.forEach {
            if (it.visibility == View.VISIBLE) {
                it.visibility = View.GONE
                closed = true
            }
        }
        if (closed) update()
        return closed
    }

    override fun showHint(text: String, action: String, onAction: () -> Unit, onClose: () -> Unit) {
        hintText.text = text
        hintAction.text = action
        kit.setOn(hintAction, true)
        hintAction.setOnClickListener {
            onAction()
            closeHint()
        }
        hintClose = onClose
        if (!hintFollowsInfo) {
            hintFollowsInfo = true
            a.info.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
                if (bottom != oldBottom && hint.visibility == View.VISIBLE) hint.post { settleHint(fresh = false) }
            }
        }
        settleHint(fresh = true)
        hint.alpha = 0f
        hint.visibility = if (settingsSheet.visibility == View.VISIBLE || lookSheet.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
        hint.animate().alpha(1f).setDuration(250).start()
        hint.removeCallbacks(autoClose)
        hint.postDelayed(autoClose, 15_000)
    }

    private val autoClose = Runnable { closeHint() }

    private fun closeHint() {
        hint.removeCallbacks(autoClose)
        if (hint.visibility == View.GONE) return
        hint.animate().alpha(0f).setDuration(200).withEndAction { hint.visibility = View.GONE }.start()
        hintClose?.invoke()
        hintClose = null
    }
}

/**
 * The front / back flip symbol: an open circle with an arrowhead, drawn in the middle of [view]
 * in its text colour (the ⟲ glyph sat low and to the right: its font's metrics, not its shape).
 */
private class FlipIcon(private val view: TextView, private val stroke: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val arc = RectF()
    private val head = Path()

    override fun draw(canvas: Canvas) {
        val r = minOf(bounds.width(), bounds.height()) * 0.22f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        paint.color = view.currentTextColor
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        arc.set(cx - r, cy - r, cx + r, cy + r)
        // Open at the upper left; the arrowhead on the end that comes round anticlockwise.
        val start = 215f
        val sweep = -290f
        canvas.drawArc(arc, start, sweep, false, paint)
        val end = Math.toRadians((start + sweep).toDouble())
        val px = cx + r * kotlin.math.cos(end).toFloat()
        val py = cy + r * kotlin.math.sin(end).toFloat()
        // Unit tangent in the direction of travel (decreasing angle) and the outward normal.
        val tx = kotlin.math.sin(end).toFloat()
        val ty = -kotlin.math.cos(end).toFloat()
        val nx = kotlin.math.cos(end).toFloat()
        val ny = kotlin.math.sin(end).toFloat()
        val h = stroke * 2.6f
        head.reset()
        head.moveTo(px + tx * h * 0.7f, py + ty * h * 0.7f)
        head.lineTo(px - tx * h * 0.3f + nx * h * 0.6f, py - ty * h * 0.3f + ny * h * 0.6f)
        head.lineTo(px - tx * h * 0.3f - nx * h * 0.6f, py - ty * h * 0.3f - ny * h * 0.6f)
        head.close()
        paint.style = Paint.Style.FILL
        canvas.drawPath(head, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Pause symbol (two bars) while recording, a play triangle while paused ([paused]). */
private class PauseIcon(private val view: TextView, private val stroke: Float, private val paused: () -> Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) * 0.5f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        paint.color = view.currentTextColor
        paint.style = Paint.Style.FILL
        paint.strokeWidth = stroke
        if (paused()) {
            // Optically centred: a triangle's weight sits left of its box centre.
            val h = s * 0.42f
            path.reset()
            path.moveTo(cx - h * 0.7f, cy - h)
            path.lineTo(cx - h * 0.7f, cy + h)
            path.lineTo(cx + h * 1.0f, cy)
            path.close()
            canvas.drawPath(path, paint)
        } else {
            val h = s * 0.38f
            val w = s * 0.15f
            val gap = s * 0.13f
            canvas.drawRoundRect(cx - gap - w, cy - h, cx - gap, cy + h, w * 0.3f, w * 0.3f, paint)
            canvas.drawRoundRect(cx + gap, cy - h, cx + gap + w, cy + h, w * 0.3f, w * 0.3f, paint)
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Mirror symbol: two triangles pointing apart across a dashed line, the left one filled. */
private class MirrorIcon(private val view: TextView, private val stroke: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) * 0.5f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val gap = s * 0.14f
        val half = s * 0.36f
        val depth = s * 0.34f
        paint.color = view.currentTextColor
        paint.strokeWidth = stroke
        fun triangle(dir: Float) {
            path.reset()
            path.moveTo(cx + dir * gap, cy - half)
            path.lineTo(cx + dir * gap, cy + half)
            path.lineTo(cx + dir * (gap + depth), cy)
            path.close()
        }
        paint.style = Paint.Style.FILL
        triangle(-1f)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        triangle(1f)
        canvas.drawPath(path, paint)
        // The mirror line, dashed.
        val dash = s * 0.13f
        var y = cy - s * 0.5f
        while (y < cy + s * 0.5f) {
            canvas.drawLine(cx, y, cx, minOf(y + dash, cy + s * 0.5f), paint)
            y += dash * 1.8f
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** A lightning bolt in the button's text colour, filled while the torch is on. */
/** A camera: a rounded body with a lens (the still-while-recording button). */
private class SnapIcon(private val view: TextView, private val stroke: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val rect = android.graphics.RectF()

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) * 0.5f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        paint.color = view.currentTextColor
        paint.strokeWidth = stroke
        rect.set(cx - s * 0.5f, cy - s * 0.3f, cx + s * 0.5f, cy + s * 0.36f)
        canvas.drawRoundRect(rect, s * 0.1f, s * 0.1f, paint)
        rect.set(cx - s * 0.18f, cy - s * 0.42f, cx + s * 0.06f, cy - s * 0.3f)
        canvas.drawRect(rect, paint)
        canvas.drawCircle(cx, cy + s * 0.03f, s * 0.17f, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

private class TorchIcon(private val view: TextView, private val stroke: Float, private val on: () -> Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) * 0.5f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        paint.color = view.currentTextColor
        paint.strokeWidth = stroke
        paint.style = if (on()) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
        path.reset()
        path.moveTo(cx + s * 0.10f, cy - s * 0.52f)
        path.lineTo(cx - s * 0.26f, cy + s * 0.06f)
        path.lineTo(cx - s * 0.02f, cy + s * 0.06f)
        path.lineTo(cx - s * 0.12f, cy + s * 0.52f)
        path.lineTo(cx + s * 0.26f, cy - s * 0.08f)
        path.lineTo(cx + s * 0.02f, cy - s * 0.08f)
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
