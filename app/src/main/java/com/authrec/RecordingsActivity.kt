package com.authrec

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.authrec.record.SoftwareTranscoder
import com.authrec.record.Transcoder
import com.authrec.ui.DateRail
import com.authrec.ui.Glass
import com.authrec.ui.GlassDialog
import com.authrec.ui.GlassDrawable
import com.authrec.ui.PageSlider
import com.authrec.ui.PhotoCell
import com.authrec.ui.PhotoGrid
import com.authrec.ui.PhotoView
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * The gallery: the clips in Movies/AuthRec (Videos, the first tab) and the photos in
 * Pictures/AuthRec (Pictures), newest first ([GalleryMedia]), side by side: a sideways swipe or a
 * tap on the tabs slides from one to the other ([PageSlider]). Opened from the camera's gallery
 * button (on the tab of the newest item) and from Settings → App → Gallery in either layout; the
 * camera is closed meanwhile.
 *
 * Videos: play ([PlayerActivity]), share, compress and delete. Compress re-encodes a
 * smaller copy on the CPU ([SoftwareTranscoder]: HEVC, H.264 or AV1); the original stays.
 * Pictures: a grid, pinched to see many small ones or a few large ([PhotoGrid]); a tap opens the
 * photo full screen (pinch or double-tap to zoom, swipe for the next, pinched small: back) with share, delete and "Open with…" (the phone's own viewer or editor). A DNG beside a
 * JPEG is one photo marked RAW: delete removes both, share asks which.
 * Both have their dates up the left margin ([DateRail]).
 *
 * Lists the clips this install made; with READ_MEDIA_VIDEO (asked once) also older ones, e.g.
 * from before a debug ⇄ release reinstall. Photos: this install's only (no permission is asked).
 * The screen starts the way up the camera's is and, where that one turns with the phone (Glass),
 * turns too.
 *
 * adb (testing): `--es tab pictures` opens on Pictures, `--ei view N` then shows the Nth photo.
 * `--es compress <file name> --es preset high|medium|small [--es codec av1]`
 * compresses that clip as soon as the list is loaded; to compare encoder settings also
 * `--ei mbps N --es rc cq|vbr|cbr --ei bframes N --ef gop S --ei priority 0|1|-1 --ei complexity N
 * --ei quality N --ei qpmin N --ei qpmax N --es tag name`. Software encoders instead: `--es codec
 * x265|x264|svtav1 --es preset2 veryfast (SVT-AV1: 0–13) --ef crf 24 [--ef maxshare 0.35] [--ei bframes N]
 * [--es tag name]`.
 */
class RecordingsActivity : Activity() {

    private data class Clip(val uri: Uri, val name: String, val durationMs: Long, val bytes: Long,
                            val width: Int, val height: Int, val addedS: Long)

    private lateinit var kit: UiKit
    private lateinit var list: ListView
    private lateinit var noClips: TextView
    private val main = Handler(Looper.getMainLooper())
    private val thumbnails = Executors.newSingleThreadExecutor()
    private var clips = emptyList<Clip>()

    // The one compression that may run at a time (hardware [Transcoder] or x265).
    private var job: Transcoder? = null
    private var softJob: SoftwareTranscoder? = null
    private var jobClip: Uri? = null
    private var jobProgress = 0f
    private var jobCooling = false
    private var jobCelsius = 0f
    private var jobStopping = false
    /** When the job began, moved on by the time it stood still to cool ([jobLeft]). */
    private var jobSince = 0L
    private var jobStoodSince = 0L
    private val busy get() = job != null || softJob != null

    private fun cancelJob() {
        jobStopping = true // (the encoder finishes the frame it's on first: seconds, at 4K)
        job?.cancelled = true
        softJob?.cancelled = true
    }
    private val rowUpdaters = mutableMapOf<Uri, () -> Unit>()

    // ---- The screen ----
    private lateinit var ambient: ImageView
    /** All of the screen but the viewer; it slides the two pages. */
    private lateinit var content: PageSlider
    private lateinit var headerRow: LinearLayout
    /** How much there is: one text for each tab, crossfaded with the slide. */
    private lateinit var summaryBox: FrameLayout
    private lateinit var summaries: List<TextView>
    private val summaryTexts = arrayOf("", "")
    private lateinit var videoPage: FrameLayout
    private lateinit var photoPage: FrameLayout
    private lateinit var photoGrid: PhotoGrid
    /** The clips' dates, up the left margin (the pictures' are [PhotoGrid.rail]). */
    private lateinit var clipDates: DateRail
    private lateinit var noPhotos: TextView
    /** 0 Videos, 1 Pictures: the one shown, or sliding in. */
    private val tab get() = content.page
    private var photos = emptyList<GalleryMedia.Photo>()
    /** The grid's thumbnails (and the viewer's first picture), and the clips'. */
    private val photoThumbs = object : LruCache<Thumb, Bitmap>((Runtime.getRuntime().maxMemory() / 5).coerceAtMost(64L shl 20).toInt()) {
        override fun sizeOf(key: Thumb, value: Bitmap) = value.allocationByteCount
    }
    private val photoLoader = Executors.newFixedThreadPool(3)
    private val upright get() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    // ---- The photo viewer (over the grid) ----
    private lateinit var viewer: FrameLayout
    private lateinit var photoView: PhotoView
    private lateinit var viewerTop: LinearLayout
    private lateinit var viewerActions: LinearLayout
    private lateinit var viewerName: TextView
    private lateinit var viewerDetails: TextView
    private lateinit var viewerRaw: TextView
    private lateinit var viewerNote: TextView
    /** The photo shown (index into [photos]), -1 = the viewer is closed. */
    private var viewing = -1
    private var barsShown = true
    private val decoder = Executors.newSingleThreadExecutor()
    /** Counts photos shown, so a full-size decode that finishes late is dropped. */
    private var decodeGen = 0
    /** The shown photo at full size, once decoded (released when another is shown). */
    private var full: Bitmap? = null
    /** A photo whose delete waits for Android's confirmation (not this install's files). */
    private var deleting: GalleryMedia.Photo? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventLog.init(this) // this screen can be the first one a process starts (adb, or after a crash)
        requestedOrientation = intent.getIntExtra(LookEditorActivity.EXTRA_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            .takeIf { it != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } ?: ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        kit = UiKit(this, glass = true)
        window.apply {
            setDecorFitsSystemWindows(false)
            attributes = attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        }
        buildUi()
        // Full screen like the camera (the status bar sat on the header); after setContentView,
        // which creates the window's decor (before it, this threw).
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        content.goTo(if (intent.getStringExtra(EXTRA_TAB) == TAB_PICTURES) 1 else 0, animate = false)
        loadAmbient()
        if (seesAll() ||
            getSharedPreferences("authrec", MODE_PRIVATE).getBoolean("askedVideoAccess", false)) {
            load()
        } else {
            getSharedPreferences("authrec", MODE_PRIVATE).edit().putBoolean("askedVideoAccess", true).apply()
            loadPhotos()
            requestPermissions(arrayOf(Manifest.permission.READ_MEDIA_VIDEO), REQ_READ)
        }
        intent.getIntExtra("view", -1).takeIf { it >= 0 && it < photos.size }?.let { i ->
            intent.removeExtra("view")
            content.goTo(1, animate = false)
            openPhoto(i)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQ_READ) return
        // Asked for by hand, and Android doesn't even ask any more: only its own settings can give it now.
        if (askedByHand && !seesAll() && !shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_VIDEO)) runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        askedByHand = false
        load()
    }

    /** Android shows the app every clip in the folder, not only this install's and what the user picked. */
    private fun seesAll() = checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    private var askedByHand = false

    /** At the list's foot while it can't show all there may be: clips from before a reinstall just seemed gone. */
    private lateinit var olderClips: TextView

    private fun askForOlder() {
        askedByHand = true
        requestPermissions(arrayOf(Manifest.permission.READ_MEDIA_VIDEO), REQ_READ)
    }

    override fun onResume() {
        super.onResume()
        if (intent.getBooleanExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, false) && poseListener.canDetectOrientation()) poseListener.enable()
    }

    /** Back from another app (the player, an editor, the phone's own gallery): what it deleted or added there. */
    override fun onRestart() {
        super.onRestart()
        if (query() != clips || seesAll() == (list.footerViewsCount > 0)) loadVideos()
        val shown = shownPhoto()?.uri
        if (GalleryMedia.photos(this).map { it.uris } == photos.map { it.uris }) return
        loadPhotos()
        if (viewing < 0) return
        val at = photos.indexOfFirst { it.uri == shown }
        if (at >= 0) showPhoto(at, enterFrom = 0) else closePhoto()
    }

    override fun onPause() {
        poseListener.disable()
        super.onPause()
    }

    override fun onDestroy() {
        cancelJob()
        thumbnails.shutdownNow()
        photoLoader.shutdownNow()
        decoder.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    /** The viewer closes first, then the gallery. */
    private fun back() {
        if (viewing >= 0) closePhoto() else finish()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
        showVideos()
        photoGrid.refresh()
        if (viewing >= 0) arrangeViewer()
    }

    // ---- Pose: the screen turns with the phone, as the camera's does (Glass) ----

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

    // ---- Building the screen ----

    private fun buildUi() {
        // Behind everything the newest picture, blurred far and dark (as in Make a look): something
        // for the glass to sit on.
        ambient = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setRenderEffect(RenderEffect.createBlurEffect(dp(60).toFloat(), dp(60).toFloat(), Shader.TileMode.MIRROR))
            alpha = 0.45f
        }
        summaries = List(2) { kit.label("", 12f, dim = true).apply { maxLines = 3 } }
        summaryBox = FrameLayout(this).apply {
            summaries.forEach { addView(it, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL)) }
        }
        val (tabs, _) = kit.track(listOf("Videos", "Pictures"), tabs = true) { content.goTo(it, animate = true) }
        headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.button("✕") { finish() }.apply {
                setPadding(dp(13), dp(8), dp(13), dp(8))
                contentDescription = "Back to the camera"
            })
            addView(tabs, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(12) })
        }

        olderClips = kit.label("", 12f, dim = true).apply {
            text = android.text.SpannableStringBuilder("Clips from before the app was last installed aren't listed.  ").append(
                "Show them…", android.text.style.ForegroundColorSpan(Glass.ACCENT), 0)
            setPadding(dp(4), dp(16), dp(4), dp(8))
            setOnClickListener { askForOlder() }
        }
        noClips = kit.label("No recordings yet.", 14f, dim = true).apply {
            setPadding(0, dp(24), 0, 0)
            visibility = View.GONE
        }
        list = object : ListView(this) {
            // Fades out under the header, runs off the screen's foot.
            override fun getBottomFadingEdgeStrength() = 0f
        }.apply {
            adapter = clipAdapter
            divider = null
            dividerHeight = dp(8)
            selector = ColorDrawable(Color.TRANSPARENT)
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(16))
        }
        // The dates stand in the margin, left of the page they belong to.
        fun FrameLayout.addRail(rail: DateRail) {
            rail.translationX = -dp(DateRail.WIDTH_DP).toFloat()
            addView(rail, FrameLayout.LayoutParams(dp(DateRail.WIDTH_DP), MATCH_PARENT))
        }
        clipDates = DateRail(this, list)
        videoPage = FrameLayout(this).apply {
            addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addRail(clipDates)
            addView(noClips, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        }
        photoGrid = PhotoGrid(this).apply {
            zoom = getSharedPreferences("authrec", MODE_PRIVATE).getInt(PREF_GRID, PhotoGrid.DEFAULT_ZOOM)
            onZoom = { getSharedPreferences("authrec", MODE_PRIVATE).edit().putInt(PREF_GRID, it).apply() }
            bind = ::bindPhoto
            onOpen = ::openPhoto
            rail = DateRail(this@RecordingsActivity, grid)
        }
        noPhotos = kit.label("No photos yet. Photo mode's pictures show here.\nOnes from before the app was reinstalled are in the phone's own gallery (Pictures/AuthRec).", 14f, dim = true).apply {
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(24), 0, 0)
            visibility = View.GONE
        }
        photoPage = FrameLayout(this).apply {
            addView(photoGrid, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addRail(photoGrid.rail!!)
            addView(noPhotos, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        }
        val pages = FrameLayout(this).apply {
            clipChildren = false
            listOf(videoPage, photoPage).forEach {
                it.visibility = View.INVISIBLE // the slider shows them
                addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        }
        content = PageSlider(this).apply {
            orientation = LinearLayout.VERTICAL
            // The pages slide to the screen's edges, over the margins.
            clipChildren = false
            clipToPadding = false
            addView(headerRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(pages, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
            this.pages = listOf(videoPage, photoPage)
            onMove = { at ->
                kit.slideTrack(tabs, at)
                // One has faded out before the other fades in: the two texts never lie over each other.
                summaries.forEachIndexed { i, s -> s.alpha = (1f - 2f * abs(at - i)).coerceIn(0f, 1f) }
            }
            // A message left on the other tab has been read.
            onRest = { summaries.forEachIndexed { i, s -> if (i != tab) s.text = summaryTexts[i] } }
        }
        buildViewer()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(ambient, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(View(this@RecordingsActivity).apply { setBackgroundColor(0x66000000) }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(viewer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // Clear of the camera cut-out (the picture behind fills the whole screen).
            setOnApplyWindowInsetsListener { _, insets ->
                cutout = insets.getInsets(WindowInsets.Type.displayCutout())
                content.edges = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemGestures())
                arrange()
                if (viewing >= 0) arrangeViewer()
                insets
            }
        }
        setContentView(root)
        arrange()
    }

    private var cutout = android.graphics.Insets.NONE
    /** The shape [arrange] last put the summary in place for. */
    private var arrangedUpright: Boolean? = null

    /**
     * Landscape: the summary beside the tabs on the right; upright (narrower) under them.
     * ([PhotoGrid] sets its columns by its own width.)
     */
    private fun arrange() {
        val side = dp(if (upright) 14 else 24)
        // (Left at least as wide as the dates written there.)
        content.setPadding(maxOf(side, dp(DateRail.WIDTH_DP + 2)) + cutout.left, dp(14) + cutout.top, side + cutout.right, cutout.bottom)
        if (arrangedUpright != upright) {
            arrangedUpright = upright
            (summaryBox.parent as? ViewGroup)?.removeView(summaryBox)
            summaries.forEach { it.gravity = if (upright) Gravity.START else Gravity.END }
            if (upright) content.addView(summaryBox, 1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            else headerRow.addView(summaryBox, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
        }
    }

    private fun summarise(tab: Int, text: String) {
        summaryTexts[tab] = text
        summaries[tab].text = text
    }

    /** A message in the summary's place (it goes when the tab changes). */
    private fun say(text: String) {
        summaries[tab].text = text
    }

    /** The newest clip or photo behind everything, blurred (nothing: black). */
    private fun loadAmbient() {
        photoLoader.execute {
            val latest = GalleryMedia.latest(this) ?: return@execute
            val bmp = GalleryMedia.thumbnail(this, latest.uri, 256) ?: return@execute
            main.post { if (!isDestroyed) ambient.setImageBitmap(bmp) }
        }
    }

    /** Rounded corners for a thumbnail. */
    private fun View.rounded(radiusDp: Int) {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
        }
        clipToOutline = true
    }

    /**
     * An action as coloured text with a highlight while pressed (not a capsule each: four rimmed
     * capsules a row made a cluttered list, as forty did in the settings sheet).
     */
    private fun textAction(text: String, color: Int = Glass.ACCENT, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(color)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(dp(11), dp(8), dp(11), dp(8))
        background = StateListDrawable().apply {
            setEnterFadeDuration(70)
            setExitFadeDuration(140)
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                setColor(Glass.PRESSED)
                cornerRadius = dp(12).toFloat()
            })
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        setOnClickListener { onClick() }
        UiKit.pressAnimation(this)
    }

    /** A row of [textAction]s. */
    private fun actionRow(vararg actions: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        actions.forEach { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
    }

    /** The RAW mark on a photo: small capitals on a dark pill. */
    private fun rawMark(size: Float = 9.5f) = TextView(this).apply {
        text = "RAW"
        textSize = size
        setTextColor(Glass.TEXT)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.08f
        setPadding(dp(5), dp(1), dp(5), dp(1))
        background = GradientDrawable().apply {
            setColor(0x99000000.toInt())
            setStroke(dp(1), 0x59FFFFFF)
            cornerRadius = dp(5).toFloat()
        }
    }

    // ---- Loading ----

    private fun load() {
        loadVideos()
        loadPhotos()
    }

    private fun loadVideos() {
        clips = query()
        val total = clips.sumOf { it.bytes }
        summarise(0, "${clips.size} ${if (clips.size == 1) "clip" else "clips"} · ${mb(total)}")
        showVideos()
        if (!busy) SoftwareTranscoder.takeInterrupted(this)?.let { name ->
            GlassDialog.message(this, kit, "The last copy wasn't finished", "Android closed the app while it was compressing $name. " +
                "No copy was saved; the original is as it was.", listOf(GlassDialog.Action("OK", main = true)))
        }
        intent.getStringExtra("compress")?.let { name ->
            intent.removeExtra("compress")
            clips.firstOrNull { it.name == name }?.let { clip ->
                val soft = when (intent.getStringExtra("codec")) {
                    "x265" -> SoftwareTranscoder.Format.HEVC
                    "x264" -> SoftwareTranscoder.Format.AVC
                    "svtav1" -> SoftwareTranscoder.Format.AV1
                    else -> null
                }
                if (soft != null) {
                    val x = intent.extras!!
                    val p = x.getString("x265preset") ?: x.getString("preset2") ?: "veryfast"
                    val crf = x.getFloat("crf", 24f)
                    startSoftCompress(clip, SoftwareTranscoder.Settings(p, crf, x.getString("tag") ?: "${soft.label}-$p-${crf.toInt()}",
                        x.getInt("bframes", -1), soft, x.getFloat("maxshare", 0f)))
                    return@let
                }
                val preset = runCatching { Transcoder.Preset.valueOf(intent.getStringExtra("preset")!!.uppercase()) }.getOrDefault(Transcoder.Preset.MEDIUM)
                val mime = if (intent.getStringExtra("codec") == "av1") MediaFormat.MIMETYPE_VIDEO_AV1 else MediaFormat.MIMETYPE_VIDEO_HEVC
                var t = Transcoder.targetFor(preset, mime, clip.width, clip.height, frameRateOf(clip), averageBitrate(clip))
                val x = intent.extras!!
                if (x.containsKey("mbps")) t = t.copy(bitrate = x.getInt("mbps") * 1_000_000)
                x.getString("tag")?.let { t = t.copy(tag = it) }
                t = t.copy(tuning = Transcoder.Tuning(
                    rateMode = when (x.getString("rc")) { "cq" -> 0; "vbr" -> 1; "cbr" -> 2; else -> -1 },
                    bFrames = x.getInt("bframes", 0), gopSeconds = x.getFloat("gop", 2f),
                    priority = x.getInt("priority", 1), complexity = x.getInt("complexity", -1), quality = x.getInt("quality", -1),
                    qpMin = x.getInt("qpmin", -1), qpMax = x.getInt("qpmax", -1)))
                startCompress(clip, t)
            } ?: Log.w(TAG, "compress: no clip named $name")
        }
    }

    /** The clips as rows (again after a turn: the rows are laid out for the screen's shape). */
    private fun showVideos() {
        rowUpdaters.clear()
        noClips.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
        list.removeFooterView(olderClips)
        if (!seesAll()) {
            olderClips.setPadding(dp(4), dp(if (clips.isEmpty()) 56 else 16), dp(4), dp(8)) // (under "No recordings yet.")
            list.addFooterView(olderClips)
        }
        clipAdapter.notifyDataSetChanged()
        clipDates.set(clips.days { it.addedS }, 1, DateRail.Level.DAY)
    }

    private fun <T> List<T>.days(added: (T) -> Long): IntArray {
        val zone = java.time.ZoneId.systemDefault()
        return IntArray(size) { DateRail.dayOf(added(this[it]), zone) }
    }

    /**
     * Rows are made as they scroll in and not reused: each is wired to its clip (hundreds made at
     * once took a second to open: 366 clips, X14, 2026-12-21).
     */
    private val clipAdapter = object : BaseAdapter() {
        override fun getCount() = clips.size
        override fun getItem(position: Int) = clips[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getItemViewType(position: Int) = IGNORE_ITEM_VIEW_TYPE
        override fun getView(position: Int, convertView: View?, parent: ViewGroup) = row(clips[position])
    }

    private fun query(): List<Clip> = runCatching {
        val projection = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.DATE_ADDED,
        )
        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection,
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0",
            arrayOf("${GalleryMedia.VIDEO_FOLDER}%"), "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    add(Clip(Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id.toString()),
                        c.getString(1) ?: "?", c.getLong(2), c.getLong(3), c.getInt(4), c.getInt(5), c.getLong(6)))
                }
            }
        } ?: emptyList()
    }.getOrElse {
        Log.w(TAG, "listing recordings failed", it)
        emptyList()
    }

    // ---- Videos ----

    /**
     * A clip on a pane of glass: its thumbnail (tap: play), name and details, and the actions as
     * coloured words. Upright the actions go under the rest.
     */
    private fun row(clip: Clip): View {
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF1A1D22.toInt())
            rounded(10)
        }
        val key = Thumb(clip.uri, CLIP_THUMB_PX)
        photoThumbs.get(key)?.let { thumb.setImageBitmap(it) } ?: thumbnails.execute {
            runCatching { photoThumbs.get(key) ?: contentResolver.loadThumbnail(clip.uri, Size(CLIP_THUMB_PX, 180), null).also { photoThumbs.put(key, it) } }
                .onSuccess { bmp -> main.post { thumb.setImageBitmap(bmp) } }
        }
        val thumbBox = FrameLayout(this).apply {
            addView(thumb, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(View(this@RecordingsActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x73000000)
                    setStroke(dp(1), 0x66FFFFFF)
                }
                foreground = PlayGlyph(dp(10).toFloat())
            }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            setOnClickListener { play(clip) }
            UiKit.pressAnimation(this)
            contentDescription = "Play ${clip.name}"
        }
        val details = kit.label(detailsOf(clip), 12f, dim = true)
        val compress = textAction("Compress…") {
            if (busy && jobClip == clip.uri) {
                cancelJob()
                rowUpdaters[clip.uri]?.invoke()
            } else askCompress(clip)
        }
        val actions = actionRow(*listOfNotNull(
            textAction("Play") { play(clip) },
            textAction("Share") { share(clip) },
            compress.takeIf { COMPRESS_IN_LIST },
            textAction("Delete", Glass.DANGER) { askDelete(clip) },
        ).toTypedArray())
        rowUpdaters[clip.uri] = {
            val mine = jobClip == clip.uri && busy
            details.text = when {
                mine && jobStopping -> "Stopping…"
                mine && jobCooling -> "${(jobProgress * 100).toInt()} % · paused to cool: ${"%.1f".format(jobCelsius)} °C, goes on at ${"%.1f".format(SoftwareTranscoder.COOL_C)}"
                mine -> "Compressing… ${(jobProgress * 100).toInt()} %${jobLeft()}"
                else -> detailsOf(clip)
            }
            compress.text = if (mine) "Cancel" else "Compress…"
            compress.isEnabled = !busy || (mine && !jobStopping)
            compress.alpha = if (compress.isEnabled) 1f else 0.4f
        }
        rowUpdaters[clip.uri]!!()
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (upright) 10 else 14), 0, dp(if (upright) 0 else 6), 0)
            addView(kit.label(clip.name, 14f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            addView(details, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(thumbBox, if (upright) LinearLayout.LayoutParams(dp(112), dp(63)) else LinearLayout.LayoutParams(dp(128), dp(72)))
            addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (!upright) addView(actions)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassDrawable(dp(18).toFloat(), solid = true).apply { baseColor = PANE }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(top)
            if (upright) addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }
    }

    private fun detailsOf(c: Clip): String {
        val secs = c.durationMs / 1000
        val date = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(c.addedS * 1000))
        return listOf("${c.width}×${c.height}", "${secs / 60}:%02d".format(secs % 60), mb(c.bytes), "${averageBitrate(c) / 1_000_000} Mbps", date)
            .joinToString(" · ") { it.replace(' ', '\u00A0') } // where it wraps (upright), between the parts
    }

    private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${bytes / 1_000_000} MB"

    private fun averageBitrate(c: Clip): Int = if (c.durationMs > 0) (c.bytes * 8_000 / c.durationMs).toInt() else 0

    private fun frameRateOf(c: Clip): Int = runCatching {
        val ex = MediaExtractor().apply { setDataSource(this@RecordingsActivity, c.uri, null) }
        try {
            (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true && it.containsKey(MediaFormat.KEY_FRAME_RATE) }
                ?.getInteger(MediaFormat.KEY_FRAME_RATE) ?: 30
        } finally {
            ex.release()
        }
    }.getOrDefault(30)

    private fun play(c: Clip) = runCatching {
        // (The whole list goes along: the player swipes from clip to clip.)
        startActivityForResult(Intent(this, PlayerActivity::class.java).setData(c.uri)
            .putExtra(PlayerActivity.EXTRA_CLIPS, LongArray(clips.size) { android.content.ContentUris.parseId(clips[it].uri) })
            .putExtra(LookEditorActivity.EXTRA_ORIENTATION, requestedOrientation)
            .putExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, intent.getBooleanExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, false)), REQ_PLAY)
    }.onFailure { say("Can't play it: ${it.message}") }

    private fun share(c: Clip) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, c.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), c.name))
    }

    private fun askDelete(c: Clip) {
        GlassDialog.message(this, kit, "Delete ${c.name}?", "${mb(c.bytes)}. This can't be undone from here.",
            listOf(GlassDialog.Action("Keep"), GlassDialog.Action("Delete", main = true, danger = true) { delete(c) }))
    }

    private fun delete(c: Clip) {
        try {
            contentResolver.delete(c.uri, null, null)
            load()
        } catch (e: SecurityException) {
            // Not ours (an earlier install's): Android asks the user itself.
            runCatching {
                startIntentSenderForResult(MediaStore.createDeleteRequest(contentResolver, listOf(c.uri)).intentSender, REQ_DELETE, null, 0, 0, 0)
            }.onFailure { say("Can't delete ${c.name}: ${it.message}") }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DELETE) load()
        // Back from the player, which may have been swiped on: the clip it was at is in view.
        if (requestCode == REQ_PLAY) data?.data?.let { at ->
            val i = clips.indexOfFirst { it.uri == at }
            list.post { if (i >= 0 && (i < list.firstVisiblePosition || i > list.lastVisiblePosition)) list.setSelection(i) }
        }
        if (requestCode == REQ_DELETE_PHOTO) {
            val p = deleting
            deleting = null
            if (resultCode == RESULT_OK && p != null) photoDeleted(p) else loadPhotos()
        }
    }

    // ---- Pictures ----

    private fun loadPhotos() {
        photos = GalleryMedia.photos(this)
        val raws = photos.count { it.dng != null }
        summarise(1, "${photos.size} ${if (photos.size == 1) "photo" else "photos"}" +
            (if (raws > 0) " · $raws with RAW" else "") + " · ${mb(photos.sumOf { it.bytes })}")
        noPhotos.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
        photoGrid.setPhotos(photos.days { it.addedS })
    }

    private fun bindPhoto(cell: PhotoCell, i: Int) {
        val p = photos[i]
        cell.raw = p.dng != null
        cell.corner = photoGrid.cornerPx
        cell.contentDescription = p.name + if (p.dng != null) ", with RAW" else ""
        bindThumb(cell, p.uri, thumbPx(photoGrid.cellPx))
    }

    /** A thumbnail in the cache: zoomed out, hundreds of small ones show at once, so there are sizes. */
    private data class Thumb(val uri: Uri, val px: Int)

    /** The thumbnail size for cells [cell] px wide (a square cut from a 4:3 picture is 3/4 of it). */
    private fun thumbPx(cell: Int) = THUMB_SIZES.firstOrNull { it * 3 / 4 >= cell } ?: THUMB_SIZES.last()

    /** The largest thumbnail of [uri] at hand. */
    private fun cachedThumb(uri: Uri): Bitmap? = THUMB_SIZES.reversed().firstNotNullOfOrNull { photoThumbs.get(Thumb(uri, it)) }

    /** [uri]'s thumbnail into [cell], from the cache or loaded behind (dropped if the cell has moved on meanwhile). */
    private fun bindThumb(cell: PhotoCell, uri: Uri, px: Int) {
        val key = Thumb(uri, px)
        val same = (cell.key as? Thumb)?.uri == uri
        cell.key = key
        photoThumbs.get(key)?.let { return cell.set(it) }
        // Another size of it serves until this one is in (or for good, where it's larger).
        val other = cachedThumb(uri)
        if (other != null) cell.set(other) else if (!same) cell.set(null)
        if (other != null && maxOf(other.width, other.height) >= px) return
        photoLoader.execute {
            if (cell.key != key) return@execute // scrolled past before its turn
            val bmp = photoThumbs.get(key) ?: GalleryMedia.thumbnail(this, uri, px)?.also { photoThumbs.put(key, it) } ?: return@execute
            main.post { if (cell.key == key) cell.set(bmp, fade = cell.bitmap == null) }
        }
    }

    // ---- The photo viewer ----

    private fun buildViewer() {
        photoView = PhotoView(this).apply {
            onTap = { showBars(!barsShown) }
            onShrink = { closePhoto() }
            canPage = { dir -> viewing + dir in photos.indices }
            onPage = { dir -> showPhoto(viewing + dir, enterFrom = dir) }
        }
        viewerName = kit.label("", 14f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        viewerDetails = kit.label("", 12f, dim = true).apply { maxLines = 2 }
        viewerRaw = rawMark(10f)
        viewerNote = kit.label("", 13f, dim = true).apply { visibility = View.GONE }
        viewerTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.button("✕") { closePhoto() }.apply {
                setPadding(dp(13), dp(8), dp(13), dp(8))
                contentDescription = "Back to the pictures"
            })
            addView(LinearLayout(this@RecordingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GlassDrawable(dp(18).toFloat(), solid = true).apply { baseColor = BAR }
                setPadding(dp(14), dp(6), dp(12), dp(7))
                addView(LinearLayout(this@RecordingsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    // (Their own width: matched to the bar's, a shorter text later kept the bar as wide.)
                    addView(viewerName, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    addView(viewerDetails, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(viewerRaw, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(10) })
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        viewerActions = actionRow(
            textAction("Open with…") { openWith() },
            textAction("Share") { sharePhoto() },
            textAction("Delete", Glass.DANGER) { askDeletePhoto() },
        ).apply {
            background = GlassDrawable(dp(20).toFloat(), solid = true).apply { baseColor = BAR }
            setPadding(dp(4), dp(1), dp(4), dp(1))
        }
        viewer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            addView(photoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(viewerNote, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            addView(viewerTop)
            addView(viewerActions)
        }
    }

    /**
     * Landscape: the name on the left of the top, the actions on its right; upright the actions
     * along the bottom (a row is too narrow for both).
     */
    private fun arrangeViewer() {
        val m = dp(12)
        if (upright) {
            viewerTop.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
                setMargins(m + cutout.left, m + cutout.top, m + cutout.right, 0)
            }
            viewerActions.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(0, 0, 0, dp(20) + cutout.bottom)
            }
        } else {
            val actionsW = viewerActions.apply { measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED) }.measuredWidth
            viewerTop.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
                setMargins(m + cutout.left, m + cutout.top, m + cutout.right + actionsW + dp(10), 0)
            }
            viewerActions.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                setMargins(0, m + cutout.top + dp(2), m + cutout.right, 0)
            }
        }
    }

    private fun openPhoto(i: Int) {
        if (i !in photos.indices) return
        arrangeViewer()
        viewer.visibility = View.VISIBLE
        viewer.alpha = 0f
        viewer.animate().alpha(1f).setDuration(160).start()
        showBars(true)
        showPhoto(i, enterFrom = 0)
    }

    private fun closePhoto() {
        photoGrid.reveal(viewing)
        viewing = -1
        decodeGen++
        viewer.animate().alpha(0f).setDuration(140).withEndAction {
            viewer.visibility = View.GONE
            photoView.setBitmap(null)
            full?.recycle()
            full = null
        }.start()
    }

    private fun showBars(show: Boolean) {
        barsShown = show
        listOf(viewerTop, viewerActions).forEach { v ->
            v.animate().cancel()
            if (show) v.visibility = View.VISIBLE
            v.animate().alpha(if (show) 1f else 0f).setDuration(160).withEndAction { if (!barsShown) v.visibility = View.INVISIBLE }.start()
        }
    }

    /**
     * Photo [i]: its thumbnail at once, then the full picture decoded behind (up to 4096 px a side;
     * a hardware bitmap, so the heap holds none of it). [enterFrom]: it slides in from that side.
     */
    private fun showPhoto(i: Int, enterFrom: Int) {
        val p = photos.getOrNull(i) ?: return closePhoto()
        viewing = i
        val gen = ++decodeGen
        viewerName.text = p.name
        val mp = p.width.toLong() * p.height / 1_000_000
        val date = SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(p.addedS * 1000))
        viewerDetails.text = listOfNotNull(
            if (mp > 0) "$mp MP" else null,
            if (p.jpeg != null && p.dng != null) "JPEG + DNG" else if (p.jpeg == null) "DNG" else null,
            photoSize(p), date, "${i + 1} of ${photos.size}",
        ).joinToString(" · ")
        viewerRaw.visibility = if (p.dng != null) View.VISIBLE else View.GONE
        viewerNote.visibility = View.GONE
        val thumb = cachedThumb(p.uri)
        if (enterFrom != 0) photoView.enter(thumb, enterFrom) else photoView.setBitmap(thumb)
        full?.recycle()
        full = null
        decoder.execute {
            if (gen != decodeGen) return@execute
            val bmp = runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, p.uri)) { d, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > MAX_SIDE) d.setTargetSampleSize((longest + MAX_SIDE - 1) / MAX_SIDE)
                    d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
                }
            }.onFailure { Log.w(TAG, "decoding ${p.name}", it) }.getOrNull()
            // No thumbnail either (not cached yet): fetch one, so there's something.
            val small = if (bmp == null && thumb == null) GalleryMedia.thumbnail(this, p.uri, THUMB_SIZES.last()) else null
            main.post {
                if (gen != decodeGen || isDestroyed) {
                    bmp?.recycle()
                    return@post
                }
                when {
                    bmp != null -> {
                        photoView.setBitmap(bmp, same = thumb != null)
                        full = bmp
                    }
                    small != null -> photoView.setBitmap(small)
                    thumb == null -> {
                        viewerNote.text = "Can't show this picture here. Open with… might."
                        viewerNote.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    /** Photos are small enough for a decimal to matter. */
    private fun photoSize(p: GalleryMedia.Photo) = if (p.bytes < 10_000_000) "%.1f MB".format(p.bytes / 1e6) else mb(p.bytes)

    private fun shownPhoto() = photos.getOrNull(viewing)

    private fun openWith() {
        val p = shownPhoto() ?: return
        runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW)
                .setDataAndType(p.uri, if (p.jpeg != null) "image/jpeg" else "image/x-adobe-dng")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), p.name))
        }.onFailure { say("No app to open it: ${it.message}") }
    }

    /** The JPEG; where there's a DNG too, which of them (or both) is asked. */
    private fun sharePhoto() {
        val p = shownPhoto() ?: return
        fun send(uris: List<Uri>, mime: String) {
            val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            runCatching { startActivity(Intent.createChooser(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), p.name)) }
                .onFailure { say("Can't share: ${it.message}") }
        }
        val jpeg = p.jpeg
        val dng = p.dng
        if (jpeg == null || dng == null) return send(p.uris, if (jpeg != null) "image/jpeg" else "image/x-adobe-dng")
        GlassDialog.message(this, kit, "Share ${p.name}",
            "The JPEG is the photo as the camera showed it, look and all. The DNG is the sensor's RAW, to develop in an editor.",
            listOf(GlassDialog.Action("Both") { send(listOf(jpeg, dng), "image/*") },
                GlassDialog.Action("DNG") { send(listOf(dng), "image/x-adobe-dng") },
                GlassDialog.Action("JPEG", main = true) { send(listOf(jpeg), "image/jpeg") }))
    }

    private fun askDeletePhoto() {
        val p = shownPhoto() ?: return
        val what = if (p.jpeg != null && p.dng != null) "The JPEG and its RAW (DNG), ${photoSize(p)}" else photoSize(p)
        GlassDialog.message(this, kit, "Delete ${p.name}?", "$what. This can't be undone from here.",
            listOf(GlassDialog.Action("Keep"), GlassDialog.Action("Delete", main = true, danger = true) { deletePhoto(p) }))
    }

    /** Both files of [p]; Android asks the user itself for files an earlier install made. */
    private fun deletePhoto(p: GalleryMedia.Photo) {
        val left = p.uris.toMutableList()
        try {
            while (left.isNotEmpty()) {
                contentResolver.delete(left.first(), null, null)
                left.removeAt(0)
            }
            photoDeleted(p)
        } catch (e: SecurityException) {
            runCatching {
                deleting = p
                startIntentSenderForResult(MediaStore.createDeleteRequest(contentResolver, left).intentSender, REQ_DELETE_PHOTO, null, 0, 0, 0)
            }.onFailure {
                deleting = null
                say("Can't delete ${p.name}: ${it.message}")
                loadPhotos()
            }
        } catch (e: Exception) {
            Log.w(TAG, "deleting ${p.name}", e)
            say("Can't delete ${p.name}: ${e.message}")
            loadPhotos()
        }
    }

    /** The list without [p]; the viewer moves on to the next photo (or the one before, or closes). */
    private fun photoDeleted(p: GalleryMedia.Photo) {
        val at = viewing
        loadPhotos()
        say("Deleted ${p.name}")
        if (at < 0) return
        if (photos.isEmpty()) return closePhoto()
        showPhoto(at.coerceAtMost(photos.size - 1), enterFrom = 1)
    }

    /**
     * How close the copy looks to the original; each format's quality target for it is in [Codec].
     * [maxShare]: the most the copy may take of the original's bitrate. Clean footage never gets
     * near it (183444 at x265 Quick: 25 / 13 / 4 %); grainy high-ISO footage would, the grain
     * being noise the quality target keeps at any cost (owner's ISO 3200 night clip: 110 % at
     * Balanced, 72 % at Small), and gives up grain instead.
     */
    private enum class Quality(val label: String, val note: String, val maxShare: Float) {
        HIGH("High", "Very close to the original.", 0.6f),
        BALANCED("Balanced", "Hard to tell apart on a phone or laptop.", 0.35f),
        SMALL("Small", "Fine for sharing; fine detail and grain get softer.", 0.15f),
    }

    /** How long the phone works on it (the encoder's preset), not how it plays. */
    private enum class Effort(val label: String, val note: String) {
        QUICK("Quick", "Shorter wait."),
        THOROUGH("Thorough", "About twice the wait; a better picture for the size."),
    }

    /**
     * What the copy is written as, and each encoder's settings for [Quality] ([crfs]) and [Effort]
     * ([presets]), matched on the owner's grainy 2K clip (183444, X14; VMAF against the original
     * at a share of the size):
     * - x265 veryfast: CRF 20 → 90 at 25 %, 24 → 83 at 10 %, 28 → 75 at 4 %.
     * - x264 veryfast: 19 → 91 at 43 %, 21 → 87 at 25 %, 23 → 82 at 14 %, 26 → 74 at 7 %.
     * - SVT-AV1 preset 8: 24 → 91 at 25 %, 29 → 87 at 13 %, 34 → 82 at 7 %, 39 → 77 at 3.6 %, in
     *   half x265's time; preset 6: a quarter smaller again for the same score, in x265 Quick's time.
     * [bitsPerPixel] (per pixel and frame, by quality, Quick) and [pixelsPerSecond] (Quick,
     * Thorough, at Balanced on the X14; H.264's timed again on 2026-12-25: 62 with grainy 4K, 116–139 with easy 2K) start the
     * estimates until this phone has compressed something; [thoroughSize]: Thorough's size against Quick's at the same quality target.
     */
    private enum class Codec(val label: String, val format: SoftwareTranscoder.Format, val note: String,
                             val crfs: List<Float>, val presets: List<String>, val bitsPerPixel: List<Double>,
                             val pixelsPerSecond: List<Double>, val thoroughSize: Double, val tag: String) {
        HEVC("HEVC", SoftwareTranscoder.Format.HEVC,
            "Recommended. 10-bit; plays on phones, Macs and PCs from the last several years.",
            listOf(20f, 23f, 27f), listOf("veryfast", "medium"), listOf(0.24, 0.12, 0.05), listOf(31e6, 15e6), 1.0, ""),
        AVC("H.264", SoftwareTranscoder.Format.AVC,
            "Plays everywhere, old computers and TVs too. Bigger files, 8-bit: keep the original for grading.",
            listOf(19f, 22f, 25f), listOf("veryfast", "medium"), listOf(0.42, 0.18, 0.09), listOf(80e6, 35e6), 1.0, "-h264"),
        AV1("AV1", SoftwareTranscoder.Format.AV1,
            "The smallest files, 10-bit. Only newer phones, computers and browsers play it.",
            listOf(25f, 31f, 39f), listOf("8", "6"), listOf(0.21, 0.10, 0.035), listOf(63e6, 38e6), 0.75, "-av1"),
    }

    /**
     * This phone's measured [kind] ("Bpp" or "Speed") for a combination, or null. (0.5.0's
     * keys without the format learned sizes from grainy clips too and are left behind.)
     */
    private fun measured(kind: String, codec: Codec, effort: Effort, quality: Quality): Double? =
        getSharedPreferences("authrec", MODE_PRIVATE).getFloat(learnedKey(kind, codec, effort, quality), 0f).takeIf { it > 0 }?.toDouble()

    /**
     * Pixels a second: as measured on this phone; before that, the X14's speed times how this phone did against
     * it with other formats and efforts, or with nothing to go by, times what its processor's cores are
     * allowed to run at just now against the X14's (a Xiaomi 12, warm: 0.38; it took 102 s where the X14's speed said 28).
     */
    private fun speedOf(codec: Codec, effort: Effort, quality: Quality): Double {
        measured("Speed", codec, effort, quality)?.let { return it }
        val others = Codec.entries.flatMap { c -> Effort.entries.flatMap { e -> Quality.entries.mapNotNull { q -> measured("Speed", c, e, q)?.let { it / c.pixelsPerSecond[e.ordinal] } } } }
        return codec.pixelsPerSecond[effort.ordinal] * (if (others.isEmpty()) processor() else others.average())
    }
    private fun processor(): Double = runCatching {
        (0 until Runtime.getRuntime().availableProcessors()).sumOf { File("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_max_freq").readText().trim().toLong() }
    }.getOrNull()?.let { (it / X14_KHZ).coerceIn(0.15, 1.5) } ?: 1.0

    private fun learnedKey(kind: String, codec: Codec, effort: Effort, quality: Quality) =
        "compress${kind}_${codec.name}_${effort.name}_${quality.name}"

    /** Whether this phone has a decoder for an AV1 copy of [c] (the Xiaomi 12's, in software, ends at 2048 px). */
    private fun av1PlaysHere(c: Clip) = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AV1, c.width, c.height)) != null
    }.getOrDefault(true)

    private fun bppGuess(codec: Codec, effort: Effort, quality: Quality) =
        codec.bitsPerPixel[quality.ordinal] * if (effort == Effort.THOROUGH) codec.thoroughSize else 1.0

    private fun askCompress(c: Clip) {
        val prefs = getSharedPreferences("authrec", MODE_PRIVATE)
        var quality = runCatching { Quality.valueOf(prefs.getString("compressQuality", "")!!) }.getOrDefault(Quality.BALANCED)
        var effort = runCatching { Effort.valueOf(prefs.getString("compressEffort", "")!!) }.getOrDefault(Effort.QUICK)
        var codec = runCatching { Codec.valueOf(prefs.getString("compressFormat", "")!!) }.getOrDefault(Codec.HEVC)
        val fps = frameRateOf(c)
        val pixels = c.width.toDouble() * c.height * fps * c.durationMs / 1000

        val qualityNote = kit.label("", 12f, dim = true)
        val effortNote = kit.label("", 12f, dim = true)
        val formatNote = kit.label("", 12f, dim = true)
        val estimate = kit.label("", 13f)
        fun refresh() {
            qualityNote.text = quality.note
            effortNote.text = effort.note
            formatNote.text = if (codec == Codec.AV1 && !av1PlaysHere(c)) "The smallest files, 10-bit. This phone can't play them at this size; newer phones, computers and browsers can." else codec.note
            val bpp = measured("Bpp", codec, effort, quality) ?: bppGuess(codec, effort, quality)
            val speed = speedOf(codec, effort, quality)
            // From clean footage's size up to the cap that grainy footage meets.
            val audio = (AUDIO_BITRATE / 8.0 * c.durationMs / 1000).toLong()
            val bytes = (pixels * bpp / 8).toLong() + audio
            val most = (c.bytes * quality.maxShare).toLong()
            val secs = (pixels / speed).toLong().coerceAtLeast(1)
            val size = if (bytes < most * 0.8) "≈ ${mb(bytes)}, up to ${mb(most)} if grainy or dark" else "≈ ${mb(most)}"
            // (Such a clip was said to save hardly anything until 2026-12-25; the cap makes it as small as any other, at a cost.)
            val tight = if (bytes >= c.bytes * 0.8) "\nThis clip is tightly compressed already: the copy will look worse." else ""
            val short = if (fitsMemory(c, codec)) "" else "\n${memoryNote(c, codec)}"
            estimate.text = "$size (the original: ${mb(c.bytes)})\nabout ${duration(secs)} · the original stays$tight$short"
        }
        var markQuality: (Int) -> Unit = {}
        var markEffort: (Int) -> Unit = {}
        var markFormat: (Int) -> Unit = {}
        val (qualityRow, mq) = kit.segmented(Quality.entries.map { it.label }) { i -> quality = Quality.entries[i]; markQuality(i); refresh() }
        val (effortRow, me) = kit.segmented(Effort.entries.map { it.label }) { i -> effort = Effort.entries[i]; markEffort(i); refresh() }
        val (formatRow, mf) = kit.segmented(Codec.entries.map { it.label }) { i -> codec = Codec.entries[i]; markFormat(i); refresh() }
        markQuality = mq
        markEffort = me
        markFormat = mf
        mq(quality.ordinal)
        me(effort.ordinal)
        mf(codec.ordinal)

        fun section(title: String, row: View, note: TextView) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(kit.label(title, 13f))
            addView(row, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(note, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        val view = ScrollView(this).apply {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(16), dp(24), dp(4))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(kit.label("Compress a copy", 18f))
                        addView(kit.label(c.name, 12f, dim = true))
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(kit.button("ⓘ  What do these mean?") { explainCompress() })
                })
                // Quality and Effort side by side: in landscape three rows under each other pushed the
                // estimate below the dialog's fold.
                if (upright) {
                    // (Held upright, the panel is too narrow for them side by side.)
                    addView(section("Quality", qualityRow, qualityNote))
                    addView(section("Effort", effortRow, effortNote))
                } else addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(section("Quality", qualityRow, qualityNote), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(section("Effort", effortRow, effortNote), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
                })
                addView(section("Format", formatRow, formatNote))
                addView(estimate, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(14) })
            })
        }
        refresh()
        GlassDialog.show(this, kit, view, listOf(GlassDialog.Action("Cancel"), GlassDialog.Action("Compress", main = true) {
                prefs.edit().putString("compressQuality", quality.name).putString("compressEffort", effort.name)
                    .putString("compressFormat", codec.name).apply()
                val tag = quality.name.lowercase() + (if (effort == Effort.THOROUGH) "-thorough" else "") + codec.tag
                val start = {
                    startSoftCompress(c, SoftwareTranscoder.Settings(codec.presets[effort.ordinal], codec.crfs[quality.ordinal], tag,
                        format = codec.format, maxShare = quality.maxShare), Learn(codec, quality, effort, pixels))
                }
                if (fitsMemory(c, codec)) start()
                else GlassDialog.message(this, kit, "Not enough free memory", memoryNote(c, codec) +
                    " Trying anyway is safe: it stops by itself if the phone runs out.",
                    listOf(GlassDialog.Action("Cancel"), GlassDialog.Action("Try anyway", main = true) { start() }))
            }))
    }

    /** Whether the phone has the memory for a job now, with a little left for everything else (see [SoftwareTranscoder.memoryNeeded]). */
    private fun fitsMemory(c: Clip, codec: Codec) =
        SoftwareTranscoder.memoryNeeded(codec.format, c.width, c.height) + 300_000_000L < SoftwareTranscoder.freeMemory(this)

    private fun memoryNote(c: Clip, codec: Codec): String {
        fun gb(bytes: Long) = "%.1f GB".format(bytes / 1e9)
        return "${codec.label} at this size takes about ${gb(SoftwareTranscoder.memoryNeeded(codec.format, c.width, c.height))} of memory and the phone has " +
            "${gb(SoftwareTranscoder.freeMemory(this))} free. Close other apps" + (if (codec == Codec.AVC) "." else ", or use H.264: it takes the least.")
    }

    private fun explainCompress() {
        GlassDialog.message(this, kit, "Compress",
                "Makes a smaller copy of the clip for sharing or keeping; the original stays as it is.\n\n" +
                "Quality is how close the copy looks to the original. High is very close. Balanced is hard to tell " +
                "apart on a phone or laptop. Small softens fine detail and grain, and is the easiest to send.\n\n" +
                "Effort is how long your phone works on it, not how it plays back: both play the same. Thorough takes " +
                "about twice as long as Quick and gets a better picture into the same size.\n\n" +
                "Format is how the copy is stored. HEVC is the best all-round choice. H.264 plays on anything, old " +
                "computers and TVs too, but needs more space and keeps less colour detail (8-bit), so keep the " +
                "original if you'll still grade it. AV1 makes the smallest files, but only newer phones, computers " +
                "and browsers play it.\n\n" +
                "Sizes and times are estimates. Grain, darkness and movement need more space; clean, still shots far " +
                "less. Grainy clips (night, high ISO) stop at a size limit for each quality and lose some grain " +
                "instead, so a copy is always clearly smaller. The estimates learn from what your phone actually does.\n\n" +
                "Compressing keeps every core of the phone busy, so it gets warm; it pauses by itself to cool down " +
                "if needed. It also needs a good part of the phone's memory, most for HEVC and AV1. Keep this screen open until it's done.",
            listOf(GlassDialog.Action("OK", main = true)))
    }

    private fun duration(secs: Long) = when {
        secs < 60 -> "$secs s"
        secs < 3600 -> "${secs / 60} min ${secs % 60} s"
        else -> "${secs / 3600} h ${secs % 3600 / 60} min"
    }

    /** What the compression still needs, at the pace it has had; nothing while that's too early to say. */
    private fun jobLeft(): String {
        val ms = SystemClock.elapsedRealtime() - jobSince
        if (jobProgress < 0.04f || ms < 4000) return ""
        val left = (ms / 1000f * (1 - jobProgress) / jobProgress).toInt()
        return " · " + when {
            left < 5 -> "nearly done"
            left < 90 -> "about ${(left + 4) / 5 * 5} s left"
            left < 5400 -> "about ${(left + 30) / 60} min left"
            else -> "about ${duration(left.toLong())} left"
        }
    }

    /** What a compression from the dialog was, to learn this phone's speed and sizes for the estimates. */
    private class Learn(val codec: Codec, val quality: Quality, val effort: Effort, val pixels: Double)

    /** [learn]: null from adb. */
    private fun startSoftCompress(c: Clip, settings: SoftwareTranscoder.Settings, learn: Learn? = null) {
        if (busy) return
        val t = SoftwareTranscoder(this, c.uri, c.name, settings) { p ->
            main.post {
                jobProgress = p.fraction
                if (p.cooling != jobCooling) {
                    if (p.cooling) jobStoodSince = SystemClock.elapsedRealtime() else jobSince += SystemClock.elapsedRealtime() - jobStoodSince
                }
                jobCooling = p.cooling
                jobCelsius = p.celsius
                rowUpdaters[c.uri]?.invoke()
            }
        }
        softJob = t
        jobClip = c.uri
        jobProgress = 0f
        jobCooling = false
        jobStopping = false
        jobSince = SystemClock.elapsedRealtime()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rowUpdaters.values.forEach { it() }
        Thread({
            val r = t.run()
            if (r.error == null && learn != null && learn.pixels > 0 && r.seconds > 0) {
                val prefs = getSharedPreferences("authrec", MODE_PRIVATE)
                fun update(kind: String, value: Double, first: Double) = with(learn) {
                    val old = measured(kind, codec, effort, quality) ?: first
                    prefs.edit().putFloat(learnedKey(kind, codec, effort, quality), (old + (value - old) * 0.5).toFloat()).apply()
                }
                with(learn) {
                    // The first time says more than another phone's speed; a size depends on the clip, so that one only leans.
                    update("Speed", pixels / r.seconds, pixels / r.seconds)
                    // Sizes only from clips that stayed clear of the cap: grain's size is its own.
                    if (r.bytes < c.bytes * quality.maxShare * 0.85) update("Bpp", r.bytes * 8.0 / pixels, bppGuess(codec, effort, quality))
                }
            }
            main.post {
                softJob = null
                jobClip = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@post
                load()
                // Not String.format: the "%" of the share would be read as a format specifier.
                say(r.error?.let { "Compress: $it" }
                    ?: "Saved ${mb(r.bytes)} (${(r.bytes * 100 / c.bytes.coerceAtLeast(1)).toInt()} % of ${c.name}) in ${r.seconds.toInt()} s")
                if (r.error != null && !t.cancelled && !isFinishing) GlassDialog.message(this, kit, "No copy was made",
                    "Compressing ${c.name}: ${r.error}.\n\nThe original is as it was.", listOf(GlassDialog.Action("OK", main = true)))
            }
        }, "compress").start()
    }

    private fun startCompress(c: Clip, target: Transcoder.Target) {
        if (busy) return
        val t = Transcoder(this, c.uri, c.name, target) { p ->
            main.post {
                jobProgress = p
                rowUpdaters[c.uri]?.invoke()
            }
        }
        job = t
        jobClip = c.uri
        jobProgress = 0f
        jobStopping = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rowUpdaters.values.forEach { it() }
        Thread({
            val r = t.run()
            main.post {
                job = null
                jobClip = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (isDestroyed) return@post
                load()
                // Not String.format: the "%" of the share would be read as a format specifier.
                say(r.error?.let { "Compress: $it" }
                    ?: "Saved ${mb(r.bytes)} (${(r.bytes * 100 / c.bytes.coerceAtLeast(1)).toInt()} % of ${c.name}) in ${r.seconds.toInt()} s")
            }
        }, "compress").start()
    }

    /** A play triangle, drawn (the ▶ character comes out as a colour emoji on some phones). */
    private class PlayGlyph(private val size: Float) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        private val path = android.graphics.Path()

        override fun draw(canvas: android.graphics.Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            // Optically centred: a triangle's weight sits left of its box's centre.
            path.reset()
            path.moveTo(cx - size * 0.36f, cy - size * 0.5f)
            path.lineTo(cx - size * 0.36f, cy + size * 0.5f)
            path.lineTo(cx + size * 0.56f, cy)
            path.close()
            canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    companion object {
        /** Which tab opens: [TAB_PICTURES], else Videos. */
        const val EXTRA_TAB = "tab"
        const val TAB_PICTURES = "pictures"
        private const val TAG = "AuthRec"
        private const val REQ_READ = 1
        private const val REQ_PLAY = 4
        private const val REQ_DELETE = 2
        private const val REQ_DELETE_PHOTO = 3
        /** A clip's pane; the viewer's bars, darker: nothing blurs the photo behind them. */
        private const val PANE = 0x73101418
        private const val BAR = 0xCC101418.toInt()
        /** How far the pictures grid is zoomed ([PhotoGrid.zoom]). */
        private const val PREF_GRID = "galleryZoom"
        private const val CLIP_THUMB_PX = 320
        /** Thumbnails' longest sides in px (MediaStore keeps ones of about the last). */
        private val THUMB_SIZES = listOf(160, 256, 512)
        /** The viewer decodes photos up to this many px a side (a 12 MP photo whole). */
        private const val MAX_SIDE = 4096
        /** The copied AAC track, roughly, for size estimates. */
        private const val AUDIO_BITRATE = 200_000L
        /** What the cores of the phone behind [Codec.pixelsPerSecond] run at together at the most (kHz; 2 × 2.27, 3 × 3.15, 2 × 2.96, 3.3 GHz). */
        private const val X14_KHZ = 23.2e6
        /**
         * Compress uses the CPU encoders ([SoftwareTranscoder]). The X14's hardware HEVC encoder re-encoding the
         * owner's grainy 2K clips (VMAF against the original, 2026-10-10): 22 % of the size scored
         * 63, 73 % scored 86, where x265 scores 83 at 10 %; the hardware path stays for adb tests.
         */
        private const val COMPRESS_IN_LIST = true
    }
}
