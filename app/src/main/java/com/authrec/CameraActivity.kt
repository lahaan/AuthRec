package com.authrec

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.authrec.camera.AeMode
import com.authrec.camera.AfMode
import com.authrec.camera.AfProof
import com.authrec.camera.CaptureSettings
import com.authrec.camera.FocusArea
import com.authrec.camera.FrameMeta
import com.authrec.camera.Lens
import com.authrec.camera.LensProbe
import com.authrec.camera.LensRoutes
import com.authrec.camera.RawCamera
import com.authrec.camera.TapHold
import com.authrec.isp.IspCamera
import com.authrec.isp.IspModes
import com.authrec.isp.IspRenderer
import com.authrec.color.CubeLut
import com.authrec.color.LogProfile
import com.authrec.color.Look
import com.authrec.gl.AutoExposure
import com.authrec.gl.Evo
import com.authrec.gl.LevelHandover
import com.authrec.color.Looks
import com.authrec.gl.Renderer
import com.authrec.record.PhotoSaver
import com.authrec.record.RecordConfig
import com.authrec.record.Recorder
import com.authrec.record.RecordingCheck
import com.authrec.record.VideoCodec
import com.authrec.ui.CameraUi
import com.authrec.ui.ClassicUi
import com.authrec.ui.Glass
import com.authrec.ui.GlassDialog
import com.authrec.ui.GlassUi
import com.authrec.ui.Stepper
import com.authrec.ui.UiKit
import com.authrec.ui.dp
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Live open-gate RAW → log preview with real-time looks/LUTs, and recording to HEVC/H.264 with
 * audio. Three modes: Simple (look, tap to focus, record), Pro (everything) and Photo (Pro's
 * controls without the video-only ones, the record button takes a still: [takePhoto]); two
 * layouts ([GlassUi], [ClassicUi]) over the same state and actions, which live here.
 *
 * Looks: built-in film-style presets, looks made in [LookEditorActivity], and imported .cube
 * files (in Android/data/com.authrec/files/luts/).
 *
 * Can also be driven over adb (see [handleCommands]), e.g.
 * adb shell am start -n com.authrec/.CameraActivity --es cmd rec --es codec HEVC_10 --ei bitrate 150
 */
class CameraActivity : Activity() {

    /** Entries of the look menu. */
    internal sealed class ViewEntry(val label: String) {
        object LogView : ViewEntry("Log")
        class BuiltIn(val look: Look) : ViewEntry(look.name)
        class UserLook(val look: Look) : ViewEntry("★ ${look.name}")
        class CubeFile(val file: File) : ViewEntry("LUT ${file.nameWithoutExtension}")
    }

    private val cameraThread = HandlerThread("camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    internal val prefs by lazy { getSharedPreferences("authrec", MODE_PRIVATE) }

    internal var camera: RawCamera? = null
        private set
    private var renderer: Renderer? = null
    private var surface: Triple<SurfaceHolder, Int, Int>? = null
    private var displayQuarterTurns = 0

    internal var capture = CaptureSettings()
        private set
    internal var profile = LogProfile.APPLE_LOG
        private set
    internal var views: List<ViewEntry> = listOf(ViewEntry.LogView)
        private set
    internal var viewIndex = 1
        private set
    /** Named settings at the top of the Look menu (see [Profile]). */
    internal var profiles: List<Profile> = emptyList()
        private set
    /**
     * Looks, LUTs and profiles stored away ("look:<label>", "profile:<name>"; pref `shelved`): out
     * of the everyday lists, on the Shelf (Glass: the Looks sheet's second tab; Classic: the look
     * menu's "Stored away"). Only the lists leave them out: they stay in [views] and [profiles],
     * so a profile whose look is stored away opens as before (owner, 2026-12-21: "You dont have to
     * delete the look but it wont clutter your selection either").
     */
    internal var shelved: Set<String> = emptySet()
        private set
    internal var codec = VideoCodec.HEVC_10
        private set
    internal var bitrateMbps = 150
        private set
    internal var bakeLut = false
        private set
    internal var superpixel = false
        private set
    internal var audioOn = true
        private set
    internal var simple = true
        private set
    /**
     * Photo mode: Pro's controls ([simple] is false) without the video-only ones (frame rate,
     * codec, bitrate, recording format, audio, resolution, clean-up: photos get the full
     * clean-up), Manual's shutter up to ½ s, and the record button takes a still ([takePhoto]).
     * Owner: "why are the manual controls all gone in photo".
     */
    internal var photo = false
        private set
    /** Photo mode also saves the burst's first RAW frame as a DNG (Settings → Photo). */
    internal var photoRaw = false
        private set
    /** A photo's colour NR (Settings → Photo): 0 off, 1 low, 2 normal, 3 high (Renderer.photoNrStrength). */
    internal var photoNr = 2
        private set
    /** The taps at REC, stop, pause and a photo (Settings → Haptics). */
    internal var haptics = true
        private set
    /**
     * Zooming past the next lens's field of view switches to it, also inside a clip (Settings →
     * Zoom changes lens; owner: "feel like that could be a toggle, automatically enabled"). Off:
     * the zoom stays on the lens in use.
     */
    internal var zoomLens = true
        private set
    /**
     * Looks with hard steps between neighbouring colours are shown, recorded and photographed
     * with those steps spread out (LutSoften; Settings → Hard looks). Smooth looks aren't changed.
     */
    internal var lutSoften = false
        private set
    /** A photo's burst is being taken: the shutter, lenses and modes wait for it (saving doesn't hold them). */
    internal var photoBusy = false
        private set
    /** Photos taken and not yet saved, saved one at a time ([photoSaver]). */
    private val photosSaving = java.util.concurrent.atomic.AtomicInteger()
    private val photoSaver = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** The shutter was pressed during a burst: the next one starts as soon as it's done. */
    private var photoQueued = false
    /** A still from the recording is on its way ([takeSnap]). */
    internal var snapBusy = false
        private set
    /** Texture, Clarity and Dehaze, −100..100 (Adjust, Pro and Photo; see Renderer.photoTexture). */
    internal var photoTexture = 0
        private set
    internal var photoClarity = 0
        private set
    internal var photoDehaze = 0
        private set
    /** See [Renderer.cleanup]. */
    internal var cleanup = 2
        private set
    /** Colour NR's Fast variant instead of Quality (Settings → Colour NR; see Renderer.nrFast). */
    internal var nrFast = false
        private set
    /**
     * eDR (extended dynamic range of the view; not HDR): a tone curve that pulls the highlights
     * down and lifts the shadows before the look/LUT (see [Renderer.toneHighlights]). Xiaomi's AE
     * exposes for the sky and lets its ISP lift the rest; with one global gain our sky goes white
     * in the view while the log keeps it. Simple switches it on and off; Pro shapes it with
     * [edrHighlights] / [edrShadows] (−100..100) on the curve graph.
     */
    internal var edrOn = false
        private set
    /**
     * EVO, the Exposure Value Optimizer (com.authrec.gl.Evo; owner's idea, 2026-11-12): moves the
     * exposure so bright surfaces aren't blown out, on top of the meter and under the user's own
     * EV. In AE Auto it shifts the view and, where the sensor itself clips, real exposure; in
     * Priority the view only (the limits are the user's); Locked holds it; Manual has none.
     */
    internal var evoOn = false
        private set
    /** How readily EVO darkens: 0 gentle, 1 balanced, 2 strong (Settings; owner: "change EVO aggression/strength"). */
    internal var evoStrength = 1
        private set
    /** Real exposure EVO asks for right now (EV, whole AE steps; the renderer's, see applyExposure). */
    private var evoSensorEv = 0f
    internal var edrHighlights = EDR_HIGHLIGHTS
        private set
    internal var edrShadows = EDR_SHADOWS
        private set
    /** View adjustments: LUT strength 0..100 %, saturation 0..200 %, vibrance −100..100. */
    internal var lutStrength = 100
        private set
    internal var saturationPct = 100
        private set
    internal var vibrancePct = 0
        private set
    /** White balance trim on top of the ISP's AWB, −100..100 each (see [setWbShift]). */
    internal var wbWarmth = 0
        private set
    internal var wbTint = 0
        private set
    /**
     * Front camera as a mirror image (selfie style), on the preview and in the recording. Off, it
     * shows and records what the camera sees (text reads the right way round).
     */
    internal var mirrorFront = false
        private set
    /** Shape of the recorded frame: a centre crop of the 4:3 sensor image, or all of it. */
    internal enum class FrameAspect(val label: String, val ratio: Float) {
        OPEN_GATE("4:3", 4f / 3f), WIDE("16:9", 16f / 9f), UNIVISIUM("2:1", 2f), SCOPE("2.39:1", 2.39f)
    }
    internal var aspect = FrameAspect.OPEN_GATE
        private set
    /**
     * Viewfinder Fill: the recorded frame as large as the screen allows, the controls over it
     * (owner, 2026-12-21: "fill the screen (recording) ie 16:9 etc or stay like it is now
     * (default)"); Fit (false): the whole 4:3 image, as before. Only the viewfinder changes
     * (Renderer.place): what is recorded and photographed is the same either way.
     */
    internal var viewFill = false
        private set

    /** The original layout instead of Glass (Settings → Interface). */
    internal var classicUi = false
        private set
    /**
     * The one exposure control (the slider, and the classic layout's −/+). AUTO/LOCKED: real
     * sensor exposure via AE compensation, any remainder below one AE step as digital gain.
     * PRIORITY: shifts our loop's brightness target. MANUAL: digital gain (ISO/shutter are yours).
     */
    internal var exposureEv = 0f
        private set

    /** Limits for AE: Priority. Shutter in ns (fastest = shortest). */
    private data class PriorityLimits(
        val fastestNs: Long = 1_000_000_000L / 60,
        val slowestNs: Long = 1_000_000_000L / 30,
        val isoMin: Int = 50,
        val isoMax: Int = 800,
        val preferLowIso: Boolean = true,
    )
    private var limits = PriorityLimits()

    internal var lenses: List<Lens> = emptyList()
        private set
    internal var lensIndex = 0
        private set
    internal var scanning = false
        private set
    private var pendingScan = false
    /** Read by the lens scan's thread to stop when we leave the foreground. */
    @Volatile private var resumed = false

    /** Failures of the current lens since it last streamed properly; drives retries and fallbacks. */
    private var cameraFailures = 0
    /** [RawCamera.variant] for the current lens; steps down when a layout fails before any frame. */
    private var sessionVariant = 0
    /** Failures of the current layout that got as far as asking for a session, with no frame. */
    private var layoutFailures = 0
    private var retryPending = false
    private var retryWaitStartMs = 0L

    /** Cameras the camera service reports busy or gone (e.g. while it restarts after a HAL crash). */
    private val unavailableCameras = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val availabilityCallback = object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(id: String) { unavailableCameras -= id }
        override fun onCameraUnavailable(id: String) { unavailableCameras += id }
    }

    private var recorder: Recorder? = null
    internal var recordStartMs = 0L
        private set
    internal var stopping = false
        private set
    private var lastResult: String? = null

    /** A clip is being recorded (past the pre-roll that follows pressing REC, see [startRecording]). */
    internal val recording get() = recorder != null && !warmingUp
    /** From the tap on Record until the clip is saved: nothing may take the app away. */
    internal val capturing get() = recorder != null || warmingUp || stopping
    /** The clip is paused (see [togglePause]). */
    internal val paused get() = recorder?.pauses?.paused == true
    /** Time spent paused in the current clip, closed pauses only, and when the open one began. */
    private var pausedMs = 0L
    private var pauseStartMs = 0L

    /** How long the current clip has recorded so far, pauses left out. */
    internal fun recordedMs(): Long {
        val now = SystemClock.elapsedRealtime()
        return now - recordStartMs - pausedMs - if (paused) now - pauseStartMs else 0L
    }

    /**
     * Pause / resume the clip being recorded: nothing captured while paused goes into the file, and
     * it plays on without a gap. The encoder keeps running (no new warm-up, no key-frame wait), so
     * resuming is instant; the camera and GPU keep running too (the preview stays live), so the
     * phone keeps warming as while recording. Not during the pre-roll.
     */
    internal fun togglePause() {
        val rec = recorder ?: return
        if (warmingUp || stopping) return
        tap()
        val now = SystemClock.elapsedRealtime()
        if (paused) {
            rec.resume()
            pausedMs += now - pauseStartMs
            EventLog.log("Recording resumed at %.1f s (paused %.1f s)".format(recordedMs() / 1000.0, (now - pauseStartMs) / 1000.0))
        } else {
            rec.pause()
            pauseStartMs = now
            EventLog.log("Recording paused at %.1f s".format(recordedMs() / 1000.0))
        }
        updateUi()
    }
    /** Frames lost while recording (from the renderer's stats). */
    internal var droppedFrames = 0
        private set

    /**
     * A short, strong tap when recording starts, stops or pauses (owner: "not a long lasting one
     * but a strong short one"; 30 ms felt like a cheap phone's buzz): ~9 ms rising to full and
     * falling off, in 1–4 ms steps of amplitude (the X14's motor has amplitude control but no
     * primitives or envelopes for apps). [shutter]: a photo, two quick taps 22 ms apart, the
     * second softer (a shutter's two stages, "extremely quick"). The click primitive where a
     * motor has it, else a predefined click. As touch feedback: it follows the haptics setting,
     * and the app's own ([haptics]: on a hard surface the taps are loud, owner 2026-12-19).
     */
    private fun tap(shutter: Boolean = false) {
        if (!haptics) return
        val vibrator = getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator ?: return
        if (!vibrator.hasVibrator()) return
        val primitive = android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
        val effect = when {
            vibrator.areAllPrimitivesSupported(primitive) -> android.os.VibrationEffect.startComposition().apply {
                addPrimitive(primitive, 1f)
                if (shutter) addPrimitive(primitive, 0.6f, SHUTTER_GAP_MS.toInt())
            }.compose()
            vibrator.hasAmplitudeControl() -> if (shutter) {
                android.os.VibrationEffect.createWaveform(longArrayOf(4, SHUTTER_GAP_MS, 3), intArrayOf(255, 0, 180), -1)
            } else {
                android.os.VibrationEffect.createWaveform(longArrayOf(2, 4, 3), intArrayOf(160, 255, 90), -1)
            }
            else -> android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect)
            }
        }
    }

    // Views both layouts place; the rest belongs to [ui].
    internal lateinit var surfaceView: SurfaceView
        private set
    internal lateinit var info: TextView
        private set
    internal lateinit var focusSquare: View
        private set
    internal lateinit var exposureSlider: ExposureSlider
        private set
    internal lateinit var focusBar: LinearLayout
        private set
    private lateinit var focusSeek: SeekBar
    private lateinit var focusLabel: TextView
    internal lateinit var priorityPanel: LinearLayout
        private set
    private lateinit var ui: CameraUi
    /** Style of the shared panels (priority limits, focus bar), set by [buildUi]. */
    internal lateinit var kit: UiKit
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventLog.init(this)
        EventLog.log("App ${packageManager.getPackageInfo(packageName, 0).versionName} started on ${android.os.Build.MODEL}")
        getSystemService(android.hardware.camera2.CameraManager::class.java).registerAvailabilityCallback(availabilityCallback, Handler(mainLooper))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        com.authrec.gl.Renderer.quadStore = getSharedPreferences("gpu", MODE_PRIVATE)
        loadPrefs()
        installBundledLuts()
        installBundledPresets()
        recordingLimits = RecordingCheck.load(this)?.also { r -> checkedBox = r.box }
        // adb `settingssheet` on a fresh start: before the layout is built, so nothing is rebuilt for it.
        if (savedInstanceState == null && intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == false &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 && intent.hasExtra("settingssheet")) {
            com.authrec.ui.tabbedSettings = intent.getIntExtra("settingssheet", 1) != 0
        }
        buildUi()
        // Turning with the phone, the picture should just be there the new way up: no cross-fade.
        window.attributes = window.attributes.apply { rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_SEAMLESS }
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (Manifest.permission.CAMERA !in missing) findLensesThenStart()
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) audioOn = false
        // A recreate (layout switch) keeps the launching intent; its adb commands already ran.
        if (savedInstanceState == null && !staleLaunch(intent)) handleCommands(intent)
        // Opened with a preset file from another app (not again when Android restores the task).
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            incomingFile(intent)?.let { uri -> info.post { importFile(uri) } }
        }
    }

    /**
     * An intent this activity was already created with: Android restarts a task's first activity
     * with the intent that made the task (from recents, or the launcher bringing the task back
     * after the process died), so an adb test's settings came back over the owner's: Record went
     * back to Log, Photo mode came on (2026-11-01). Remembered per launch; a fresh adb intent
     * reaches a running task through [onNewIntent] instead.
     */
    private fun staleLaunch(intent: Intent?): Boolean {
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return true
        if (intent.hasCategory(Intent.CATEGORY_LAUNCHER) || intent.extras == null) return false
        val key = intent.toUri(0)
        if (prefs.getString("lastLaunch", null) == key) return true
        prefs.edit().putString("lastLaunch", key).apply()
        return false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleCommands(intent)
        incomingFile(intent)?.let { importFile(it) }
    }

    /** The file another app opened AuthRec with or shared to it (a preset), if any. */
    private fun incomingFile(intent: Intent?): Uri? = when (intent?.action) {
        Intent.ACTION_VIEW -> intent.data
        Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        else -> null
    }

    // ---- Preferences ----

    private fun loadPrefs() {
        profiles = Profile.load(prefs)
        shelved = prefs.getStringSet("shelved", emptySet())!!.toSet()
        simple = prefs.getBoolean("simple", true)
        photo = !simple && prefs.getBoolean("photo", false)
        photoRaw = prefs.getBoolean("photoRaw", false)
        haptics = prefs.getBoolean("haptics", true)
        zoomLens = prefs.getBoolean("zoomLens", true)
        infoLevel = runCatching { InfoLevel.valueOf(prefs.getString("infoLevel", null)!!) }.getOrDefault(InfoLevel.FULL)
        lutSoften = prefs.getBoolean("lutSoften", false)
        photoNr = prefs.getInt("photoNr", 2).coerceIn(0, 3)
        photoTexture = prefs.getInt("photoTexture", 0)
        photoClarity = prefs.getInt("photoClarity", 0)
        photoDehaze = prefs.getInt("photoDehaze", 0)
        classicUi = prefs.getString("uiStyle", "glass") == "classic"
        aspect = runCatching { FrameAspect.valueOf(prefs.getString("aspect", null)!!) }.getOrDefault(FrameAspect.OPEN_GATE)
        viewFill = prefs.getBoolean("viewFill", false)
        profile = runCatching { LogProfile.valueOf(prefs.getString("profile", null)!!) }.getOrDefault(LogProfile.APPLE_LOG)
        codec = runCatching { VideoCodec.valueOf(prefs.getString("codec", null)!!) }.getOrDefault(VideoCodec.HEVC_10)
        source = runCatching { Source.valueOf(prefs.getString("source", null)!!) }.getOrDefault(Source.RAW)
        ispLook = runCatching { IspLook.valueOf(prefs.getString("ispLook", null)!!) }.getOrDefault(IspLook.NATURAL)
        bitrateMbps = prefs.getInt("bitrate", 150)
        bakeLut = prefs.getBoolean("recordLook", true)
        cleanup = prefs.getInt("cleanup", 2)
        nrFast = prefs.getBoolean("nrFast", false)
        evoOn = prefs.getBoolean("evo", false)
        evoStrength = prefs.getInt("evoStrength", 1).coerceIn(0, 3)
        if (prefs.contains("edrOn")) {
            edrOn = prefs.getBoolean("edrOn", false)
            edrHighlights = prefs.getInt("edrHi", EDR_HIGHLIGHTS)
            edrShadows = prefs.getInt("edrLo", EDR_SHADOWS)
        } else {
            // 0.2.2's "Balance" (toneHi / toneLo); its old default becomes eDR's slightly stronger one.
            val hi = prefs.getInt("toneHi", 0)
            val lo = prefs.getInt("toneLo", 0)
            edrOn = hi != 0 || lo != 0
            if (edrOn && !(hi == -60 && lo == 30)) {
                edrHighlights = hi
                edrShadows = lo
            }
        }
        lutStrength = prefs.getInt("lutStrength", 100)
        saturationPct = prefs.getInt("saturation", 100)
        vibrancePct = prefs.getInt("vibrance", 0)
        wbWarmth = prefs.getInt("wbWarm", 0)
        wbTint = prefs.getInt("wbTint", 0)
        mirrorFront = prefs.getBoolean("mirrorFront", false)
        superpixel = prefs.getBoolean("superpixel", false)
        audioOn = prefs.getBoolean("audio", true)
        capture = capture.copy(fps = prefs.getInt("fps", 30), longExposure = photo)
        exposureEv = prefs.getFloat("exposureEv", 0f)
        limits = PriorityLimits(
            prefs.getLong("prioFastestNs", limits.fastestNs), prefs.getLong("prioSlowestNs", limits.slowestNs),
            prefs.getInt("prioIsoMin", limits.isoMin), prefs.getInt("prioIsoMax", limits.isoMax),
            prefs.getBoolean("prioLowIso", limits.preferLowIso),
        )
    }

    private fun savePrefs() {
        prefs.edit()
            .putBoolean("simple", simple)
            .putBoolean("photo", photo)
            .putBoolean("photoRaw", photoRaw)
            .putBoolean("haptics", haptics)
            .putBoolean("zoomLens", zoomLens)
            .putString("infoLevel", infoLevel.name)
            .putBoolean("lutSoften", lutSoften)
            .putInt("photoNr", photoNr)
            .putInt("photoTexture", photoTexture)
            .putInt("photoClarity", photoClarity)
            .putInt("photoDehaze", photoDehaze)
            .putString("uiStyle", if (classicUi) "classic" else "glass")
            .putString("aspect", aspect.name)
            .putBoolean("viewFill", viewFill)
            .putString("profile", profile.name)
            .putString("codec", codec.name)
            .putString("source", source.name)
            .putString("ispLook", ispLook.name)
            .putInt("bitrate", bitrateMbps)
            .putBoolean("recordLook", bakeLut)
            .putInt("cleanup", cleanup)
            .putBoolean("nrFast", nrFast)
            .putBoolean("edrOn", edrOn)
            .putBoolean("evo", evoOn)
            .putInt("evoStrength", evoStrength)
            .putInt("edrHi", edrHighlights)
            .putInt("edrLo", edrShadows)
            .remove("toneHi")
            .remove("toneLo")
            .putInt("lutStrength", lutStrength)
            .putInt("saturation", saturationPct)
            .putInt("vibrance", vibrancePct)
            .putInt("wbWarm", wbWarmth)
            .putInt("wbTint", wbTint)
            .putBoolean("mirrorFront", mirrorFront)
            .putBoolean("superpixel", superpixel)
            .putBoolean("audio", audioOn)
            .putInt("fps", capture.fps)
            .putFloat("exposureEv", exposureEv)
            .putLong("prioFastestNs", limits.fastestNs)
            .putLong("prioSlowestNs", limits.slowestNs)
            .putInt("prioIsoMin", limits.isoMin)
            .putInt("prioIsoMax", limits.isoMax)
            .putBoolean("prioLowIso", limits.preferLowIso)
            .putString("view", views.getOrNull(viewIndex)?.label)
            .apply()
    }

    // ---- UI ----

    /**
     * Builds the views both layouts share (preview with its gestures, info text, focus square,
     * EV slider, manual focus bar, priority limits), then the chosen layout around them.
     */
    private fun buildUi() {
        kit = UiKit(this, glass = !classicUi)
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surface = Triple(holder, width, height)
                attachSurface()
                if (stageReady) stage?.attach(holder.surface, width, height)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surface = null
                renderer?.detachSurface()
                ispRenderer?.detachSurface()
                stage?.detach()
            }
        })
        // Tap: focus and meter there, and keep tracking it. Long-press: lock focus there.
        // Double-tap: back to automatic focus on the whole scene.
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { onPreviewTap(e.x, e.y, lock = false); return true }
            override fun onLongPress(e: MotionEvent) = onPreviewTap(e.x, e.y, lock = true)
            override fun onDoubleTap(e: MotionEvent): Boolean { resetFocusToAuto(); return true }
        })
        // Pinch: zoom. A pinch's fingers aren't taps: the tap detector is told the touch was cancelled.
        val pinch = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                zoomBy(d.scaleFactor)
                return true
            }
        })
        var pinching = false
        surfaceView.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (pinch.isInProgress && !pinching) {
                pinching = true
                MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }.also { gestures.onTouchEvent(it); it.recycle() }
            }
            if (!pinching) gestures.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) pinching = false
            true
        }

        info = com.authrec.ui.RimText(this).apply {
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            textSize = if (classicUi) 12f else 11.5f
        }
        focusSquare = View(this).apply {
            background = GradientDrawable().apply { setStroke(4, Color.WHITE) }
            visibility = View.GONE
        }
        exposureSlider = ExposureSlider(this, glass = !classicUi) { ev -> setExposureEv(ev, fromSlider = true) }
        focusBar = buildFocusBar()
        priorityPanel = buildPriorityPanel()

        ui = if (classicUi) ClassicUi(this) else GlassUi(this)
        setContentView(ui.root)
        updateUi()
        applyPose()
    }

    private fun buildFocusBar(): LinearLayout {
        focusLabel = kit.label(size = 12f).apply { minWidth = dp(76) }
        focusSeek = kit.seekBar(1000, 0).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val min = camera?.info?.minFocusDiopters ?: return
                    // Squared so the far end (where most shots live) gets more travel.
                    setCapture(capture.copy(focusDiopters = min * (p / 1000f) * (p / 1000f)), updateUiNow = false)
                    updateFocusLabel()
                }
                override fun onStartTrackingTouch(sb: SeekBar) = Unit
                override fun onStopTrackingTouch(sb: SeekBar) = Unit
            })
        }
        return kit.panel().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (classicUi) setPadding(32, 8, 32, 8)
            addView(focusLabel)
            addView(focusSeek, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }

    internal fun setExposureEv(ev: Float, fromSlider: Boolean = false) {
        exposureEv = (Math.round(ev * 10) / 10f).coerceIn(-EV_RANGE, EV_RANGE)
        applyExposure()
        updateUi()
        // While dragging, save once the finger has settled.
        info.removeCallbacks(saveSoon)
        if (fromSlider) info.postDelayed(saveSoon, 1000) else savePrefs()
    }

    private val saveSoon = Runnable { savePrefs() }

    /** Saves a second after the last change (sliders send many). */
    private fun saveSoon() {
        info.removeCallbacks(saveSoon)
        info.postDelayed(saveSoon, 1000)
    }

    /** eDR on/off with the current curve. */
    internal fun setMirrorFront(on: Boolean) {
        mirrorFront = on
        renderer?.mirror = mirrored()
        ispRenderer?.mirror = mirrored()
        updateUi()
        saveSoon()
    }

    /** Whether the current lens is shown mirrored. */
    private fun mirrored() = mirrorFront && (camera?.info?.front ?: ispCamera?.front) == true

    /**
     * How the phone is held, in OrientationEventListener's degrees snapped to quarter turns
     * (0 = upright portrait, 270 = the landscape the screen is locked to); -1 = unknown (flat).
     * The screen stays landscape, so a clip filmed with the phone upright came out sideways in a
     * 4:3 landscape frame (owner, 2026-10-15); it now carries a rotation for players instead.
     */
    @Volatile private var heldDegrees = -1
    /** Debug (adb editframe / editor): the editor's frame from a file; which of its variants opens. */
    private var debugEditFrame: File? = null
    private var debugEditorStyle: String? = null
    /** Debug (adb turn): the pose is the one the hook gave, whatever the sensor says, until turn=-1. */
    private var debugPose = false

    private val orientationListener by lazy {
        object : android.view.OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (debugPose) return
                if (degrees == ORIENTATION_UNKNOWN) return // flat: keep the last pose
                val snapped = ((degrees + 45) / 90 % 4) * 90
                // Near a diagonal, keep the current pose (no flicking between two).
                val off = abs(((degrees - heldDegrees + 540) % 360) - 180)
                if ((heldDegrees < 0 || off > 60) && snapped != heldDegrees) {
                    heldDegrees = snapped
                    info.removeCallbacks(poseCheck)
                    info.postDelayed(poseCheck, 250)
                }
            }
        }
    }

    /**
     * Clockwise turn players should give a recording started now (MediaMuxer.setOrientationHint):
     * the frames are the sensor's image (with the half turn the renderer bakes in when the screen
     * shows it that way), upright in one pose of the phone; held another way, the file says by
     * how much. A mirrored front recording turns the other way round.
     */
    private fun recordingRotation(): Int {
        val turn = frameTurn(baked = true)
        val front = (camera?.info?.front ?: ispCamera?.front) == true
        return if (front && !mirrored()) (360 - turn) % 360 else turn
    }

    /**
     * How far the phone is turned clockwise from the pose its camera's frames are upright in:
     * the sensor's own image ([baked] false: a RAW file), or as the renderer hands it to a
     * recording or photo (a half turn baked in where the screen shows the image turned by one).
     * From the sensor's mounting, not the screen: the screen turns with the phone now. With the
     * pose unknown (flat on a table) the phone counts as held the way the screen is.
     */
    private fun frameTurn(baked: Boolean): Int {
        val front = camera?.info?.front ?: ispCamera?.front ?: return 0
        val mounted = camera?.info?.sensorOrientation ?: ispCamera?.sensorOrientation ?: return 0
        val held = heldDegrees.takeIf { it >= 0 } ?: ((360 - display.rotation * 90) % 360)
        val half = if (baked && displayQuarterTurns == 2) 180 else 0
        val upright = if (front) (mounted + half) % 360 else (360 - mounted + half) % 360
        return (held - upright + 360) % 360
    }

    /**
     * The screen follows the phone's pose (Glass): once it has settled, and never while a clip
     * records or a burst is taken, so a clip's controls stay the way they started (owner: "in video
     * if recording cant go vertical mid record"). It catches up when it's over.
     */
    private val poseCheck = Runnable { applyPose() }

    private fun applyPose() {
        if (!::ui.isInitialized || recorder != null || warmingUp || stopping || photoBusy) return
        if (!ui.rotatesWithScreen) {
            if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            return
        }
        // The screen turns with the phone, so what the system draws or captures (dialogs, menus,
        // screenshots) is the way up the controls are (owner, 2026-12-19: screenshots came out
        // sideways while only the controls' layer turned). Unknown (flat): it stays as it is.
        val want = when (heldDegrees) {
            0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            90 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            270 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> return
        }
        if (requestedOrientation != want) requestedOrientation = want
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::ui.isInitialized) ui.onScreenTurned()
    }

    internal fun setEdr(on: Boolean) {
        edrOn = on
        applyTone()
        updateUi()
        saveSoon()
    }

    internal fun setEvo(on: Boolean) {
        evoOn = on
        applyEvo()
        updateUi()
        saveSoon()
    }

    internal fun setEvoStrength(level: Int) {
        evoStrength = level.coerceIn(0, 3)
        applyEvo()
        settingsChanged()
    }

    internal fun evoStrengthLabel() = arrayOf("gentle", "balanced", "strong", "extra")[evoStrength]

    /** Tells the renderer whether EVO runs and what counts as white (the view's, and a clip's). */
    private fun applyEvo() {
        val r = renderer ?: return
        r.evoStrength = evoStrength
        r.evoMode = when {
            !evoOn || capture.ae == AeMode.MANUAL -> Evo.Mode.OFF
            // Locked means locked; and a burst's frames must match each other.
            capture.ae == AeMode.LOCKED || photoBusy -> Evo.Mode.HOLD
            else -> Evo.Mode.RUN
        }
        r.evoQuick = photo
        val tone = viewTone()
        r.evoTone = tone
        val white = tone.white
        r.evoRecordedWhite = if (bakeLut || simple || photo) white else Evo.LOG_WHITE
    }

    /** The look as last given to the renderer (null: the plain log view), for [viewTone]. */
    private var viewLut: CubeLut? = null
    private var toneKey: List<Any?>? = null
    private var toneValue: Evo.Tone? = null

    /**
     * How the current view shows each scene brightness (Evo.toneOfLook), worked out again when the
     * look, its strength, the log profile, eDR or Dehaze change.
     */
    private fun viewTone(): Evo.Tone {
        val edr = edrOn && edrAvailable()
        val input = renderer?.lutInput
        val dehaze = if (simple) 0 else photoDehaze
        val key = listOf(viewLut, profile, input, lutStrength, if (edr) edrHighlights else 0, if (edr) edrShadows else 0, dehaze)
        toneValue?.takeIf { key == toneKey }?.let { return it }
        val tone = Evo.toneOfLook(viewLut, profile, input, lutStrength / 100f,
            if (edr) edrHighlights / 100f else 0f, if (edr) edrShadows / 100f else 0f, dehaze / 100f)
        toneKey = key
        toneValue = tone
        if (evoOn) EventLog.log("EVO: \"${currentView()?.label}\"${if (dehaze != 0) " with Dehaze %+d".format(dehaze) else ""} goes white " +
            "%.1f stops over middle grey and shows middle grey at %.0f %%".format(kotlin.math.log2(tone.white / 0.18f), tone.at(0f) * 100))
        return tone
    }

    /** What EVO is doing, for the controls: null when off or at rest, else its shift of the picture in EV. */
    /** EVO is switched on but has nothing to work with: exposure is Manual. */
    internal fun evoIdle() = evoOn && renderer?.evoMode == Evo.Mode.OFF

    internal fun evoShift(): Float? = renderer?.takeIf { evoOn }?.let { r ->
        val shown = r.evoViewEv
        val sensor = r.evoSensorEv
        (if (abs(shown) >= 0.05f) shown else sensor).takeIf { abs(it) >= 0.05f }
    }

    /** Shapes the eDR curve (both −100..100) and switches it on. */
    internal fun setEdrCurve(highlights: Int, shadows: Int) {
        edrHighlights = highlights.coerceIn(-100, 100)
        edrShadows = shadows.coerceIn(-100, 100)
        edrOn = true
        applyTone()
        updateUi()
        saveSoon()
    }

    internal fun resetEdrCurve() = setEdrCurve(EDR_HIGHLIGHTS, EDR_SHADOWS)

    private fun applyTone() {
        renderer?.toneHighlights = if (edrOn) edrHighlights / 100f else 0f
        renderer?.toneShadows = if (edrOn) edrShadows / 100f else 0f
        ispRenderer?.toneHighlights = if (edrOn) edrHighlights / 100f else 0f
        ispRenderer?.toneShadows = if (edrOn) edrShadows / 100f else 0f
    }

    /** LUT strength (0..100 %), saturation (0..200 %), vibrance (−100..100) of the view. */
    internal fun setLookAdjust(strength: Int = lutStrength, saturation: Int = saturationPct, vibrance: Int = vibrancePct) {
        lutStrength = strength.coerceIn(0, 100)
        saturationPct = saturation.coerceIn(0, 200)
        vibrancePct = vibrance.coerceIn(-100, 100)
        applyLookAdjust()
        updateUi()
        saveSoon()
    }

    private fun applyLookAdjust() {
        renderer?.lutStrength = lutStrength / 100f
        renderer?.saturation = saturationPct / 100f
        renderer?.vibrance = vibrancePct / 100f
        ispRenderer?.let {
            it.lutStrength = lutStrength / 100f
            it.saturation = saturationPct / 100f
            it.vibrance = vibrancePct / 100f
        }
    }

    /**
     * White balance trim on top of the ISP's AWB (Xiaomi's leans green or magenta now and then):
     * warmth ±100 = about ±0.5 EV between red and blue, tint ±100 = ±0.25 EV of green (+ = magenta).
     * Applied like the ISP's own gains, so it's in the recorded log as well.
     */
    internal fun setWbShift(warmth: Int, tint: Int) {
        wbWarmth = warmth.coerceIn(-100, 100)
        wbTint = tint.coerceIn(-100, 100)
        applyWbShift()
        updateUi()
        saveSoon()
    }

    private fun applyWbShift() {
        val w = Math.pow(2.0, wbWarmth / 100.0 * 0.25).toFloat()
        val g = Math.pow(2.0, -wbTint / 100.0 * 0.25).toFloat()
        renderer?.wbShift = floatArrayOf(w, g, g, 1f / w)
    }

    /** Routes [exposureEv] to sensor exposure or digital gain depending on the AE mode. */
    private fun applyExposure() {
        ispCamera?.let { cam ->
            // The ISP source: whole AE steps to the camera, the rest as gain before our log curve.
            val steps = Math.round(exposureEv / cam.evStep).coerceIn(cam.evRange.lower, cam.evRange.upper)
            ispRenderer?.gainEv = exposureEv - steps * cam.evStep
            if (steps != ispEvSteps) {
                ispEvSteps = steps
                cam.update(ispModes())
            }
            return
        }
        val r = renderer
        // The auto gain follows the ISP's rendering, which only means something while the ISP runs
        // AE uncompensated: the ISP's tone mapping partly undoes exposure compensation, and a
        // gain chasing it would cancel the user's EV. So it learns at EV 0 in AUTO and holds otherwise.
        // EVO's real exposure rides on AE compensation too (Auto; Locked keeps what it had).
        // Where the app exposes the lens itself, all of that is as in Priority.
        val auto = capture.ae == AeMode.AUTO || capture.ae == AeMode.LOCKED
        val byApp = auto && r?.meter != null
        val evoSensor = if (auto && !byApp) evoSensorEv else 0f
        r?.autoGainFrozen = !auto || byApp || abs(exposureEv) > 0.05f || evoSensor != 0f
        r?.nightLimit = capture.ae != AeMode.MANUAL
        r?.levelHeld = capture.ae == AeMode.LOCKED
        val evoAllowed = auto && !byApp
        // The renderer takes these as one set per frame (Renderer.Exposure).
        when (if (byApp) AeMode.PRIORITY else capture.ae) {
            AeMode.AUTO, AeMode.LOCKED -> {
                val info = camera?.info
                val step = info?.evStep ?: (1f / 3)
                // Rounded apart: the user's 0.1 EV and EVO's whole steps mustn't swallow each other.
                // The user's EV past the range is digital gain: EVO's steps count from the end of
                // the range, not from there (they were swallowed, and the picture evened out against
                // a step the sensor never took).
                val lowest = info?.evRange?.lower ?: 0
                val highest = info?.evRange?.upper ?: 0
                val user = Math.round(exposureEv / step).coerceIn(lowest, highest)
                val steps = (user + Math.round(evoSensor / step)).coerceIn(lowest, highest)
                // The picture gets the user's EV; what the sensor got of it and of EVO's is evened
                // out digitally (the renderer adds EVO's view shift and the frames still on their way).
                r?.exposure = Renderer.Exposure(offsetEv = exposureEv - steps * step, sensorCompEv = steps * step, aeCompEv = steps * step,
                    evoGrantedEv = (steps - user) * step, evoUserEv = exposureEv, evoSensorAllowed = evoAllowed)
                if (steps != capture.evSteps) setCapture(capture.copy(evSteps = steps), updateUiNow = false)
            }
            // The loop's target carries the user's EV (the app's auto exposure says how much of it so far: the
            // night limit would take the rest for a darker scene).
            AeMode.PRIORITY -> r?.exposure = Renderer.Exposure(sensorCompEv = if (byApp) appEvDone else exposureEv, evoUserEv = exposureEv, evoSensorAllowed = evoAllowed)
            AeMode.MANUAL -> r?.exposure = Renderer.Exposure(offsetEv = exposureEv, evoUserEv = exposureEv, evoSensorAllowed = evoAllowed)
        }
        applyEvo()
    }

    private fun updateFocusLabel() {
        val d = capture.focusDiopters
        focusLabel.text = "MF  " + if (d < 0.05f) "∞" else "%.2f m".format(1 / d)
    }

    internal fun hasAfLens() = (camera?.info?.minFocusDiopters
        ?: ispCamera?.characteristics?.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 1f) > 0f

    /** Manual focus (Pro, on a lens that can focus): the focus bar and peaking show. */
    internal val manualFocus get() = capture.af == AfMode.MANUAL && !simple && hasAfLens()

    /** The AF state as the controls name it. */
    internal fun afLabel() = when (capture.af) {
        AfMode.CONTINUOUS -> "AF: Auto"
        AfMode.TAP -> if (tapTracking) "AF: Auto" else "AF: Locked"
        AfMode.MANUAL -> "MF"
        AfMode.SOFTWARE -> if (softContinuous) "AF: Auto" else "AF: Locked"
    }

    internal fun aeLabel() = when (capture.ae) {
        AeMode.AUTO -> "AE: Auto"
        AeMode.LOCKED -> "AE: Locked"
        AeMode.MANUAL -> "Manual"
        AeMode.PRIORITY -> "AE: Priority"
    }

    internal fun cleanupLabel() = when (cleanup) {
        0 -> "Clean: off"
        1 -> "Clean: pixels"
        2 -> "Clean: + colour"
        else -> "Clean: + colour+"
    }

    internal fun currentView() = views.getOrNull(viewIndex)

    /** Where the Glass layout's controls are (surface px), for the blurred backdrop behind them. */
    private var glassRects: List<com.authrec.gl.GlassRect> = emptyList()

    internal fun setGlassRects(rects: List<com.authrec.gl.GlassRect>) {
        glassRects = rects
        renderer?.glassRects = rects
        ispRenderer?.glassRects = rects
        stage?.glassRects = rects
    }

    /** Debug (adb `scene` + `stage`): a picture in the camera's place, the camera off. See [com.authrec.gl.SceneStage]. */
    private var stage: com.authrec.gl.SceneStage? = null
    /** The renderer before the stage has let go of the surface (see [enterStage]). */
    private var stageReady = false

    private fun enterStage(path: String) {
        // The camera and its renderer go for good (until the activity is made anew): the stage
        // draws on the preview surface, and a surface takes one EGL window surface at a time.
        info.removeCallbacks(retryCamera)
        retryPending = false
        camera?.close()
        val old = renderer
        old?.release()
        renderer = null
        camera?.release()
        camera = null
        // The ISP source's pair too (its release waits for its GL thread to let go of the surface).
        ispCamera?.close()
        ispCamera = null
        ispRenderer?.release()
        ispRenderer = null
        stage?.release()
        val s = com.authrec.gl.SceneStage(path)
        s.glassRects = glassRects
        stage = s
        applyAspect()
        stageReady = false
        // A renderer still starting up (seconds on the emulator, longer than release() waits) has
        // the surface's attach waiting on its thread; had the stage taken the surface by then, that
        // attach failed and took the app down (EGL_BAD_ALLOC). So the stage waits for it to be gone.
        object : Runnable {
            override fun run() {
                if (stage !== s) return
                if (old != null && !old.released) {
                    info.postDelayed(this, 100)
                    return
                }
                stageReady = true
                surface?.let { (holder, w, h) -> s.attach(holder.surface, w, h) }
            }
        }.run()
        showMessage("Simulated scene: ${java.io.File(path).name} (no camera)")
    }

    /** eDR shapes looks and LUTs; the plain log view shows the log as recorded. */
    internal fun edrAvailable() = currentView() !is ViewEntry.LogView

    internal fun updateUi() {
        if (!::ui.isInitialized) return
        syncResolution()
        applyEvo()
        val mf = manualFocus
        focusBar.visibility = if (mf) View.VISIBLE else View.GONE
        if (mf) {
            val min = camera?.info?.minFocusDiopters ?: 0f
            if (min > 0) focusSeek.progress = (kotlin.math.sqrt(capture.focusDiopters / min) * 1000).toInt()
            updateFocusLabel()
        }
        renderer?.peaking = mf
        if (mf) focusSquare.visibility = View.GONE
        exposureSlider.setValue(exposureEv)
        exposureSlider.sensorRange = when (if (renderer?.meter != null && capture.ae == AeMode.AUTO) AeMode.PRIORITY else capture.ae) {
            // Beyond the AE compensation range the rest is digital gain.
            AeMode.AUTO, AeMode.LOCKED -> camera?.info?.let { it.evRange.lower * it.evStep..it.evRange.upper * it.evStep }
                ?: ispCamera?.let { it.evRange.lower * it.evStep..it.evRange.upper * it.evStep } ?: -EV_RANGE..EV_RANGE
            AeMode.PRIORITY -> -EV_RANGE..EV_RANGE
            AeMode.MANUAL -> 0f..0f // all digital gain: ISO and shutter are set by hand
        }
        // Classic's panel of steppers; Glass shows the limits inside its Exposure panel.
        priorityPanel.visibility = if (classicUi && !simple && capture.ae == AeMode.PRIORITY && priorityPanelOpen) View.VISIBLE else View.GONE
        updatePriorityPanel()
        ui.update()
    }

    internal fun settingsChanged() {
        savePrefs()
        updateUi()
    }

    internal fun setSimple(on: Boolean) = setMode(simple = on, photo = false)

    /** Photo mode (see [photo]); off goes back to Pro, whose controls it shares. */
    internal fun setPhoto(on: Boolean) = setMode(simple = false, photo = on)

    /** 0 Simple, 1 Pro, 2 Photo: the mode switches' choice. */
    internal val modeIndex get() = if (photo) 2 else if (simple) 0 else 1

    internal fun setModeIndex(i: Int) = when (i) {
        2 -> setPhoto(true)
        else -> setSimple(i == 0)
    }

    private fun setMode(simple: Boolean, photo: Boolean) {
        if (photoBusy || recorder != null || stopping) return
        if (photo) leaveUnproven()
        this.simple = simple
        this.photo = photo
        var c = capture.copy(longExposure = photo)
        // Simple is fully automatic.
        if (simple) c = c.copy(ae = AeMode.AUTO, af = AfMode.CONTINUOUS, focusPoint = null, evSteps = 0, awbLock = false)
        // Back from Photo's long shutters: a video frame holds at most 1/fps.
        if (!photo) c = c.copy(exposureNs = c.exposureNs.coerceAtMost(1_000_000_000L / c.fps))
        setCapture(c)
        applyPhotoFinish()
        settingsChanged()
        // Photos are developed from RAW whatever the video source is.
        if (wantIsp() != ispRunning && (camera != null || ispCamera != null) && !scanning) restartPipeline()
    }

    /**
     * Texture, Clarity and Dehaze (−100..100), part of the view like the look: the viewfinder shows
     * them, photos and recordings with the look baked in get them (owner: "could [they] be added to
     * video"); log recordings don't. Pro and Photo only: Simple stays plain.
     */
    internal fun setPhotoFinish(texture: Int = photoTexture, clarity: Int = photoClarity, dehaze: Int = photoDehaze) {
        photoTexture = texture.coerceIn(-100, 100)
        photoClarity = clarity.coerceIn(-100, 100)
        photoDehaze = dehaze.coerceIn(-100, 100)
        applyPhotoFinish()
        updateUi()
        saveSoon()
    }

    private fun applyPhotoFinish() {
        renderer?.photoMode = photo
        renderer?.dialsActive = !simple
        renderer?.photoTexture = photoTexture / 100f
        renderer?.photoClarity = photoClarity / 100f
        renderer?.photoDehaze = photoDehaze / 100f
        renderer?.photoNrStrength = PHOTO_NR_STRENGTHS[photoNr]
    }

    /** The current lens has a flash unit the torch can use (the front cameras don't). */
    internal fun torchAvailable() = camera?.hasTorch == true

    /**
     * The torch (a steady light for video and photos), while the app has the camera; not kept
     * across launches. On/off only (owner): brightness is up to each phone's HAL, and the X14
     * refuses it while an app has the camera (one level in a session; the flashlight API's 100
     * fail on every id with "existing camera user" / "insufficient resources", tested 2026-11-01).
     */
    internal fun setTorch(on: Boolean) {
        if (on == capture.torch) return
        EventLog.log("Torch ${if (on) "on" else "off"} (lens ${lenses.getOrNull(lensIndex)?.key})")
        setCapture(capture.copy(torch = on))
    }

    internal fun setPhotoRaw(on: Boolean) {
        photoRaw = on
        settingsChanged()
    }

    internal fun setPhotoNr(level: Int) {
        photoNr = level.coerceIn(0, 3)
        applyPhotoFinish()
        settingsChanged()
    }

    internal fun setHaptics(on: Boolean) {
        haptics = on
        settingsChanged()
    }

    internal fun setZoomLens(on: Boolean) {
        zoomLens = on
        settingsChanged()
    }

    /**
     * How much the text over the image says in Pro and Photo (owner, 2026-12-21: "Right now it spits
     * basically everything out"). Basic: ISO and shutter. Standard: also the frame, what is recorded
     * and EVO, without the workings (profile, gain, fps, frame time). Warnings (heat, limits, lost
     * frames) and passing messages show at every level: a phone about to stop the clip has to say so.
     */
    internal enum class InfoLevel(val label: String) { OFF("Off"), BASIC("Basic"), STANDARD("Standard"), FULL("Full") }
    internal var infoLevel = InfoLevel.FULL
        private set

    internal fun cycleInfoLevel() = setInfoLevel(InfoLevel.entries[(infoLevel.ordinal + 1) % InfoLevel.entries.size])

    internal fun setInfoLevel(l: InfoLevel) {
        infoLevel = l
        settingsChanged()
    }

    internal fun setLutSoften(on: Boolean) {
        if (on == lutSoften) return
        lutSoften = on
        applyView()
        settingsChanged()
    }

    /** Switches between the Glass and Classic layouts (the screen is rebuilt; the camera reopens). */
    internal fun setClassicUi(on: Boolean) {
        if (on == classicUi || recording) return
        classicUi = on
        savePrefs()
        recreate()
    }

    internal fun cycleFps() = setCapture(capture.copy(fps = when (capture.fps) { 24 -> 25; 25 -> 30; else -> 24 }))
    internal fun setFps(fps: Int) = setCapture(capture.copy(fps = fps))
    internal fun cycleCodec() {
        val offered = VideoCodec.entries.filter { codecOffered(it) }
        setCodec(offered[(offered.indexOf(effectiveCodec()) + 1) % offered.size])
    }

    /** False once the GPU turned out unable to hand the encoder 10-bit frames ([Renderer.tenBitRecording]). */
    internal fun codecOffered(c: VideoCodec) = !c.tenBit || renderer?.tenBitRecording != false

    /** What a recording uses: the 8-bit HEVC where 10-bit isn't possible (the setting stays). */
    internal fun effectiveCodec() = if (codecOffered(codec)) codec else VideoCodec.HEVC_8
    internal fun setCodec(c: VideoCodec) {
        codec = c
        settingsChanged()
        // The renderer's GL config is made for the recording's bit depth (EglCore): rebuild it for
        // the other one, or recordings would need a second GL context (Adreno crashed with that).
        val wantTenBit = c.tenBit && recordingLimits?.tenBit != false
        if (wantTenBit != rendererTenBit && recorder == null && !stopping && (renderer != null || ispRenderer != null) && !scanning) restartPipeline()
    }

    /** The bit depth the current renderer's GL config was made for. */
    private var rendererTenBit = false
    /** Bitrates offered for the current resolution: 2K needs far less (owner asked for 25 and 75). */
    internal fun bitrateOptions(): List<Int> {
        val all = if (effectiveSuperpixel() || !twoKOffered()) BITRATES_2K else BITRATES_4K
        val cap = recordingLimits?.maxMbps ?: 0
        return if (cap <= 0) all else all.filter { it <= cap * 1.1 }.ifEmpty { listOf(all.first()) }
    }

    internal fun cycleBitrate() {
        val options = bitrateOptions()
        setBitrate(options[(options.indexOf(bitrateMbps) + 1) % options.size])
    }

    internal fun setBitrate(mbps: Int) { bitrateMbps = mbps; settingsChanged() }
    internal fun setBake(on: Boolean) { bakeLut = on; settingsChanged() }
    internal fun cycleCleanup() = setCleanup((cleanup + 1) % 4)
    internal fun setCleanup(level: Int) {
        cleanup = level.coerceIn(0, 3)
        Renderer.qualityTooMuch = false
        renderer?.cleanup = cleanup
        settingsChanged()
    }
    internal fun setNrFast(on: Boolean) {
        nrFast = on
        Renderer.qualityTooMuch = false
        renderer?.nrFast = on
        settingsChanged()
    }
    internal fun toggleAwbLock() = setCapture(capture.copy(awbLock = !capture.awbLock))
    internal fun cycleAspect() = setAspect(FrameAspect.entries[(aspect.ordinal + 1) % FrameAspect.entries.size])
    internal fun setAspect(a: FrameAspect) {
        val before = viewPlace()
        aspect = a
        applyAspect()
        moveFocusSquare(before)
        settingsChanged()
    }

    internal fun setViewFill(on: Boolean) {
        val before = viewPlace()
        viewFill = on
        applyAspect()
        moveFocusSquare(before)
        settingsChanged()
    }

    /** Where the viewfinder shows the RAW camera's image (the renderer's own sums); null without a camera or surface. */
    private fun viewPlace(): Renderer.Placement? {
        val (_, vw, vh) = surface ?: return null
        val cam = camera ?: return null
        val w = cam.info.size.width.toFloat()
        val h = cam.info.size.height.toFloat()
        val quarter = displayQuarterTurns % 2 == 1
        return Renderer.place(if (quarter) h / w else w / h, frameSize(cam).third, bandAcross = !quarter, vw, vh, viewFill)
    }

    /** The image moved on screen (it was shown as [before]): the focus square goes with its spot, off screen if that did. */
    private fun moveFocusSquare(before: Renderer.Placement?) {
        val after = viewPlace()
        if (before == null || after == null || focusSquare.visibility != View.VISIBLE) return
        // Both rectangles are centred on the screen, so its middle stays and the rest scales about it.
        val (_, vw, vh) = surface ?: return
        val scaleX = (after.w / after.showX) / (before.w / before.showX)
        val scaleY = (after.h / after.showY) / (before.h / before.showY)
        focusSquare.translationX = vw / 2f + (focusSquare.translationX + 70 - vw / 2f) * scaleX - 70
        focusSquare.translationY = vh / 2f + (focusSquare.translationY + 70 - vh / 2f) * scaleY - 70
    }

    private fun applyAspect() {
        syncResolution()
        renderer?.viewFill = viewFill
        ispRenderer?.viewFill = viewFill
        // The stage's picture is cut 4:3 (no sensor to round to).
        stage?.let { it.frameKeep = (FrameAspect.OPEN_GATE.ratio / aspect.ratio).coerceAtMost(1f); it.viewFill = viewFill }
        ispCamera?.let { ispRenderer?.frameCrop = ispFrame(it).third }
        val cam = camera ?: return
        renderer?.frameCrop = frameSize(cam).third
    }

    /**
     * Recorded frame for the current resolution and [aspect]: width, height (multiples of 16, which
     * every encoder takes) and the share of the image's height it keeps.
     */
    internal fun frameSize(cam: RawCamera, twoK: Boolean = effectiveSuperpixel()): Triple<Int, Int, Float> {
        val w = if (twoK) cam.info.size.width / 2 else cam.info.size.width
        val h = if (twoK) cam.info.size.height / 2 else cam.info.size.height
        if (aspect.ratio <= w.toFloat() / h + 0.01f) return Triple(w, h, 1f)
        val cropH = (Math.round(w / aspect.ratio / 16f) * 16).coerceAtMost(h)
        return Triple(w, cropH, cropH.toFloat() / h)
    }
    /**
     * What a clip on [cam] records in 4K or 2K superpixel ([twoK]): the frame fitted to this phone's
     * encoder (its declared limits, then a box found when it put out nothing), as [startRecording] does.
     */
    private fun recordedSize(cam: RawCamera, twoK: Boolean): Pair<Int, Int> {
        val (fullW, fullH) = frameSize(cam, twoK)
        val (fitW, fitH) = Recorder.fitToEncoder(effectiveCodec().mime, fullW, fullH, capture.fps)
        return encoderBox?.let { (bw, bh) -> Recorder.fitInside(fitW, fitH, bw, bh) } ?: (fitW to fitH)
    }

    private var fourKKey: List<Any?>? = null
    private var fourKValue = true

    /**
     * Whether 4K records more than 2K superpixel on this lens. Where the encoder takes no more than
     * the 2K frame, 4K would develop four times the pixels for the same clip: the POCO M6 Pro's takes
     * 2560 px at most, so 4K came out at 1920×1440 and its GPU managed 52–74 ms a frame for it
     * (diagnostics 2026-11-07). 2K superpixel records it there instead (see [effectiveSuperpixel]).
     */
    internal fun fourKOffered(): Boolean {
        val cam = camera ?: return true
        val key = listOf(cam.info.size.width, cam.info.size.height, aspect, capture.fps, effectiveCodec(), encoderBox)
        if (key != fourKKey) {
            val (w4, h4) = recordedSize(cam, twoK = false)
            val (w2, h2) = recordedSize(cam, twoK = true)
            fourKValue = w4.toLong() * h4 * 10 > w2.toLong() * h2 * 11
            fourKKey = key
        }
        return fourKValue
    }

    /**
     * Whether 2K superpixel, one pixel from each 2×2 of the sensor, still is about 2K on this lens. A small
     * extra sensor records all it has instead: the Xiaomi 12's 5 MP macro made clips of 1296×972.
     */
    internal fun twoKOffered() = (camera?.info?.size?.width ?: 4096) >= 3000

    /** 2K superpixel as set, or where 4K wouldn't record more ([fourKOffered]), not where it'd be far less than 2K ([twoKOffered]); the setting stays. */
    internal fun effectiveSuperpixel() = (superpixel && twoKOffered()) || !fourKOffered()

    /**
     * The renderer and the bitrate follow [effectiveSuperpixel], which changes with the lens, frame
     * and frame rate; never mid-clip (the recorded size can't change).
     */
    private fun syncResolution() {
        if (recorder != null || stopping) return
        val twoK = effectiveSuperpixel()
        renderer?.let { if (it.superpixel != twoK) it.superpixel = twoK }
        // Keep the bitrate one this resolution offers (the nearest, e.g. 4K 150 → 2K 100).
        if (bitrateMbps !in bitrateOptions()) bitrateMbps = bitrateOptions().minBy { abs(it - bitrateMbps) }
    }

    internal fun togglePriorityPanel() {
        priorityPanelOpen = !priorityPanelOpen
        updateUi()
    }


    /** Closes whatever panel is open; false when none was. */
    private fun closePanels(): Boolean {
        // By what shows, not by [priorityPanelOpen]: Glass keeps that while its Exposure panel is
        // closed, and the next tap on the image was taken for closing it.
        val limits = priorityPanel.visibility == View.VISIBLE
        if (!ui.dismissPanels() && !limits) return false
        priorityPanelOpen = false
        updateUi()
        return true
    }

    private var backCloses: android.window.OnBackInvokedCallback? = null

    /**
     * With a panel open Back closes it; it used to leave the app (and end a clip). The callback is
     * there only while one is open, so Back is the system's own otherwise.
     */
    internal fun syncBack() {
        if (android.os.Build.VERSION.SDK_INT < 33 || !::ui.isInitialized) return
        val open = ui.panelOpen
        if (open == (backCloses != null)) return
        if (open) backCloses = android.window.OnBackInvokedCallback { closePanels() }.also {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
        } else {
            backCloses?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCloses = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::ui.isInitialized && closePanels()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---- Focus ----

    private fun onPreviewTap(x: Float, y: Float, lock: Boolean) {
        // A tap on the image first dismisses any open panel.
        if (closePanels()) return
        val (_, _, vh) = surface ?: return
        val place = viewPlace() ?: return
        if (capture.af == AfMode.MANUAL && !simple) return
        // Undo the preview's placement (letterboxed, or the frame filling the screen), then the
        // display rotation, to get image coordinates. Its rectangle is in GL pixels, counted from
        // the bottom.
        var u = (x - place.x) / place.w
        var v = (y - (vh - place.y - place.h)) / place.h
        if (u !in 0f..1f || v !in 0f..1f) return
        // The screen shows the image's middle showX × showY (Fill), and of that the middle 1/zoom.
        val z = renderer?.zoom?.coerceAtLeast(1f) ?: 1f
        u = 0.5f + (u - 0.5f) * place.showX / z
        v = 0.5f + (v - 0.5f) * place.showY / z
        if (mirrored()) u = 1 - u
        repeat(displayQuarterTurns) { val t = u; u = v; v = 1 - t }

        focusAt(u, v, lock)
        // Stays while focus follows (white, dimmed after a moment) or is locked (yellow) at that spot.
        focusSquare.apply {
            translationX = x - 70
            translationY = y - 70
            (background as GradientDrawable).setStroke(if (lock) 6 else 4, if (lock) Color.YELLOW else Color.WHITE)
            animate().cancel()
            alpha = 1f
            visibility = View.VISIBLE
            animate().alpha(if (lock) 1f else 0.45f).setStartDelay(1200).setDuration(400).start()
        }
        if (lock && haptics) performHapticFeedbackCompat()
        updateUi()
    }

    private fun performHapticFeedbackCompat() =
        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)

    /** Whether exposure, white balance and focus are all automatic (nothing for [resetCapture] to do). */
    internal fun captureAtDefaults() = capture.ae == AeMode.AUTO && exposureEv == 0f && !capture.awbLock &&
        wbWarmth == 0 && wbTint == 0 && capture.af != AfMode.MANUAL && capture.focusPoint == null &&
        focusSquare.visibility != View.VISIBLE

    /**
     * Pro's Reset: exposure Auto at EV 0, white balance Auto without trim, focus continuous on the
     * whole scene. The look, eDR, frame rate and recording settings stay (owner, 2026-10-15: "a
     * reset button, mainly for things like EV, focus"; EV is remembered between launches).
     */
    internal fun resetCapture() {
        setAe(AeMode.AUTO)
        if (capture.awbLock) toggleAwbLock()
        setWbShift(0, 0)
        setExposureEv(0f)
        if (capture.af == AfMode.MANUAL) setCapture(capture.copy(af = AfMode.CONTINUOUS, focusPoint = null))
        resetFocusToAuto()
        updateUi()
    }

    /** Double-tap: focus (and metering) back to the whole scene, automatic. */
    internal fun resetFocusToAuto() {
        focusSquare.visibility = View.GONE
        stopHoldingTap()
        if (capture.af == AfMode.MANUAL && !simple) return
        cutAfProof()
        stopSpotWatch()
        softAf?.cancel()
        if (hasAf() && usesSoftwareAf()) {
            runSoftwareAf(0.5f, 0.5f, continuous = true, meter = false)
        } else {
            setCapture(capture.copy(af = AfMode.CONTINUOUS, focusPoint = null))
        }
    }

    private var softAf: SoftwareAf? = null
    /** On a contrast-AF lens: true = "AF: Auto" (keeps refocusing), false = "AF: Locked" (holds the tapped spot). */
    private var softContinuous = true
    /** TAP on an ISP-AF lens: true = following the spot (shown as "AF: Auto"), false = locked there. */
    private var tapTracking = false
    private var spotWatch: Runnable? = null

    private fun softAfKey() = "softAf:${lenses.getOrNull(lensIndex)?.key}"

    /** True once we've seen this lens ignore the ISP's autofocus. (Opened by itself by choice, it was seen to work: [aloneByChoice].) */
    private fun usesSoftwareAf() = camera?.zoomRouted != true && if (aloneByChoice()) aloneSilent else prefs.getBoolean(softAfKey(), false)

    private fun hasAf() = (camera?.info?.minFocusDiopters ?: 0f) > 0f

    /**
     * Focus and meter at image point (u, v). [lock] = false: continuous AF keeps following that
     * spot (the mode stays "AF: Auto"); true: focus once there and hold ("AF: Locked").
     * Uses the ISP's AF; a lens whose ISP ignores the AF trigger (its state stays inactive) is
     * switched to our contrast AF for good. Zoom-routed lenses always use contrast AF for a spot:
     * their native AF ignores regions and triggers. Those opened by themselves in their place go
     * where they're told, the X14's telephoto at once; where that says it found nothing, ours looks.
     * Unless [lock]ed, a spot has the focus until the camera looks at another scene ([holdTap]).
     */
    private fun focusAt(u: Float, v: Float, lock: Boolean = false) {
        val cam = camera ?: return
        cutAfProof()
        if (lock) stopHoldingTap() else holdTap(cam, u, v)
        if (hasAf() && (usesSoftwareAf() || cam.zoomRouted || aloneByChoice() && ownTaps)) {
            runSoftwareAf(u, v, continuous = !lock)
            return
        }
        softAf?.cancel()
        if (!hasAf()) {
            // Fixed focus: the spot only steers auto exposure.
            capture = capture.copy(focusPoint = PointF(u, v))
            cam.update(capture)
            updateUi()
            return
        }
        // The ISP's continuous AF ignores spots (Xiaomi 14: regions and cancel triggers change
        // nothing), so its fast one-shot AF focuses there; to follow the spot, it's triggered
        // again whenever the spot goes soft.
        tapTracking = !lock
        capture = capture.copy(af = AfMode.TAP, focusPoint = PointF(u, v))
        cam.tapToFocus(capture)
        updateUi()
        info.postDelayed({
            if (capture.af == AfMode.TAP && camera === cam && cam.latestMeta?.afState == 0) {
                EventLog.log("Lens ${lenses.getOrNull(lensIndex)?.key} ignores AF triggers; using contrast AF")
                prefs.edit().putBoolean(softAfKey(), true).apply()
                runSoftwareAf(u, v, continuous = !lock)
            }
        }, 900)
        if (aloneByChoice()) info.postDelayed({ // 5: it gave up
            if (capture.af == AfMode.TAP && camera === cam && capture.focusPoint == PointF(u, v) && cam.latestMeta?.afState == 5) {
                Log.i(TAG, "The phone's autofocus found nothing at the spot; looking ourselves")
                runSoftwareAf(u, v, continuous = !lock)
            }
        }, 1500)
        if (!lock) watchSpot(cam, u, v)
    }

    /** Debug (adb owntaps=true): on a lens opened by itself taps go to our contrast AF, as before 2026-12-23. */
    private var ownTaps = false
    /** Debug (adb sharecolour=false): see [Renderer.shareColour]. */
    private var shareColour = true
    private var tapHold: Runnable? = null

    /** Gives the focus (and metering) of a tap at (u, v) back to the camera once it looks at something else ([TapHold]). */
    private fun holdTap(cam: RawCamera, u: Float, v: Float) {
        stopHoldingTap()
        val r = renderer ?: return
        val hold = TapHold(u, v)
        var last: TapHold.Shot? = null
        r.scene = null
        r.sceneWanted = true
        var told = 0
        val tick = object : Runnable {
            override fun run() {
                if (tapHold !== this) return
                if (camera !== cam || renderer !== r || capture.focusPoint == null) return stopHoldingTap()
                info.postDelayed(this, 100)
                val shot = r.scene
                if (shot == null || shot === last || photoBusy) return
                last = shot
                val gone = hold.look(SystemClock.elapsedRealtime(), shot)
                if (cam.afVerbose && ++told % 5 == 0) Log.d(TAG, "Tap: scene %.2f, spot %.2f".format(hold.scene, hold.spot))
                if (!gone) return
                Log.i(TAG, "Another scene than the tap's (scene %.2f, spot %.2f): focus is the camera's again".format(hold.scene, hold.spot))
                resetFocusToAuto()
                updateUi()
            }
        }
        tapHold = tick
        info.postDelayed(tick, 100)
    }

    private fun stopHoldingTap() {
        val tick = tapHold ?: return
        info.removeCallbacks(tick)
        tapHold = null
        renderer?.sceneWanted = false
    }

    /**
     * Keeps a tapped spot sharp with the ISP's one-shot AF: once focus has locked, the spot's
     * sharpness becomes the baseline; if it stays well below that for half a second (the subject
     * moved, or the framing changed), AF is triggered again at the same spot.
     */
    private fun watchSpot(cam: RawCamera, u: Float, v: Float) {
        stopSpotWatch()
        val r = renderer ?: return
        val half = 0.07f
        r.sharpnessRegion = floatArrayOf(u - half, v - half, u + half, v + half)
        var triggeredAt = SystemClock.elapsedRealtime()
        var waitingForLock = true
        var baseline = 0f
        var samples = 0
        var low = 0
        var ignoreUntil = 0L
        var lastFrame = r.frameCounter
        val tick = object : Runnable {
            override fun run() {
                if (spotWatch !== this) return
                if (camera !== cam || renderer !== r || capture.af != AfMode.TAP || !tapTracking) {
                    stopSpotWatch()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                val state = cam.latestMeta?.afState ?: 0
                if (waitingForLock) {
                    // 4/5 = (not) focused, locked. Measure only frames taken after the lens settled.
                    if (state == 4 || state == 5 || now - triggeredAt > 3000) {
                        waitingForLock = false
                        baseline = 0f
                        samples = 0
                        low = 0
                        ignoreUntil = r.frameCounter + 3
                    }
                } else if (r.frameCounter != lastFrame && r.frameCounter > ignoreUntil) {
                    lastFrame = r.frameCounter
                    val s = r.sharpness
                    when {
                        samples < 5 -> { baseline += s / 5; samples++ }
                        s < baseline * 0.6f -> if (++low >= 15) {
                            Log.d(TAG, "spot went soft (%.5f vs %.5f); refocusing".format(s, baseline))
                            cam.tapToFocus(capture)
                            triggeredAt = now
                            waitingForLock = true
                        }
                        else -> {
                            low = 0
                            baseline = baseline * 0.98f + s * 0.02f
                        }
                    }
                }
                info.postDelayed(this, 30)
            }
        }
        spotWatch = tick
        info.postDelayed(tick, 100)
    }

    private fun stopSpotWatch() {
        spotWatch?.let { info.removeCallbacks(it) }
        if (spotWatch != null && softAf?.isSearching != true) renderer?.sharpnessRegion = null
        spotWatch = null
    }

    /** [meter]: also weight auto exposure to the spot (not for the default centre AF). */
    private fun runSoftwareAf(u: Float, v: Float, continuous: Boolean, meter: Boolean = true) {
        val cam = camera ?: return
        val r = renderer ?: return
        stopSpotWatch()
        softAf?.cancel()
        softContinuous = continuous
        capture = capture.copy(af = AfMode.SOFTWARE, focusPoint = if (meter) PointF(u, v) else null)
        // Centre AF looks at a bigger area so it isn't fooled by one small detail; a tapped spot
        // a small one (it used to get the centre's 24 % box when following, so busy background
        // around a small subject decided where focus went).
        val half = if (meter) TAP_AF_HALF else 0.12f
        softAf = SoftwareAf(
            Handler(mainLooper), r, cam.info.minFocusDiopters,
            sensorClockNs = { if (cam.info.timestampsAreBoottime) SystemClock.elapsedRealtimeNanos() else System.nanoTime() },
            moveLens = { d -> capture = capture.copy(focusDiopters = d); cam.update(capture) },
            onLocked = { d -> Log.i(TAG, "contrast AF locked at %.2f diopters (%.2f m)".format(d, if (d > 0) 1 / d else Float.POSITIVE_INFINITY)) },
            onNothing = {
                note("Nothing to focus on there")
                resetFocusToAuto()
                updateUi()
            },
        ).also { it.start(floatArrayOf(u - half, v - half, u + half, v + half), continuous, spot = meter) }
        updateUi()
    }

    /** Auto ⇄ MF (a tap anywhere gives Tap). Same on every lens, whoever runs the autofocus. */
    internal fun cycleAf() {
        if (ispRunning) {
            note("Manual focus needs the RAW source (Settings → Source)")
            updateUi()
            return
        }
        // (The check may have the lens out of focus just now: then where it was in focus counts.)
        val inFocusAt = afProof?.takeIf { !it.thrownTo.isNaN() }?.focusedAt
        cutAfProof()
        val soft = usesSoftwareAf()
        Log.d(TAG, "cycleAf from ${capture.af} soft=$soft continuous=$softContinuous")
        focusSquare.visibility = View.GONE
        stopSpotWatch()
        if (capture.af == AfMode.MANUAL) {
            if (soft) {
                runSoftwareAf(0.5f, 0.5f, continuous = true, meter = false)
            } else {
                setCapture(capture.copy(af = AfMode.CONTINUOUS, focusPoint = null))
            }
        } else {
            softAf?.cancel()
            // Manual focus starts where focus is now.
            if (soft) setCapture(capture.copy(af = AfMode.MANUAL, focusPoint = null)) else holdFocus(inFocusAt)
        }
    }

    /** By how much each lens in use so far reports itself nearer than it was asked to focus ([holdFocus]). */
    private val reportsNearer = mutableMapOf<String, Float>()

    /**
     * Manual focus where the phone's autofocus has the lens now. Asked for the distance it reports, a
     * lens can go elsewhere: the X14's telephoto reports 0.1 to 0.3 diopters more than it's asked for,
     * by itself and through its combined camera (up to 10 pixels of blur; 2026-12-22). So once it's
     * there, it's asked again for as much less.
     */
    private fun holdFocus(inFocusAt: Float?) {
        val cam = camera
        val lens = lenses.getOrNull(lensIndex)?.key
        val at = inFocusAt ?: cam?.latestMeta?.focusDiopters ?: 0f
        val asked = (at - (reportsNearer[lens] ?: 0f)).coerceAtLeast(0f)
        Log.i(TAG, "Manual focus from %.2f D".format(at) + if (inFocusAt != null) " (the check had it out of focus)" else "")
        setCapture(capture.copy(af = AfMode.MANUAL, focusDiopters = asked, focusPoint = null))
        if (cam == null || lens == null) return
        val since = SystemClock.elapsedRealtime()
        var last = Float.NaN
        info.postDelayed(object : Runnable {
            override fun run() {
                if (camera !== cam || capture.af != AfMode.MANUAL || capture.focusDiopters != asked) return // the user has moved it
                val meta = cam.latestMeta ?: return
                val now = meta.focusDiopters
                // Not there yet: what is reported is still the autofocus's (switched off, its state is 0), or the lens is on
                // its way, or hasn't set out. (Half a diopter off for good would be no such offset either.)
                if (meta.afState != 0 || meta.lensMoving || abs(now - last) !in 0f..0.01f || abs(now - at) > 0.5f) {
                    last = now
                    if (SystemClock.elapsedRealtime() - since < 1500) info.postDelayed(this, 100)
                    return
                }
                if (abs(now - at) < 0.03f) return
                reportsNearer[lens] = now - asked
                setCapture(capture.copy(focusDiopters = (asked - (now - at)).coerceAtLeast(0f)))
            }
        }, 300)
    }

    /** After switching lenses: focus modes and tap points don't carry over between lenses. */
    private fun resetFocusForLens() {
        stopSpotWatch()
        softAf?.cancel()
        softAf = null
        focusSquare.visibility = View.GONE
        capture = capture.copy(af = AfMode.CONTINUOUS, focusPoint = null, focusWide = false)
        focusArea = FocusArea()
        if (hasAf() && usesSoftwareAf()) {
            softContinuous = true
            capture = capture.copy(af = AfMode.SOFTWARE)
            // Give the stream a moment to start before the first sweep.
            info.postDelayed({ if (capture.af == AfMode.SOFTWARE && softContinuous && usesSoftwareAf() && afProof == null) runSoftwareAf(0.5f, 0.5f, continuous = true, meter = false) }, 1200)
        }
    }

    // ---- A lens opened by itself instead of through its combined camera (camera.LensRoutes) ----

    private val routes by lazy { LensRoutes(this) }
    /** Lenses that failed by themselves in this session: through the combined camera. */
    private val aloneFailed = mutableSetOf<String>()
    /** The lens in use is opened by itself though its combined camera hasn't failed: so its own autofocus runs. */
    private fun aloneByChoice(): Boolean {
        val l = lenses.getOrNull(lensIndex) ?: return false
        return l.zoomRatio == 1f && twinOf(l)?.let { it.key !in nativeFailed } == true
    }
    /**
     * The app exposes the lens in use and tells its autofocus where to look: opened by itself where this phone was
     * seen to do well that way, or is being seen to. Where it only stands in for a combined camera that failed,
     * on a phone nothing of that is known of, all of it stays the phone's, as it always was.
     */
    private fun runByApp(): Boolean {
        val l = lenses.getOrNull(lensIndex)?.takeIf { it.zoomRatio == 1f } ?: return false
        val combined = twinOf(l) ?: return false
        return combined.key !in nativeFailed || routes.proven(combined)
    }
    /** By choice by itself, and its autofocus has fallen silent: ours until the next lens change. */
    private var aloneSilent = false
    private var silentTicks = 0
    private var aloneTicks = 0
    private var darkTicks = 0
    /** Lenses by themselves that stopped after streaming well and got their one more go of this session ([onCameraFailure]). */
    private val aloneSecondGo = mutableSetOf<String>()

    /** The check of a lens's own autofocus, while it runs. */
    private var afProof: AfProof? = null
    /**
     * The lens in use was opened by itself for that check and hasn't come through it yet. One that was
     * cut short (a tap to focus, a pause) starts again once the lens's own autofocus is in charge
     * ([watchAlone]), and neither clip nor photo is taken on trust ([leaveUnproven]).
     */
    private var onProbation = false
    /** Its autofocus has at least searched and come to rest in what was seen of it (AfProof.alive). */
    private var seenAlive = false
    /** The screen is being touched, or was last then: the check throws the lens out of focus only while nobody is at it. */
    private var touched = false
    private var lastTouchMs = 0L

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        touched = ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL
        lastTouchMs = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    private fun mayCheckAf() = resumed && recorder == null && !stopping && !photo && !photoBusy && source == Source.RAW

    /** Whether going to [combined]'s lens now is the occasion to see if it focuses by itself. */
    private fun afProofDue(combined: Lens, alone: Lens) = mayCheckAf() &&
        combined.key !in nativeFailed && alone.key !in aloneFailed && routes.checkDue(combined, alone)

    /**
     * The lens that has just taken over by itself shows whether it can focus (see [AfProof]); the
     * outcome decides which way it's opened from now on.
     */
    private fun startAfProof() {
        val cam = camera ?: return
        val r = renderer ?: return
        val combined = lenses.getOrNull(lensIndex)?.let { twinOf(it) } ?: return
        if (!hasAf()) { // nothing to prove; whether it streams, the watchdog sees
            onProbation = false
            return routes.works(combined)
        }
        val proof = AfProof(cam.info.minFocusDiopters)
        afProof = proof
        r.middleEvery = 1
        EventLog.log("Lens ${cam.info.cameraId} by itself: seeing whether it focuses")
        fun move(af: AfMode, d: Float) {
            capture = capture.copy(af = af, focusDiopters = d, focusPoint = null)
            cam.update(capture)
        }
        var last = 0L
        info.post(object : Runnable {
            override fun run() {
                if (afProof !== proof) return
                if (camera !== cam || renderer !== r) return cutAfProof()
                val meta = cam.latestMeta
                val seen = r.middle
                if (meta != null && seen != null && seen.timestamp != last) {
                    last = seen.timestamp
                    val ev = (Math.log(maxOf(meta.iso.toDouble() * meta.exposureNs, 1.0)) / Math.log(2.0)).toFloat()
                    val step = proof.frame(SystemClock.elapsedRealtime(), seen.detail, seen.noise, ev, meta.focusDiopters, meta.afState,
                        mayThrow = !touched && SystemClock.elapsedRealtime() - lastTouchMs > 700)
                    when (step) {
                        AfProof.Step.WAIT -> {}
                        AfProof.Step.THROW -> {
                            softContinuous = true // as the AF label has it
                            move(AfMode.SOFTWARE, proof.thrownTo)
                        }
                        AfProof.Step.LET_GO -> move(AfMode.CONTINUOUS, 0f)
                        else -> return endAfProof(proof, step, cam, combined)
                    }
                }
                info.postDelayed(this, 15)
            }
        })
    }

    private fun endAfProof(proof: AfProof, step: AfProof.Step, cam: RawCamera, combined: Lens) {
        val id = cam.info.cameraId
        cutAfProof()
        onProbation = false
        val stay = when (step) {
            AfProof.Step.WORKS -> true.also {
                EventLog.log("Lens $id by itself: its autofocus works (${proof.summary}): opened that way from now on")
                routes.works(combined)
            }
            AfProof.Step.FAILS -> false.also {
                EventLog.log("Lens $id by itself: no autofocus (${proof.summary})")
                routes.doesntFocus(combined)
            }
            else -> proof.alive.also {
                EventLog.log("Lens $id by itself: can't tell whether it focuses here (${proof.summary}); ${if (it) "it stays for now" else "back to ${combined.key}"}")
                routes.unclear(combined, tried = !proof.thrownTo.isNaN(), alive = proof.alive)
            }
        }
        if (!stay) switchLens(lenses.indexOf(combined), keepZoom = true, exact = true)
    }

    /** Ends the check where it is, with the lens back in the hands of its own autofocus. */
    private fun cutAfProof() {
        val proof = afProof ?: return
        afProof = null
        if (proof.alive) seenAlive = true
        renderer?.let { if (it.middleEvery > 0) it.middleEvery = LOOK_EVERY }
        if (proof.out) {
            capture = capture.copy(af = AfMode.CONTINUOUS, focusPoint = null)
            camera?.update(capture)
        }
    }

    /**
     * Before a clip or Photo mode: a lens whose autofocus hasn't given any sign of itself yet goes
     * back to its combined camera first. (After a tap, or with the focus set by hand, it isn't up to
     * its autofocus.)
     */
    private fun leaveUnproven() {
        if (!onProbation) return
        cutAfProof()
        if (seenAlive || capture.af != AfMode.CONTINUOUS) return
        val combined = lenses.getOrNull(lensIndex)?.let { twinOf(it) } ?: return
        EventLog.log("Lens ${lenses[lensIndex].key} by itself: no time to see whether it focuses; back to ${combined.key}")
        switchLens(lenses.indexOf(combined), keepZoom = true, exact = true)
    }

    private var focusArea = FocusArea()

    /** Five times a second on a lens opened by itself: what its autofocus is to look at. */
    private val focusTick: Runnable = object : Runnable {
        override fun run() {
            info.removeCallbacks(this)
            val cam = camera ?: return
            if (!resumed || !cam.focusMiddle) return
            info.postDelayed(this, 200)
            val seen = renderer?.middle ?: return
            val state = cam.latestMeta?.afState ?: return
            if (cam.afVerbose) Log.d(TAG, "Middle: detail %.2f, noise %.2f, focus %.2f D, state $state, wide ${focusArea.wide}".format(seen.detail, seen.noise, cam.latestMeta?.focusDiopters))
            if (capture.af != AfMode.CONTINUOUS || capture.focusPoint != null || photoBusy) return
            // (2, 6: come to rest in focus, or without.)
            if (!focusArea.look(SystemClock.elapsedRealtime(), seen.detail, seen.noise, resting = state == 2 || state == 6)) return
            capture = capture.copy(focusWide = focusArea.wide)
            cam.update(capture)
            Log.i(TAG, "Focus goes by ${if (focusArea.wide) "most of the picture: nothing to see in its middle" else "the middle again"} (detail %.2f, noise %.2f)".format(seen.detail, seen.noise))
        }
    }

    /** Once a second while frames flow: how light it is; a lens by itself that has been doing well, is still to be checked, finds it too dark, or whose autofocus has nothing to say any more. */
    private fun watchAlone(cam: RawCamera) {
        val light = renderer?.light ?: Float.NaN
        val here = lenses.getOrNull(lensIndex)
        // (As each lens by itself would see it: a small one gets less. From another sensor that's an estimate, and
        // one on the light side: by itself, the lens sees within 2 s if it's too dark after all.)
        if (!light.isNaN() && here?.front == false) lenses.filter { it.zoomRatio == 1f }.forEach { alone ->
            twinOf(alone)?.let { routes.light(it, if (here.sensorId == alone.sensorId) light else light - (levelDifference(here, alone).takeIf { !it.isNaN() } ?: 0f) + 0.5f) }
        }
        if (cam.zoomRouted || !aloneByChoice()) return
        val combined = twinOf(lenses[lensIndex]) ?: return
        val free = recorder == null && !stopping && !photoBusy && !touched && source == Source.RAW
        darkTicks = if (routes.dark(combined) && routes.force == LensRoutes.Force.AUTO && capture.af == AfMode.CONTINUOUS && free) darkTicks + 1 else 0
        if (darkTicks >= 2) {
            EventLog.log("Lens ${lenses[lensIndex].key} by itself: too dark for its autofocus (%.1f); through ${combined.key}".format(light))
            switchLens(lenses.indexOf(combined), keepZoom = true, exact = true)
            return
        }
        if (++aloneTicks % 60 == 0) routes.minuteAlone(combined)
        if (onProbation && afProof == null && capture.af == AfMode.CONTINUOUS && mayCheckAf()) startAfProof()
        val silent = afProof == null && hasAf() && capture.af == AfMode.CONTINUOUS && cam.resultsSeen >= 90 && cam.latestMeta?.afState == 0
        silentTicks = if (silent) silentTicks + 1 else 0
        if (silentTicks < 4) return
        silentTicks = 0
        aloneSilent = true
        routes.doesntFocus(combined)
        runSoftwareAf(0.5f, 0.5f, continuous = true, meter = false)
    }

    // ---- Exposure ----

    internal fun setCapture(newSettings: CaptureSettings, updateUiNow: Boolean = true) {
        var settings = newSettings
        val fpsChanged = settings.fps != capture.fps
        val priorityStarted = settings.ae == AeMode.PRIORITY && capture.ae != AeMode.PRIORITY
        if (priorityStarted) {
            // Start from the ISP's current exposure, re-split into shutter and ISO.
            val meta = camera?.latestMeta
            val e = (meta?.iso ?: capture.iso).toDouble() * (meta?.exposureNs ?: capture.exposureNs)
            settings = splitExposure(e).let { (iso, ns) -> settings.copy(iso = iso, exposureNs = ns) }
            // Keep the brightness the ISP's auto exposure chose for this lens and scene; the loop
            // only redistributes it between shutter and ISO.
            priorityTarget = renderer?.rawBrightness?.takeIf { !it.isNaN() && it > 0f }?.toDouble() ?: DEFAULT_PRIORITY_TARGET
        }
        val modeChanged = settings.ae != capture.ae
        if (settings.ae == AeMode.MANUAL || settings.ae == AeMode.PRIORITY) settings = settings.copy(byApp = false)
        if (modeChanged && settings.ae != AeMode.PRIORITY) {
            priorityExposure = Double.NaN
            if (!settings.byApp) renderer?.exposureTarget = Double.NaN
            heldExposure = if (settings.ae == AeMode.LOCKED && settings.byApp) heldAt() else Double.NaN
            info.post(appExposureTick)
        }
        capture = settings
        if (priorityStarted) {
            info.post(priorityTick)
            // Glass: the limits open when asked for (owner, 2026-12-21: "revealing the options if person wants them").
            if (classicUi) priorityPanelOpen = true
        }
        if (modeChanged) applyExposure()
        camera?.update(capture)
        ispCamera?.update(ispModes())
        if (fpsChanged) savePrefs()
        if (updateUiNow) updateUi()
    }

    internal fun cycleAe() = setAe(when (capture.ae) {
        AeMode.AUTO -> if (ispRunning) AeMode.LOCKED else AeMode.PRIORITY
        AeMode.PRIORITY -> AeMode.LOCKED
        AeMode.LOCKED -> AeMode.MANUAL
        AeMode.MANUAL -> AeMode.AUTO
    })

    internal fun setAe(next: AeMode) {
        if (next == capture.ae) return
        if (ispRunning && (next == AeMode.MANUAL || next == AeMode.PRIORITY)) {
            // The camera exposes its own video: it can be held (Locked) and shifted (EV), not set by hand.
            if (capture.ae == AeMode.LOCKED) setCapture(capture.copy(ae = AeMode.AUTO))
            else note("Manual and Priority exposure need the RAW source (Settings → Source)")
            updateUi()
            return
        }
        if (next == AeMode.MANUAL) {
            // Start manual from what auto exposure was just doing, snapped to the nearest stops.
            val meta = camera?.latestMeta
            val iso = isoStops().minBy { abs(it - (meta?.iso ?: capture.iso)) }
            val shutter = shutterStops().minBy { abs(it - (meta?.exposureNs ?: capture.exposureNs)) }
            setCapture(capture.copy(ae = next, iso = iso, exposureNs = shutter))
        } else {
            setCapture(capture.copy(ae = next))
        }
    }

    /** ISO by hand (the Glass ISO dial): manual exposure, keeping the shutter auto exposure chose. */
    internal fun setManualIso(iso: Int) {
        setAe(AeMode.MANUAL)
        setCapture(capture.copy(iso = iso))
    }

    /** Shutter by hand (the Glass shutter dial): manual exposure, keeping the ISO auto exposure chose. */
    internal fun setManualShutter(ns: Long) {
        setAe(AeMode.MANUAL)
        setCapture(capture.copy(exposureNs = ns))
    }

    // ---- AE: Priority (our own exposure loop inside user limits) ----

    /**
     * Holds the brightness the ISP's AE had when the mode was switched on (shifted by
     * [exposureEv]) while keeping shutter and ISO inside [limits]: "low ISO first" lengthens the
     * shutter to its slowest limit before raising ISO; "fast shutter first" raises ISO to its
     * limit before slowing the shutter. Fix ISO (min = max) for ISO priority, or the shutter
     * (fastest = slowest) for shutter priority. Too bright for the limits: the shutter goes
     * faster anyway (no ND to fall back on). Too dark: stays at the limits and says so.
     *
     * 10 updates/s in small steps (at most 0.3 EV), judging each measurement against the exposure
     * that produced it rather than the latest request (which takes a few frames to reach the
     * sensor; judging against it overshot). The renderer eases the picture between updates and
     * evens out each frame's actual exposure with digital gain ([Renderer.exposureTarget]): the
     * old loop's half-way jumps 5× a second showed as choppy brightness steps (owner).
     */
    private val priorityTick: Runnable = object : Runnable {
        override fun run() {
            info.removeCallbacks(this)
            if (capture.ae != AeMode.PRIORITY) return
            val r = renderer
            val measured = r?.rawBrightness ?: Float.NaN
            val measuredAt = r?.rawExposure ?: Double.NaN
            if (r != null && !measured.isNaN() && measured > 0f && !measuredAt.isNaN()) {
                val goal = priorityTarget * Math.pow(2.0, exposureEv.toDouble())
                var wanted = measuredAt * goal / measured
                if (r.rawClipFraction > 0.02f) wanted = minOf(wanted, measuredAt * 0.8)
                val (lo, hi) = exposureRange()
                val reachable = wanted.coerceIn(lo, hi)
                priorityAtLimit = reachable < wanted * 0.8
                val from = priorityExposure.takeIf { !it.isNaN() } ?: measuredAt
                val requested = capture.iso.toDouble() * capture.exposureNs
                // Just after a lens change it goes up no faster than the picture may (less what is asked for and not there yet).
                val stepUp = minOf(PRIORITY_STEP_UP, Math.pow(2.0, r.exposureRoom.toDouble()) / maxOf(requested / measuredAt, 1.0)).coerceAtLeast(1.0)
                priorityExposure = from * Math.pow(reachable / from, 0.35).coerceIn(PRIORITY_STEP_DOWN, stepUp)
                r.exposureTarget = priorityExposure
                if (abs(priorityExposure / requested - 1) > 0.03) {
                    val (iso, ns) = splitExposure(priorityExposure)
                    setCapture(capture.copy(iso = iso, exposureNs = ns), updateUiNow = false)
                }
            }
            info.postDelayed(this, 100)
        }
    }

    /** The exposure Priority aims the picture at (ISO × ns), eased 10× a second; NaN = not started. */
    private var priorityExposure = Double.NaN

    /** Exposure (ISO × ns) Priority can reach: down to the sensor's minimum (no ND), up to the limits. */
    private fun exposureRange(): Pair<Double, Double> {
        val info = camera?.info ?: return 0.0 to Double.MAX_VALUE
        val frameNs = 1_000_000_000.0 / capture.fps
        val fast = maxOf(limits.fastestNs.toDouble(), info.exposureRangeNs.lower.toDouble())
        val slow = minOf(limits.slowestNs.toDouble(), frameNs).coerceAtLeast(fast)
        val isoLo = maxOf(limits.isoMin, info.isoRange.lower).toDouble()
        val isoHi = minOf(limits.isoMax, info.isoRange.upper).toDouble().coerceAtLeast(isoLo)
        return info.isoRange.lower.toDouble() * info.exposureRangeNs.lower to isoHi * slow
    }

    private var priorityTarget = DEFAULT_PRIORITY_TARGET
    private var priorityAtLimit = false
    internal var priorityPanelOpen = false

    /** Exposure (ISO × ns) → (ISO, shutter ns) inside [limits] (and the sensor's own range). */
    private fun splitExposure(e: Double): Pair<Int, Long> {
        val info = camera?.info ?: return capture.iso to capture.exposureNs
        val frameNs = 1_000_000_000.0 / capture.fps
        val fast = maxOf(limits.fastestNs.toDouble(), info.exposureRangeNs.lower.toDouble())
        val slow = minOf(limits.slowestNs.toDouble(), frameNs).coerceAtLeast(fast)
        val isoLo = maxOf(limits.isoMin, info.isoRange.lower).toDouble()
        val isoHi = minOf(limits.isoMax, info.isoRange.upper).toDouble().coerceAtLeast(isoLo)
        var t: Double
        var iso: Double
        if (limits.preferLowIso) {
            t = (e / isoLo).coerceIn(fast, slow)
            iso = (e / t).coerceIn(isoLo, isoHi)
        } else {
            iso = (e / fast).coerceIn(isoLo, isoHi)
            t = (e / iso).coerceIn(fast, slow)
        }
        if (e < isoLo * fast) {
            // Brighter than the limits allow: faster shutter rather than overexpose.
            iso = isoLo
            t = maxOf(e / isoLo, info.exposureRangeNs.lower.toDouble())
        }
        return iso.toInt() to t.toLong()
    }

    // ---- AE: Auto by the app, on a lens opened by itself (gl/AutoExposure) ----

    /** adb appae = false: such a lens is exposed by the phone, to compare. */
    private var appAe = true

    private fun appExposes() = appAe && runByApp()

    /** The exposure (ISO × ns) it is at, on its way ten times a second, and the one it's held at while locked, without the user's EV (NaN: still to be found). */
    private var appExposure = Double.NaN
    private var heldExposure = Double.NaN
    /** The user's EV asked of it, and how much of that is in it by now. */
    private var appEvAsked = 0f
    private var appEvDone = 0f
    /** How far the phone's own exposure lay from the app's rule on the last lens it exposed (Renderer.exposureHabit), and when. */
    private var habitNow = Float.NaN
    private var habitMs = 0L

    /** That, if it was a moment ago, in this light; else what it has been on average. */
    private fun exposureHabit() = (if (SystemClock.elapsedRealtime() - habitMs < 60_000) habitNow else Float.NaN)
        .takeIf { !it.isNaN() } ?: prefs.getFloat(HABIT_KEY, 0f)

    private fun splitForApp(cam: RawCamera, exposure: Double) = AutoExposure.split(exposure, cam.info.isoRange.lower, cam.info.isoRange.upper,
        cam.info.exposureRangeNs.lower, 1e9 / capture.fps, RawCamera.flickerNs, capture.exposureNs)

    private val appExposureTick: Runnable = object : Runnable {
        override fun run() {
            info.removeCallbacks(this)
            val cam = camera ?: return
            val r = renderer ?: return
            val meter = r.meter ?: return
            if (!resumed || capture.ae != AeMode.AUTO && capture.ae != AeMode.LOCKED) return
            r.meterSpot = capture.focusPoint?.let { floatArrayOf(it.x, it.y) }
            val metered = if (capture.ae == AeMode.LOCKED && !heldExposure.isNaN()) heldExposure else r.meteredExposure
            val meta = cam.latestMeta
            // (A photo's frames all have one exposure.)
            if (!metered.isNaN() && !photoBusy && meta != null && cam.resultsSeen >= 4) expose(cam, r, meter, metered, meta)
            info.postDelayed(this, 100)
        }
    }

    /** A step towards [metered], the exposure at which the picture is as bright as it should be. */
    private fun expose(cam: RawCamera, r: Renderer, meter: AutoExposure, metered: Double, meta: FrameMeta) {
        if (!capture.byApp) { // The phone's own has measured, once (it may do no more than that): on from there.
            if (meta.iso <= 0 || meta.exposureNs <= 0) return // it doesn't say where that is
            appExposure = meta.iso.toDouble() * meta.exposureNs
            capture = capture.copy(byApp = true, iso = meta.iso, exposureNs = meta.exposureNs)
            cam.update(capture)
        }
        val least = cam.info.isoRange.lower.toDouble() * cam.info.exposureRangeNs.lower
        val most = splitForApp(cam, Double.MAX_VALUE / 4).let { (iso, ns) -> iso.toDouble() * ns }
        // (Within the camera's range before the user's EV as well: in the dark, -1 EV is darker than what the camera can do.)
        val wanted = (metered.coerceIn(least, most) * Math.pow(2.0, exposureEv.toDouble())).coerceIn(least, most)
        appExposure = meter.step(appExposure, wanted, moved = exposureEv != appEvAsked, opening = cam.resultsSeen < 45)
        appEvAsked = exposureEv
        val left = (Math.log(wanted / appExposure) / Math.log(2.0)).toFloat()
        val evLeft = exposureEv - appEvDone
        val evDone = exposureEv - if (evLeft > 0) left.coerceIn(0f, evLeft) else left.coerceIn(evLeft, 0f)
        if (evDone != appEvDone) {
            appEvDone = evDone
            applyExposure()
        }
        if (capture.ae == AeMode.LOCKED && heldExposure.isNaN() && abs(left) < 0.05f) heldExposure = heldAt()
        r.exposureTarget = appExposure
        if (abs(appExposure / (capture.iso.toDouble() * capture.exposureNs) - 1) > 0.03) {
            val (iso, ns) = splitForApp(cam, appExposure)
            if (iso != capture.iso || ns != capture.exposureNs) setCapture(capture.copy(iso = iso, exposureNs = ns), updateUiNow = false)
        }
    }

    private fun heldAt() = appExposure * Math.pow(2.0, -appEvDone.toDouble())

    /**
     * The app's exposure on this lens begins where the last lens left the picture, so its first frame has it already.
     * Without one the phone measures first. Priority goes on from there too: with the last lens's own exposure the X14's
     * 1x started half a stop too bright after the 2.6x, more than digital gain can take back.
     */
    private fun exposeFromLast(cam: RawCamera) {
        capture = capture.copy(byApp = false)
        appExposure = Double.NaN
        heldExposure = Double.NaN
        appEvDone = 0f
        val priority = capture.ae == AeMode.PRIORITY && levelMatch
        if (!priority && (renderer?.meter == null || capture.ae != AeMode.AUTO && capture.ae != AeMode.LOCKED)) return
        val to = lenses.getOrNull(lensIndex) ?: return
        val level = leftLevel?.takeIf { SystemClock.elapsedRealtime() - it.atMs < LevelHandover.TOO_OLD_MS } ?: return
        val from = lenses.firstOrNull { it.key == level.lens } ?: return
        val needs = levelDifference(from, to).takeIf { !it.isNaN() } ?: 0f
        val e = Math.pow(2.0, (level.exposure + needs).toDouble()) * cam.aperture * cam.aperture
        if (e.isNaN() || e <= 0) return
        if (priority) {
            val (least, most) = exposureRange()
            val (iso, ns) = splitExposure(e.coerceIn(least, most))
            priorityExposure = iso.toDouble() * ns
            capture = capture.copy(iso = iso, exposureNs = ns)
            return
        }
        val (iso, ns) = splitForApp(cam, e)
        appExposure = iso.toDouble() * ns
        appEvAsked = exposureEv
        appEvDone = exposureEv
        if (capture.ae == AeMode.LOCKED) heldExposure = heldAt()
        capture = capture.copy(byApp = true, iso = iso, exposureNs = ns)
    }

    private lateinit var prioFast: Stepper
    private lateinit var prioSlow: Stepper
    private lateinit var prioIsoMin: Stepper
    private lateinit var prioIsoMax: Stepper
    private lateinit var prioPrefer: Button

    private fun buildPriorityPanel(): LinearLayout {
        fun stepShutterLimit(current: Long, dir: Int): Long {
            val stops = priorityShutterStops() // slowest first
            val i = stops.indexOfFirst { it <= current }.let { if (it < 0) stops.lastIndex else it }
            return stops[(i + dir).coerceIn(0, stops.lastIndex)]
        }
        fun stepIsoLimit(current: Int, dir: Int): Int {
            val stops = isoStops()
            val i = stops.indexOfFirst { it >= current }.let { if (it < 0) stops.lastIndex else it }
            return stops[(i + dir).coerceIn(0, stops.lastIndex)]
        }
        prioFast = Stepper(kit) { d ->
            val v = stepShutterLimit(limits.fastestNs, d)
            limits = limits.copy(fastestNs = v, slowestNs = maxOf(limits.slowestNs, v))
            limitsChanged()
        }
        prioSlow = Stepper(kit) { d ->
            val v = stepShutterLimit(limits.slowestNs, d)
            limits = limits.copy(slowestNs = v, fastestNs = minOf(limits.fastestNs, v))
            limitsChanged()
        }
        prioIsoMin = Stepper(kit) { d ->
            val v = stepIsoLimit(limits.isoMin, d)
            limits = limits.copy(isoMin = v, isoMax = maxOf(limits.isoMax, v))
            limitsChanged()
        }
        prioIsoMax = Stepper(kit) { d ->
            val v = stepIsoLimit(limits.isoMax, d)
            limits = limits.copy(isoMax = v, isoMin = minOf(limits.isoMin, v))
            limitsChanged()
        }
        prioPrefer = kit.button("") {
            limits = limits.copy(preferLowIso = !limits.preferLowIso)
            limitsChanged()
        }
        fun row(label: String, a: Stepper, b: Stepper) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(kit.label(label).apply { minWidth = dp(56) })
            a.addTo(this)
            addView(kit.label("  to  ", dim = true))
            b.addTo(this)
        }
        return kit.panel().apply {
            if (classicUi) setPadding(24, 12, 24, 12)
            visibility = View.GONE
            addView(row("Shutter", prioFast, prioSlow))
            addView(row("ISO", prioIsoMin, prioIsoMax))
            addView(LinearLayout(this@CameraActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(prioPrefer)
                addView(kit.button("✕ Done") { priorityPanelOpen = false; updateUi() })
            })
        }
    }

    // The limits for Glass's Exposure panel, which sets them by dragging a range ([RangeBar]).
    /** Shutter limits to choose from, fastest first (as the panel reads: "1/250 – 1/30"). */
    internal fun limitShutterStops(): List<Long> = priorityShutterStops().reversed()
    internal val limitShutter get() = limits.fastestNs to limits.slowestNs
    internal val limitIso get() = limits.isoMin to limits.isoMax
    internal val limitPreferLowIso get() = limits.preferLowIso
    internal fun limitsText() = "1/${(1e9 / limits.fastestNs).roundToInt()} – 1/${(1e9 / limits.slowestNs).roundToInt()}" to "${limits.isoMin} – ${limits.isoMax}"

    internal fun setShutterLimits(fastestNs: Long, slowestNs: Long) {
        limits = limits.copy(fastestNs = minOf(fastestNs, slowestNs), slowestNs = maxOf(fastestNs, slowestNs))
        limitsChanged()
    }

    internal fun setIsoLimits(min: Int, max: Int) {
        limits = limits.copy(isoMin = minOf(min, max), isoMax = maxOf(min, max))
        limitsChanged()
    }

    internal fun setPreferLowIso(on: Boolean) {
        limits = limits.copy(preferLowIso = on)
        limitsChanged()
    }

    private fun limitsChanged() {
        savePrefs()
        updatePriorityPanel()
    }

    private fun updatePriorityPanel() {
        if (!::prioPrefer.isInitialized) return
        prioFast.value.text = "1/${(1e9 / limits.fastestNs).roundToInt()}"
        prioSlow.value.text = "1/${(1e9 / limits.slowestNs).roundToInt()}"
        prioIsoMin.value.text = "${limits.isoMin}"
        prioIsoMax.value.text = "${limits.isoMax}"
        prioPrefer.text = if (limits.preferLowIso) "Prefer: low ISO (slower shutter first)" else "Prefer: fast shutter (higher ISO first)"
    }

    /** Shutter choices for the priority limits, slowest first, never longer than one frame. */
    private fun priorityShutterStops(): List<Long> {
        val frameNs = 1_000_000_000L / capture.fps
        return listOf(24, 25, 30, 48, 50, 60, 100, 120, 125, 250, 500, 1000)
            .map { 1_000_000_000L / it }.filter { it <= frameNs }.distinct().sortedDescending()
    }

    internal fun stepEv(dir: Int) {
        val step = camera?.info?.evStep ?: (1f / 3)
        setExposureEv(exposureEv + dir * step)
    }

    internal fun stepIso(dir: Int) {
        val stops = isoStops()
        val i = stops.indexOfFirst { it >= capture.iso }.let { if (it < 0) stops.lastIndex else it }
        setCapture(capture.copy(iso = stops[(i + dir).coerceIn(0, stops.lastIndex)]))
    }

    /** dir +1 = faster shutter. */
    internal fun stepShutter(dir: Int) {
        val stops = shutterStops() // longest first
        val i = stops.indexOfFirst { it <= capture.exposureNs }.let { if (it < 0) stops.lastIndex else it }
        setCapture(capture.copy(exposureNs = stops[(i + dir).coerceIn(0, stops.lastIndex)]))
    }

    internal fun isoStops(): List<Int> {
        val range = camera?.info?.isoRange ?: return listOf(capture.iso)
        val stops = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400)
        return (stops.filter { it in range.lower..range.upper } + range.upper).distinct().sorted()
    }

    /**
     * Shutter times that fit in one frame at the current fps, longest first; includes 180° (1/2fps).
     * Photo mode goes on to ½ s (RawCamera.PHOTO_LONGEST_NS), the sensor permitting.
     */
    internal fun shutterStops(): List<Long> {
        val frameNs = 1_000_000_000L / capture.fps
        val minNs = camera?.info?.exposureRangeNs?.lower ?: 100_000L
        val longest = if (photo) maxOf(frameNs, minOf(camera?.info?.exposureRangeNs?.upper ?: frameNs, RawCamera.PHOTO_LONGEST_NS)) else frameNs
        val denoms = (listOf(2, 4, 8, 15, 24, 25, 30, 48, 50, 60, 100, 120, 125, 250, 500, 1000, 2000, 4000, 8000) + 2 * capture.fps).distinct()
        return denoms.map { 1_000_000_000L / it }.filter { it in minNs..longest }.sortedDescending()
    }

    // ---- Pipeline ----

    // ---- Lenses ----

    /** Uses the cached lens list, or probes every lens first (takes a few seconds, once per firmware). */
    private fun findLensesThenStart(forceScan: Boolean = false) {
        val probe = LensProbe(this)
        val cached = if (forceScan) null else probe.cached()
        if (cached != null) {
            lenses = cached
            selectSavedLens()
            setupPipeline()
            return
        }
        // Cameras can only be opened in the foreground; onResume starts the scan if we're early.
        if (!resumed) {
            pendingScan = true
            return
        }
        pendingScan = false
        scanning = true
        info.text = "Finding lenses…"
        updateUi()
        Thread {
            val found = runCatching { probe.scan({ msg -> runOnUiThread { info.text = msg } }, keepGoing = { resumed }) }
                .onFailure { EventLog.log("Lens scan failed", it) }
                .getOrDefault(emptyList())
            runOnUiThread {
                scanning = false
                if (found == null) {
                    // We went to the background mid-scan; onResume starts it again.
                    pendingScan = true
                    if (resumed) findLensesThenStart(forceScan = true)
                    return@runOnUiThread
                }
                lenses = found
                selectSavedLens()
                cameraFailures = 0
                sessionVariant = 0
                layoutFailures = 0
                val names = lensOrder().map { lenses[it].label }
                note("Found ${names.size} lens${if (names.size == 1) "" else "es"}: " + names.joinToString())
                setupPipeline()
                if (resumed) camera?.open(capture)
                updateUi()
            }
        }.start()
    }

    private fun selectSavedLens() {
        val key = prefs.getString("lens", null)
        nameRoutes()
        lensIndex = routeTo(lenses.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: mainLensIndex() ?: 0)
    }

    /** The 1x lens (or failing that the first back lens): where we retreat when a lens keeps failing. */
    private fun mainLensIndex(): Int? = lenses.indexOfFirst { it.label == "1x" }.takeIf { it >= 0 }
        ?: lenses.indexOfFirst { !it.front }.takeIf { it >= 0 }

    /** Zoom routes whose native AF failed this session (we're on their backup). */
    private val nativeFailed = mutableSetOf<String>()

    /** The other route to the same sensor: zoom route ⇄ direct backup. */
    private fun twinOf(l: Lens): Lens? = if (l.zoomRatio != 1f) {
        lenses.firstOrNull { it.zoomRatio == 1f && it.physicalId == null && it.openId == l.physicalId }
    } else {
        lenses.firstOrNull { it.zoomRatio != 1f && it.physicalId == l.openId }
    }

    /** The way to take to lens [index] now: of its two, if it has two, the better one (camera.LensRoutes) unless that has failed. */
    private fun routeTo(index: Int): Int {
        val l = lenses.getOrNull(index) ?: return index
        val other = twinOf(l) ?: return index
        val (combined, alone) = if (l.zoomRatio != 1f) l to other else other to l
        val byItself = combined.key in nativeFailed || (alone.key !in aloneFailed && routes.byItself(combined))
        return lenses.indexOf(if (byItself) alone else combined)
    }

    /** Which of a lens's two ways stands for it in the controls: the one in use, else the one a tap takes. */
    private fun standsFor(i: Int): Int {
        val other = twinOf(lenses[i]) ?: return i
        return if (i == lensIndex || lenses.indexOf(other) == lensIndex) lensIndex else routeTo(i)
    }

    /** The menu has each lens once; both its ways only after the combined camera has failed, to go back to it by hand. */
    private fun inMenu(i: Int): Boolean {
        val l = lenses[i]
        val combined = if (l.zoomRatio != 1f) l else twinOf(l) ?: return true
        return combined.key in nativeFailed || standsFor(i) == i
    }

    /** A lens opened by itself has the lens's name, and says so ("backup AF") only where it stands in for a combined camera that failed. */
    private fun nameRoutes() = lenses.filter { it.zoomRatio == 1f }.forEach { l ->
        twinOf(l)?.let { l.label = it.label + if (it.key in nativeFailed) " (backup AF)" else "" }
    }

    /**
     * Switches a failing zoom route to its direct backup, and a lens opened by itself back to its
     * combined camera ([itsFault]: remembered against it beyond this session). Each way is given up
     * at most once in a session. Returns false if there is no other way (left).
     */
    private fun fallBackToBackup(reason: String, itsFault: Boolean = true): Boolean {
        if (photoBusy) return false // no lens change then: the same lens again, which ends the burst
        val current = lenses.getOrNull(lensIndex) ?: return false
        val other = twinOf(current) ?: return false
        val alone = current.zoomRatio == 1f
        if (other.key in (if (alone) nativeFailed else aloneFailed)) return false
        // No camera is there while the camera service restarts: that isn't this route's fault. (Unless it went
        // down with a lens by itself: that one goes back all the same, and waits for the service there.)
        if (!(alone && itsFault) && !cameraThere(other.openId)) return false
        if (alone) {
            EventLog.log("Lens ${current.key} by itself failed ($reason); going through ${other.key}")
            aloneFailed += current.key
            if (itsFault) routes.failedAlone(other)
            stopRecording("Stopped: ${current.label} failed") // also cancels a warm-up
            lastResult = "${current.label}: stopped ($reason); reopened through the phone's combined camera"
        } else {
            EventLog.log("Native AF route ${current.key} failed ($reason); using backup ${other.key}")
            nativeFailed += current.key
            nameRoutes()
            stopRecording("Stopped: ${current.label} native AF route failed") // also cancels a warm-up
            lastResult = "${current.label}: native AF route stopped ($reason); switched to backup AF"
        }
        switchLens(lenses.indexOf(other), remember = false, exact = true)
        return true
    }

    /** The lenses as the controls have them, each once: back lenses by focal length, front last. */
    internal fun lensOrder(): List<Int> = lenses.indices.sortedWith(compareBy({ lenses[it].front }, { lenses[it].equivFocalMm })).filter { standsFor(it) == it }

    /** Drop-down of all working lenses (back lenses in zoom order, front last) plus a rescan. */
    internal fun showLensMenu(anchor: View = ui.lensAnchor) {
        if (recorder != null || stopping) return
        val menu = android.widget.PopupMenu(this, anchor)
        // Lenses can't be switched mid-scan, but a report can always be sent.
        val order = if (scanning) emptyList() else lenses.indices.sortedWith(compareBy({ lenses[it].front }, { lenses[it].equivFocalMm }))
        order.filter { inMenu(it) }.forEachIndexed { pos, i ->
            val l = lenses[i]
            val mark = if (i == lensIndex) "● " else ""
            menu.menu.add(0, i, pos, "$mark${l.label}  ·  ${"%.0f".format(l.equivFocalMm)} mm")
        }
        if (!scanning) menu.menu.add(1, RESCAN_ITEM, order.size, "Rescan lenses")
        menu.menu.add(1, DIAGNOSTICS_ITEM, order.size + 1, "Send diagnostics…")
        if (!scanning) menu.menu.add(1, BENCH_ITEM, order.size + 2, "Run capability bench")
        if (!scanning && recorder == null) menu.menu.add(1, RECHECK_ITEM, order.size + 4, "Re-check recording")
        menu.menu.add(1, STYLE_ITEM, order.size + 3, if (classicUi) "Switch to the Glass layout" else "Switch to the Classic layout")
        menu.setOnMenuItemClickListener { item ->
            when {
                item.itemId == RESCAN_ITEM -> rescanLenses()
                item.itemId == DIAGNOSTICS_ITEM -> sendDiagnostics()
                item.itemId == BENCH_ITEM -> openBench()
                item.itemId == RECHECK_ITEM -> recheckRecording()
                item.itemId == STYLE_ITEM -> setClassicUi(!classicUi)
                item.itemId != lensIndex -> {
                    val l = lenses[item.itemId]
                    // Both its ways are listed only after the combined camera has failed: then it's the one picked.
                    val picked = (if (l.zoomRatio != 1f) l else twinOf(l))?.let { it.key in nativeFailed } == true
                    if (nativeFailed.remove(l.key)) nameRoutes()
                    switchLens(item.itemId, exact = picked)
                }
            }
            true
        }
        menu.show()
    }

    internal fun sendDiagnostics() = Thread {
        runCatching { Diagnostics.share(this) }
            .onFailure { e -> runOnUiThread { lastResult = "Diagnostics failed: ${e.message}" } }
    }.start()

    internal fun openBench() = startActivity(Intent(this, com.authrec.bench.BenchActivity::class.java))

    // ---- Profiles ----

    /** The current settings as a profile called [name]. */
    private fun snapshotProfile(name: String) = Profile(
        name = name, look = currentView()?.label ?: ViewEntry.LogView.label,
        lutStrength = lutStrength, saturation = saturationPct, vibrance = vibrancePct,
        wbWarm = wbWarmth, wbTint = wbTint, edrOn = edrOn, edrHi = edrHighlights, edrLo = edrShadows,
        texture = photoTexture, clarity = photoClarity, dehaze = photoDehaze,
        aspect = aspect, superpixel = superpixel, fps = capture.fps, codec = codec, bitrate = bitrateMbps,
        recordLook = bakeLut, logProfile = profile,
    )

    /** Whether the current settings are [p]'s (the list marks it). */
    internal fun profileActive(p: Profile) = p.sameSettings(snapshotProfile(p.name))

    /** Profiles can't change the format mid-clip or mid-burst. */
    internal fun profilesUsable() = recorder == null && !stopping && !photoBusy

    internal fun promptSaveProfile() = askProfileName("Save as profile",
        "Keeps the look with its Adjust, eDR and Texture / Clarity / Dehaze, and the video format " +
            "(not exposure, the lens or noise reduction). A name you already use updates that profile.",
        profiles.firstOrNull { profileActive(it) }?.name ?: "", "Save") { saveProfile(it) }

    // No keyboard at first: in landscape it covers the dialog's buttons (Delete).
    internal fun promptEditProfile(p: Profile) = askProfileName("Rename \"${p.name}\"",
        "Or share it as a file (its look goes with it; whoever imports it keeps their own video format), or delete it.", p.name, "Rename",
        extras = listOf("Share" to { shareProfile(p) }, (if (isShelved(p)) "Bring back" else "Store away") to { setShelved(p, !isShelved(p)) },
            "Delete" to { deleteProfile(p) }),
        keyboard = false) { renameProfile(p, it) }

    internal fun isShelved(v: ViewEntry) = "look:${v.label}" in shelved
    internal fun isShelved(p: Profile) = "profile:${p.name}" in shelved
    internal fun setShelved(v: ViewEntry, on: Boolean) = setShelved("look:${v.label}", plainName(v), on)
    internal fun setShelved(p: Profile, on: Boolean) = setShelved("profile:${p.name}", p.name, on)

    private fun setShelved(key: String, name: String, on: Boolean) {
        if ((key in shelved) == on) return
        saveShelved(if (on) shelved + key else shelved - key)
        note(if (on) "\"$name\" stored away" else "\"$name\" back in the list")
        updateUi()
    }

    private fun saveShelved(keys: Set<String>) {
        shelved = keys
        prefs.edit().putStringSet("shelved", keys).apply()
    }

    /**
     * Hold a look or LUT in Glass's lists: store it away or bring it back; the user's own can
     * also be deleted from here (that asks again, in [promptDeleteView]).
     */
    internal fun promptView(v: ViewEntry) {
        val name = plainName(v)
        val stored = isShelved(v)
        val message = if (stored) "Stored away. Bring it back to put it in the list again."
            else "Store it away: it leaves the list and waits on the Shelf. Profiles that use it keep working."
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(4))
            addView(kit.label(name, 18f).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
            addView(kit.label(message, 13f, dim = true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        GlassDialog.show(this, kit, content, listOfNotNull(
            if (deletable(v)) GlassDialog.Action("Delete…", danger = true) { promptDeleteView(v) } else null,
            GlassDialog.Action("Cancel"),
            GlassDialog.Action(if (stored) "Bring back" else "Store away", main = true) { setShelved(v, !stored) },
        ), turn = ui.heldTurn)
    }

    /** A look made in the editor or an imported LUT: the user's to delete (Log and the built-in looks aren't). */
    internal fun deletable(v: ViewEntry) = v is ViewEntry.UserLook || v is ViewEntry.CubeFile

    private fun fileOf(v: ViewEntry): File? = when (v) {
        is ViewEntry.UserLook -> v.look.file ?: File(lutDir(), Look.safeName(v.look.name) + Look.SUFFIX)
        is ViewEntry.CubeFile -> v.file
        else -> null
    }

    /** A look's or LUT's name as the lists show it under their headings: no "★ " / "LUT ", no ".cube.txt". */
    internal fun plainName(v: ViewEntry) =
        v.label.removePrefix("★ ").removePrefix("LUT ").replace(Regex("""(\.cube)?(\.txt)?$""", RegexOption.IGNORE_CASE), "")

    /**
     * Asks, then deletes one of the user's looks or imported LUTs (owner, 2026-11-13: "make it so
     * that self created + imported LUTs are deletable"). Not mid-clip: the clip may be recording it.
     */
    internal fun promptDeleteView(v: ViewEntry) {
        if (!deletable(v)) return
        if (!profilesUsable()) return note("Looks can be deleted after the clip")
        val name = plainName(v)
        val users = profiles.filter { it.look == v.label }.map { "\"${it.name}\"" }
        val message = (if (v is ViewEntry.CubeFile) "The LUT is removed from AuthRec. The file you imported it from stays where it is."
            else "The look and its settings are removed.") + when (users.size) {
            0 -> ""
            1 -> " The profile ${users[0]} uses it and will open without a look."
            else -> " The profiles ${users.joinToString(", ")} use it and will open without a look."
        }
        if (kit.glass) {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(20), dp(24), dp(4))
                addView(kit.label("Delete \"$name\"?", 18f).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
                addView(kit.label(message, 13f, dim = true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            }
            GlassDialog.show(this, kit, content, listOf(GlassDialog.Action("Cancel"), GlassDialog.Action("Delete", main = true, danger = true) { deleteView(v) }),
                turn = ui.heldTurn)
        } else {
            android.app.AlertDialog.Builder(this)
                .setTitle("Delete \"$name\"?")
                .setMessage(message)
                .setPositiveButton("Delete") { _, _ -> deleteView(v) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun deleteView(v: ViewEntry) {
        val file = fileOf(v) ?: return
        if (!profilesUsable()) return note("Looks can be deleted after the clip")
        val name = plainName(v)
        if (file.exists() && !file.delete()) return note("\"$name\" couldn't be deleted")
        if (v is ViewEntry.CubeFile) prefs.edit().remove("lutInput:${file.name}").apply()
        saveShelved(shelved - "look:${v.label}")
        // The look in use stays; if it was this one, the first built-in look takes over.
        val current = views.getOrNull(viewIndex)?.label
        refreshViews(selectLabel = current.takeIf { it != v.label })
        applyView()
        note("\"$name\" deleted")
        settingsChanged()
    }

    /** Picks look or LUT [i] of [views]. */
    internal fun selectView(i: Int) {
        if (i !in views.indices || (simple && views[i] is ViewEntry.LogView)) return
        viewIndex = i
        applyView()
        settingsChanged()
    }

    /** What the imported LUT [file] gets converted to before the lookup (null: our log as is). */
    internal fun setLutInput(file: File, p: LogProfile?) {
        prefs.edit().putString("lutInput:${file.name}", p?.name ?: "NONE").apply()
        applyView()
        updateUi()
    }

    /** Sets everything [p] holds at once (one save, one redraw); its look is found by name. */
    internal fun applyProfile(p: Profile) {
        if (recorder != null || stopping || photoBusy) return
        val look = views.indexOfFirst { it.label == p.look }.takeIf { it >= 0 && !(simple && views[it] is ViewEntry.LogView) }
        look?.let { viewIndex = it }
        lutStrength = p.lutStrength.coerceIn(0, 100)
        saturationPct = p.saturation.coerceIn(0, 200)
        vibrancePct = p.vibrance.coerceIn(-100, 100)
        wbWarmth = p.wbWarm.coerceIn(-100, 100)
        wbTint = p.wbTint.coerceIn(-100, 100)
        edrOn = p.edrOn
        edrHighlights = p.edrHi.coerceIn(-100, 100)
        edrShadows = p.edrLo.coerceIn(-100, 100)
        photoTexture = p.texture.coerceIn(-100, 100)
        photoClarity = p.clarity.coerceIn(-100, 100)
        photoDehaze = p.dehaze.coerceIn(-100, 100)
        profile = p.logProfile
        renderer?.profile = profile
        aspect = p.aspect
        superpixel = p.superpixel
        bitrateMbps = p.bitrate
        if (bitrateMbps !in bitrateOptions()) bitrateMbps = bitrateOptions().minBy { abs(it - bitrateMbps) }
        bakeLut = p.recordLook
        applyView()
        applyLookAdjust()
        applyWbShift()
        applyTone()
        applyPhotoFinish()
        applyAspect()
        if (p.fps != capture.fps) setCapture(capture.copy(fps = p.fps))
        setCodec(p.codec) // saves and redraws; rebuilds the GL config for another bit depth
        note("Profile \"${p.name}\"" + if (look == null) " (its look \"${p.look}\" isn't here any more)" else "")
    }

    private fun saveProfile(typed: String) {
        val name = typed.ifEmpty { "Profile ${profiles.size + 1}" }
        val p = snapshotProfile(name)
        val i = profiles.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        profiles = if (i >= 0) profiles.toMutableList().also { it[i] = p } else profiles + p
        Profile.save(prefs, profiles)
        note("Profile \"$name\" ${if (i >= 0) "updated" else "saved"}")
        updateUi()
    }

    private fun renameProfile(p: Profile, name: String) {
        if (name.isEmpty() || name == p.name) return
        if (profiles.any { it !== p && it.name.equals(name, ignoreCase = true) }) return note("There's already a profile called \"$name\"")
        profiles = profiles.map { if (it === p) it.copy(name = name) else it }
        Profile.save(prefs, profiles)
        if (isShelved(p)) saveShelved(shelved - "profile:${p.name}" + "profile:$name")
        note("Profile renamed to \"$name\"")
    }

    private fun deleteProfile(p: Profile) {
        profiles = profiles.filter { it !== p }
        Profile.save(prefs, profiles)
        saveShelved(shelved - "profile:${p.name}")
        note("Profile \"${p.name}\" deleted")
    }

    /**
     * A name for a profile, in the layout's own dialog (Glass's panel, or the system's in Classic):
     * [action] gets the trimmed text; [extras] are more buttons (Share, Delete; the system's dialog
     * has room for the last only: Classic shares from the look menu).
     */
    private fun askProfileName(title: String, message: String, initial: String, action: String,
                               extras: List<Pair<String, () -> Unit>> = emptyList(), keyboard: Boolean = true, onName: (String) -> Unit) {
        val input = android.widget.EditText(this).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            isSingleLine = true
            hint = "e.g. B&W Dreamy"
            filters = arrayOf(android.text.InputFilter.LengthFilter(Profile.MAX_NAME))
            // The screen is landscape: a full-screen keyboard editor would hide the dialog.
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val done = { onName(input.text.toString().trim()) }
        val dialog: android.app.Dialog = if (kit.glass) {
            input.setTextColor(Glass.TEXT)
            input.setHintTextColor(Glass.TEXT_DIM)
            input.backgroundTintList = android.content.res.ColorStateList.valueOf(Glass.TEXT_DIM)
            val explanation = kit.label(message, 13f, dim = true)
            val buttonsWhileTyping = android.widget.FrameLayout(this)
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(20), dp(24), dp(4))
                addView(kit.label(title, 18f).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
                addView(explanation, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
                addView(LinearLayout(this@CameraActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(buttonsWhileTyping, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            }
            GlassDialog.show(this, kit, content, extras.map { (text, run) -> GlassDialog.Action(text, danger = text == "Delete") { run() } } + listOf(
                GlassDialog.Action("Cancel"),
                GlassDialog.Action(action, main = true) { done() },
            ), turn = ui.heldTurn, typing = GlassDialog.Typing(buttonsWhileTyping, listOf(explanation)))
        } else {
            android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setView(input)
                .setPositiveButton(action) { _, _ -> done() }
                .setNegativeButton("Cancel", null)
                .apply { extras.lastOrNull()?.let { (text, run) -> setNeutralButton(text) { _, _ -> run() } } }
                .show()
        }
        input.setOnEditorActionListener { _, id, _ ->
            if (id != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            dialog.dismiss()
            done()
            true
        }
        if (keyboard) {
            // (Glass's dialog makes room for the keyboard itself: it needs "resize" to hear of it.)
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                if (kit.glass) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE else 0)
            input.requestFocus()
        }
    }

    /** Drop-down of every look and LUT. */
    internal fun showViewMenu(anchor: View = ui.lookAnchor) {
        val menu = android.widget.PopupMenu(this, anchor)
        menu.menu.setGroupDividerEnabled(true)
        // Profiles first: a whole look (and format) in one tap. Not while recording or taking a photo.
        val free = profilesUsable()
        val now = snapshotProfile("")
        // A heading, not a choice: small and grey (disabled alone, it looked like any other item).
        if (profiles.any { !isShelved(it) }) menu.menu.add(PROFILE_GROUP, PROFILE_HEADER, 0, android.text.SpannableString("PROFILES").apply {
            setSpan(android.text.style.RelativeSizeSpan(0.75f), 0, length, 0)
            setSpan(android.text.style.ForegroundColorSpan(Color.GRAY), 0, length, 0)
        }).isEnabled = false
        profiles.forEachIndexed { i, p ->
            if (!isShelved(p)) menu.menu.add(PROFILE_GROUP, PROFILE_BASE + i, 1 + i, (if (p.sameSettings(now)) "● " else "") + p.name).isEnabled = free
        }
        menu.menu.add(PROFILE_GROUP, PROFILE_SAVE, 1 + profiles.size, "Save current as profile…")
        if (profiles.isNotEmpty()) {
            val sub = menu.menu.addSubMenu(PROFILE_GROUP, PROFILE_EDIT_MENU, 2 + profiles.size, "Rename or delete a profile ▸")
            profiles.forEachIndexed { i, p -> sub.add(PROFILE_EDIT_GROUP, PROFILE_EDIT_BASE + i, i, p.name) }
            val share = menu.menu.addSubMenu(PROFILE_GROUP, PROFILE_SHARE_MENU, 3 + profiles.size, "Share a profile as a file ▸")
            profiles.forEachIndexed { i, p -> share.add(PROFILE_EDIT_GROUP, PROFILE_SHARE_BASE + i, i, p.name) }
        }
        menu.menu.add(PROFILE_GROUP, PROFILE_IMPORT, 4 + profiles.size, "Import a preset file…")
        val first = 5 + profiles.size  // the looks' place in the menu, after the profiles
        views.forEachIndexed { i, v ->
            if ((simple && v is ViewEntry.LogView) || isShelved(v)) return@forEachIndexed
            val group = when (v) {
                ViewEntry.LogView -> 0
                is ViewEntry.BuiltIn -> 1
                is ViewEntry.UserLook -> 2
                is ViewEntry.CubeFile -> 3
            }
            menu.menu.add(group, i, first + i, (if (i == viewIndex) "● " else "") + v.label)
        }
        // An imported LUT is built for one log format; ours gets converted to it before the lookup.
        val cube = views.getOrNull(viewIndex) as? ViewEntry.CubeFile
        if (cube != null && !simple) {
            val current = lutInputOf(cube.file)
            val sub = menu.menu.addSubMenu(4, LUT_INPUT_MENU, first + views.size, "LUT expects: ${current?.label ?: "our log as is"} ▸")
            sub.add(5, LUT_INPUT_BASE, 0, (if (current == null) "● " else "") + "Our log as is (no conversion)")
            LogProfile.entries.forEach { p -> sub.add(5, LUT_INPUT_BASE + 1 + p.ordinal, p.ordinal + 1, (if (current == p) "● " else "") + p.label) }
        }
        if (!ispRunning) menu.menu.add(6, CREATE_LOOK_ITEM, first + views.size + 1, "Create a look…")
        menu.menu.add(6, MAKE_LOOK_ITEM, first + views.size + 1, "Make a look from words or a picture…")
        if (!simple) menu.menu.add(6, IMPORT_ITEM, first + views.size + 1, "Import a .cube LUT…")
        // The user's own looks and imported LUTs can go again (Glass: hold one in the list).
        val own = views.filter { deletable(it) }
        if (own.isNotEmpty() && !simple) {
            val sub = menu.menu.addSubMenu(6, VIEW_DELETE_MENU, first + views.size + 2, "Delete a look or LUT ▸")
            own.forEachIndexed { i, v -> sub.add(PROFILE_EDIT_GROUP, VIEW_DELETE_BASE + i, i, v.label) }
        }
        // The Shelf: what's stored away is used from here, and things go in and out (Glass: the
        // Looks sheet's Shelf tab, and holding an entry).
        val stored = profiles.filter { isShelved(it) }.map { it.name to { if (free) applyProfile(it) } } +
            views.withIndex().filter { (_, v) -> isShelved(v) && !(simple && v is ViewEntry.LogView) }.map { (i, v) -> v.label to { selectView(i) } }
        val storable = profiles.filter { !isShelved(it) }.map { it.name to { setShelved(it, true) } } +
            views.filter { !isShelved(it) && !(simple && it is ViewEntry.LogView) }.map { v -> v.label to { setShelved(v, true) } }
        val returnable = profiles.filter { isShelved(it) }.map { it.name to { setShelved(it, false) } } +
            views.filter { isShelved(it) }.map { v -> v.label to { setShelved(v, false) } }
        val shelfMenus = listOf("Stored away ▸" to stored, "Store one away ▸" to storable, "Bring one back ▸" to returnable)
        shelfMenus.forEachIndexed { m, (title, items) ->
            if (items.isEmpty()) return@forEachIndexed
            val sub = menu.menu.addSubMenu(7, SHELF_MENU + m, first + views.size + 3 + m, title)
            items.forEachIndexed { i, (name, _) -> sub.add(PROFILE_EDIT_GROUP, SHELF_BASE + m * 1000 + i, i, name) }
        }
        menu.setOnMenuItemClickListener { item ->
            when {
                item.itemId in SHELF_MENU until SHELF_MENU + 3 -> return@setOnMenuItemClickListener false
                item.itemId in SHELF_BASE until SHELF_BASE + 3000 ->
                    shelfMenus[(item.itemId - SHELF_BASE) / 1000].second.getOrNull((item.itemId - SHELF_BASE) % 1000)?.second?.invoke()
                item.itemId == LUT_INPUT_MENU || item.itemId == PROFILE_EDIT_MENU || item.itemId == PROFILE_SHARE_MENU || item.itemId == VIEW_DELETE_MENU ->
                    return@setOnMenuItemClickListener false // opens the submenu
                item.itemId == PROFILE_SAVE -> promptSaveProfile()
                item.itemId == PROFILE_IMPORT -> pickLut()
                item.itemId in PROFILE_SHARE_BASE until PROFILE_SHARE_BASE + profiles.size -> shareProfile(profiles[item.itemId - PROFILE_SHARE_BASE])
                item.itemId in PROFILE_EDIT_BASE until PROFILE_EDIT_BASE + profiles.size -> promptEditProfile(profiles[item.itemId - PROFILE_EDIT_BASE])
                item.itemId in PROFILE_BASE until PROFILE_BASE + profiles.size -> applyProfile(profiles[item.itemId - PROFILE_BASE])
                item.itemId == IMPORT_ITEM -> pickLut()
                item.itemId == MAKE_LOOK_ITEM -> openLookMaker()
                item.itemId == CREATE_LOOK_ITEM -> createLook()
                item.itemId in VIEW_DELETE_BASE until VIEW_DELETE_BASE + own.size -> promptDeleteView(own[item.itemId - VIEW_DELETE_BASE])
                item.itemId in LUT_INPUT_BASE..LUT_INPUT_BASE + LogProfile.entries.size -> cube?.let { setLutInput(it.file, LogProfile.entries.getOrNull(item.itemId - LUT_INPUT_BASE - 1)) }
                else -> selectView(item.itemId)
            }
            true
        }
        menu.show()
    }

    /**
     * The log format an imported LUT expects: what the user picked, else a guess from its file
     * name (most are named after their input, e.g. "…SLog3…"), else null (apply to our log as is).
     */
    internal fun lutInputOf(file: File): LogProfile? {
        prefs.getString("lutInput:${file.name}", null)?.let { return runCatching { LogProfile.valueOf(it) }.getOrNull() }
        val name = file.name.lowercase().replace(Regex("[^a-z0-9]"), "")
        return when {
            "slog3" in name || "sgamut3" in name || "slog" in name -> LogProfile.SLOG3
            "logc" in name || "alexa" in name || "arri" in name || "awg" in name -> LogProfile.LOGC3
            "applelog" in name -> LogProfile.APPLE_LOG
            name.startsWith("tealmaxx") -> LogProfile.SLOG3 // bundled; built for S-Log3 input
            else -> null
        }
    }

    internal fun rescanLenses() {
        if (recorder != null || scanning) return
        EventLog.log("Rescan requested")
        // A fresh start for the lenses that have two ways to them as well.
        cutAfProof()
        onProbation = false
        seenAlive = false
        aloneSilent = false
        nativeFailed.clear()
        aloneFailed.clear()
        aloneSecondGo.clear()
        routes.forget()
        teardownPipeline()
        findLensesThenStart(forceScan = true)
    }

    // ---- Zoom ----

    /**
     * Digital zoom on the lens in use (Renderer.zoom): 1 = the lens's whole frame. A pinch on the
     * picture or a drag along the lens chips moves it; past the next lens's field of view that
     * lens takes over at the matching zoom, and under 1 the shorter one does ([zoomLens]; inside a
     * clip too, as a lens change there).
     */
    internal var zoom = 1f
        private set
    /** What the gesture has asked for before the limits: it runs a little under 1 before a shorter lens takes over. */
    private var zoomWish = 1f
    private var lensHandoverMs = 0L
    /**
     * No lens change by zoom before this (elapsedRealtime): the first moments of a zoom drag on the
     * Glass lens track, while the control under the zoom ruler leaves the picture's glass, which
     * follows only with the camera's next frame (a lens change leaves the old lens's last frame on
     * the screen for most of a second). [lensChangeDue] looks again once it has passed.
     */
    private var lensChangeHeldUntil = 0L
    private val lensChangeDue = Runnable { if (resumed) setZoom(zoomWish) }

    /** Holds zoom's lens changes for [ms]; the digital zoom carries on, and the change comes after if still due. */
    internal fun holdLensChange(ms: Long) {
        lensChangeHeldUntil = SystemClock.elapsedRealtime() + ms
        info.removeCallbacks(lensChangeDue)
        info.postDelayed(lensChangeDue, ms)
    }

    /** The lens's own factor as its label has it ("2.6x" → 2.6; the front camera and unnumbered lenses 1). */
    internal fun lensFactor(l: Lens) = l.label.substringBefore('x').trim().toFloatOrNull()?.takeIf { it > 0f } ?: 1f

    /** The lens's factor times the digital zoom: 3.4 on the 2.6x at 1.3. */
    internal fun zoomTotal() = (lenses.getOrNull(lensIndex)?.let { lensFactor(it) } ?: 1f) * zoom

    /** The picture's 35 mm equivalent focal length: the lens's times the digital zoom (null without a lens). */
    internal fun zoomEquivMm() = lenses.getOrNull(lensIndex)?.let { it.equivFocalMm * zoom }

    /** The zoom as the chips show it ("3.4×"). */
    internal fun zoomLabel(): String {
        val total = zoomTotal()
        return (if (total >= 9.95f) "%.0f×" else "%.1f×").format(java.util.Locale.US, total)
    }

    internal fun zoomBy(factor: Float) = setZoom(zoomWish * factor)

    internal fun setZoom(wish: Float) {
        val cur = lenses.getOrNull(lensIndex) ?: return
        if (photoBusy || scanning) return
        val z = wish.coerceIn(0.5f, MAX_ZOOM)
        // Inside a clip the change is switchLens's lens change, which holds the picture for about
        // a second (the X14 can't run two back cameras at once): so it waits longer before the
        // next one, and going back to the shorter lens takes a firmer pinch out (the wish runs
        // under 1 while the picture stays at the whole frame), or a zoom wobbling round the
        // crossover would hold the picture again and again. Not while the ISP source records (no
        // lens change there) or a lens change is still under way.
        val inClip = recorder != null
        val mayChangeLens = zoomLens && !stopping && !warmingUp && !cur.front &&
            (!inClip || (recording && !ispRunning && pendingHandover == null)) &&
            SystemClock.elapsedRealtime() - lensHandoverMs > (if (inClip) 2000 else 900) &&
            SystemClock.elapsedRealtime() >= lensChangeHeldUntil
        if (mayChangeLens) {
            val back = lensOrder().filter { lenses[it].zooms }
            val pos = back.indexOf(lensIndex)
            val longer = back.getOrNull(pos + 1)
            val shorter = back.getOrNull(pos - 1)
            if (pos >= 0 && longer != null) {
                val ratio = lenses[longer].equivFocalMm / cur.equivFocalMm
                if (ratio > 1.05f && z >= ratio && handOverTo(longer, z / ratio)) return
            }
            if (pos >= 0 && shorter != null && z < (if (inClip) 0.85f else 0.94f)) {
                val ratio = cur.equivFocalMm / lenses[shorter].equivFocalMm
                if (ratio > 1.05f && handOverTo(shorter, z * ratio)) return
            }
        }
        zoomWish = z
        zoom = z.coerceAtLeast(1f)
        renderer?.zoomTarget = zoom
        ispRenderer?.zoom = zoom
        ui.onZoom()
    }

    /** Lens [index] takes over at zoom [z]; false (zoom untouched) when switchLens declined. */
    private fun handOverTo(index: Int, z: Float): Boolean {
        val before = zoom to zoomWish
        val from = lensIndex
        lensHandoverMs = SystemClock.elapsedRealtime()
        zoomWish = z.coerceIn(1f, MAX_ZOOM)
        zoom = zoomWish
        EventLog.log("Zoom hands over to ${lenses[index].label} at %.2f×${if (recorder != null) " (in the clip)" else ""}".format(zoom))
        switchLens(index, keepZoom = true)
        if (lensIndex != from) return true
        zoom = before.first
        zoomWish = before.second
        return false
    }

    /**
     * Switches to lens [index] with a fresh start (failure count, session layout), the better way
     * where it has two ([routeTo]); [exact]: this very one.
     */
    internal fun switchLens(index: Int, remember: Boolean = true, keepZoom: Boolean = false, exact: Boolean = false) {
        if (index !in lenses.indices || photoBusy) return
        var to = if (exact) index else routeTo(index)
        val alone = lenses[to].takeIf { !exact && it.zoomRatio != 1f }?.let { twinOf(it) }
        val prove = alone != null && afProofDue(lenses[to], alone)
        if (prove) to = lenses.indexOf(alone)
        val l = lenses[to]
        // While a clip records: the recording is taken off this lens's renderer and the next
        // lens's carries it on (back lenses only: the front camera is mounted the other way round).
        if (recorder != null) {
            val from = lenses.getOrNull(lensIndex)
            if (!recording || stopping || l.front || from == null || from.front || to == lensIndex) return
            if (ispRunning) return note("Changing lens while recording needs the RAW source")
            pendingHandover = renderer?.detachRecording() ?: return EventLog.log("Recording: no lens change, the clip couldn't be taken off ${from.label}")
            EventLog.log("Recording: lens change ${from.label} → ${l.label}")
        }
        EventLog.log("Switching to ${l.label} (${l.key})")
        if (!keepZoom) {
            zoom = 1f
            zoomWish = 1f
        }
        cutAfProof()
        onProbation = prove
        seenAlive = false
        aloneSilent = false
        silentTicks = 0
        darkTicks = 0
        lensIndex = to
        if (remember) prefs.edit().putString("lens", l.key).apply()
        cameraFailures = 0
        sessionVariant = 0
        layoutFailures = 0
        restartPipeline()
        // The lens didn't come up (no camera, no renderer): the clip ends with what it has.
        pendingHandover?.let {
            it.drop()
            pendingHandover = null
            endRecordingWithoutRenderer("Stopped: the ${l.label} lens couldn't be opened")
        }
        if (prove) startAfProof()
    }

    /** A recording waiting for the next lens's renderer (see [switchLens]). */
    private var pendingHandover: Renderer.Handover? = null

    /** Ends a clip no renderer is feeding any more (a lens change that failed). */
    private fun endRecordingWithoutRenderer(why: String) {
        val rec = recorder ?: return
        info.removeCallbacks(commitRecording)
        warmingUp = false
        recorder = null
        stopping = true
        updateUi()
        rec.stop { result ->
            val msg = "$why. Saved ${result.frames} frames, ${result.bytes / 1_000_000} MB" + (result.error?.let { " — $it" } ?: "")
            EventLog.log("Recording: $msg → ${result.uri}")
            runOnUiThread {
                stopping = false
                lastResult = msg
                updateUi()
                applyPose()
            }
        }
    }

    /**
     * Frames stop going to the renderer first, then the renderer finishes its frame and lets go of
     * GL, and only then are the camera and its readers closed (on the camera thread, behind any
     * request still being built there). The next camera's open queues up behind that close.
     */
    private fun teardownPipeline() {
        info.removeCallbacks(retryCamera)
        retryPending = false
        rememberAutoGain()
        camera?.reader?.setOnImageAvailableListener(null, null)
        renderer?.let { r ->
            r.release()
            keepLevel(r)
        }
        camera?.release()
        camera = null
        renderer = null
        val isp = ispCamera
        val ispR = ispRenderer
        ispCamera = null
        ispRenderer = null
        isp?.close()
        ispR?.release()
    }

    /** The lens the current renderer works for (lensIndex already names the next one during a switch). */
    private var rendererLens: String? = null

    /**
     * Each lens's auto gain (how far the RAW sits under the ISP's rendering), per phone model: a lens
     * starts from it instead of a fixed default, and keeps it when EV is moved before it was measured.
     */
    private fun autoGainKey(lens: String) = "autoGain_${Build.MODEL}_$lens"

    private fun rememberAutoGain() {
        val r = renderer?.takeIf { it.meter == null } ?: return
        val lens = rendererLens ?: return
        if (r.autoGainTrusted && !r.autoGainEv.isNaN()) prefs.edit().putFloat(autoGainKey(lens), r.autoGainEv).apply()
    }

    /** How the last back lens left the picture: the next one starts from there ([LevelHandover]). */
    private var leftLevel: LevelHandover.Level? = null
    /** adb levelmatch = false: a lens starts at its own brightness and colours, as before 2026-12-22. */
    private var levelMatch = true
    /** adb explogstart: how many of each new lens's first frames log their exposure. */
    private var expLogStart = 0

    private fun keepLevel(r: Renderer) {
        val lens = lenses.firstOrNull { it.key == rendererLens } ?: return
        // What the phone's own exposure aims at, for the lens the app exposes; not where it couldn't get there for want of light.
        val iso = camera?.latestMeta?.iso ?: 0
        if (!lens.front) r.exposureHabit().takeIf { !it.isNaN() && iso < (camera?.info?.isoRange?.upper ?: 0) * 0.95f }?.let {
            habitNow = it.coerceIn(-MOST_HABIT, MOST_HABIT)
            habitMs = SystemClock.elapsedRealtime()
            val was = prefs.getFloat(HABIT_KEY, habitNow)
            prefs.edit().putFloat(HABIT_KEY, was + 0.3f * (habitNow - was)).apply()
        }
        if (lens.front) leftLevel = null
        else r.level(lens.key, lens.equivFocalMm)?.let { leftLevel = it } // none before its first frame: the one before it stands
    }

    private fun takeOverLevel(r: Renderer) {
        val to = lenses.getOrNull(lensIndex)?.takeIf { !it.front && levelMatch } ?: return
        val level = leftLevel ?: return
        val from = lenses.firstOrNull { it.key == level.lens } ?: return
        val known = levelDifference(from, to)
        r.startFrom(level, to.equivFocalMm / from.equivFocalMm, known, inClip = pendingHandover != null) { measured ->
            if (from.sensorId != to.sensorId) {
                val all = levelDifferences(from, to) + if (from.sensorId > to.sensorId) -measured else measured
                prefs.edit().putString(levelKey(from, to), all.takeLast(5).joinToString(" ") { "%.3f".format(java.util.Locale.ROOT, it) }).apply()
            }
        }
    }

    /**
     * How many EV more exposure lens [to] needs than [from] for the same brightness (NaN: not known yet), and none
     * between two ways to the same sensor. The middle one of the last few measured, kept once per pair: one can be
     * far off, if the phone was turned from a dark wall to a bright one meanwhile.
     */
    private fun levelDifference(from: Lens, to: Lens): Float {
        if (from.sensorId == to.sensorId) return 0f
        val d = levelDifferences(from, to).sorted()
        if (d.isEmpty()) return Float.NaN
        return (d[d.size / 2] + d[(d.size - 1) / 2]) / if (from.sensorId > to.sensorId) -2f else 2f
    }
    private fun levelDifferences(from: Lens, to: Lens) = prefs.getString(levelKey(from, to), null)?.split(' ')?.mapNotNull { it.toFloatOrNull() } ?: emptyList()
    private fun levelKey(from: Lens, to: Lens) = "levelDiffs_${Build.MODEL}_${minOf(from.sensorId, to.sensorId)}_${maxOf(from.sensorId, to.sensorId)}"

    private fun restartPipeline() {
        softAf?.cancel()
        val t0 = SystemClock.elapsedRealtime()
        teardownPipeline()
        val t1 = SystemClock.elapsedRealtime()
        setupPipeline()
        val t2 = SystemClock.elapsedRealtime()
        if (t2 - t0 > 300) EventLog.log("Pipeline restart: ${t1 - t0} ms taking the old one down, ${t2 - t1} ms setting the new one up")
        if (resumed) {
            camera?.open(capture)
            openIsp()
        }
        updateUi()
    }

    private val retryCamera: Runnable = object : Runnable {
        override fun run() {
            // While the camera service has the camera down (restarting HAL, device still closing),
            // an attempt would only fail again and count against the lens: wait for it, up to 10 s.
            val id = lenses.getOrNull(lensIndex)?.openId
            if (id != null && (id in unavailableCameras || !cameraThere(id)) && SystemClock.elapsedRealtime() - retryWaitStartMs < 10_000) {
                info.postDelayed(this, 300)
                return
            }
            retryPending = false
            if (resumed && !scanning) restartPipeline()
        }
    }

    /**
     * Whether the camera service knows camera [id] just now. While its HAL restarts after a crash
     * it knows none, hidden lenses included (which the list of cameras never names).
     */
    private fun cameraThere(id: String): Boolean = SystemClock.elapsedRealtime() >= debugGoneUntilMs && runCatching {
        getSystemService(android.hardware.camera2.CameraManager::class.java).getCameraCharacteristics(id)
    }.isSuccess

    /** Debug (adb camgone=ms): until then the app behaves as if the camera service had no cameras. */
    private var debugGoneUntilMs = 0L

    /** The lens and time of the last second go given to a zoom route that failed after working (see [onCameraFailure]). */
    private var secondGoKey: String? = null
    private var secondGoMs = 0L

    /**
     * The lens couldn't even be looked up ([reason]): the camera service doesn't have it just now.
     * Tried again like any failure, where it used to end on a black screen with the service's
     * error text until the app was reopened (X14, 2026-11-13: its camera service died 15 s into a
     * clip, and the backup lens the app turned to wasn't there yet).
     */
    private fun cameraNotThere(reason: String) {
        val lens = lenses.getOrNull(lensIndex)
        cameraFailures++
        // A lens that isn't there by itself may be there through its combined camera.
        if (resumed && cameraFailures >= 2 && aloneByChoice() && fallBackToBackup(reason, itsFault = false)) return
        if (resumed && cameraFailures <= MAX_CAMERA_RETRIES) {
            val delay = minOf(4000L, 600L shl (cameraFailures - 1))
            EventLog.log("Lens ${lens?.key}: not there; retry $cameraFailures/$MAX_CAMERA_RETRIES in $delay ms")
            showMessage("Camera not available. Retrying ($cameraFailures/$MAX_CAMERA_RETRIES)…")
            retryPending = true
            retryWaitStartMs = SystemClock.elapsedRealtime() + delay
            info.postDelayed(retryCamera, delay)
            return
        }
        EventLog.log("Giving up on lens ${lens?.key}: not there after $cameraFailures tries")
        showMessage("Camera unavailable: $reason. Lens button → Rescan lenses, or Send diagnostics")
    }

    /**
     * The camera failed or stopped delivering frames. Retries with growing pauses (a HAL that just
     * restarted, or a previous device still closing, usually recovers within seconds), steps to a
     * plainer session layout if one keeps failing before its first frame, and finally retreats
     * to the main lens, so a bad moment never leaves a frozen screen.
     */
    private fun onCameraFailure(cam: RawCamera, reason: String) {
        if (cam !== camera || retryPending) return // an old session's late news, or already handled
        // A stall seen by the watchdog leaves the device open; let go of it so it shows as available.
        cam.close()
        stopRecording("Stopped: camera problem ($reason)") // also cancels a warm-up
        if (!resumed) return // onResume reopens
        val noFrames = (renderer?.frameCounter ?: 0L) == 0L
        val alone = aloneByChoice()
        // Refused with the GPU's mark on the RAW stream, perhaps because of it: the same lens and layout
        // without it (camera.RawMark) before this counts against either. (Frames that landed but that a
        // slow phone hasn't drawn yet are frames.) A lens that is by itself by choice has its combined camera
        // to go back to, and that's better than every lens losing the mark over it.
        if (renderer?.frameLanded != true && cam.layoutTried && !alone && cam.markFailed()) {
            EventLog.log("Lens ${lenses.getOrNull(lensIndex)?.key}: once more without the mark ($reason)")
            info.text = "Camera problem: $reason. Retrying…"
            retryPending = true
            retryWaitStartMs = SystemClock.elapsedRealtime() + 600
            info.postDelayed(retryCamera, 600)
            return
        }
        // A zoom route that had been delivering for seconds isn't a broken route: the failure is
        // more likely the camera service's (its HAL died 130 s into the X14's 2.6x, and the backup
        // lens wasn't there either until it had restarted). It gets one more go, once a minute;
        // failing again, or before it delivered, it goes to its backup as before. A lens by itself gets
        // one a session, and none if the camera service went down with it. Refused before it had tried
        // anything (another app has the camera, or the camera service is starting again), it is tried
        // again like any other lens, and that doesn't count against it.
        val key = lenses.getOrNull(lensIndex)?.key
        val now = SystemClock.elapsedRealtime()
        val secondGo = cam.resultsSeen >= 150 && (if (alone && key != null) cameraThere(lenses[lensIndex].openId) && aloneSecondGo.add(key)
            else key != secondGoKey || now - secondGoMs > 60_000)
        if (secondGo) {
            secondGoKey = key
            secondGoMs = now
        } else if ((!alone || cam.layoutTried || cameraFailures >= 2) && fallBackToBackup(reason, itsFault = cam.layoutTried)) return
        val lens = lenses.getOrNull(lensIndex)
        cameraFailures++
        // Only failures where this layout was actually tried count against it: an open refused
        // while the camera service restarts (IN_USE, disconnected: realme GT ME after its HAL
        // crashed) stepped a working layout down.
        if (noFrames && cam.layoutTried) layoutFailures++
        if (noFrames && cam.layoutTried && layoutFailures % 2 == 0 && sessionVariant < cam.lastVariant) {
            sessionVariant++
            layoutFailures = 0
            EventLog.log("Lens ${lens?.key}: no frames with this session layout twice; trying layout $sessionVariant")
        }
        if (cameraFailures <= MAX_CAMERA_RETRIES) {
            val delay = minOf(4000L, 600L shl (cameraFailures - 1))
            EventLog.log("Lens ${lens?.key}: retry $cameraFailures/$MAX_CAMERA_RETRIES in $delay ms ($reason)")
            showMessage("Camera problem: $reason. Retrying ($cameraFailures/$MAX_CAMERA_RETRIES)…")
            retryPending = true
            retryWaitStartMs = SystemClock.elapsedRealtime() + delay
            info.postDelayed(retryCamera, delay)
            return
        }
        val main = mainLensIndex()
        if (main != null && main != lensIndex) {
            EventLog.log("Lens ${lens?.key} keeps failing; switching to ${lenses[main].key}")
            showMessage("${lens?.label} failed ($reason); switched to ${lenses[main].label}")
            switchLens(main)
            return
        }
        EventLog.log("Giving up on lens ${lens?.key} after $cameraFailures failures")
        showMessage("Camera failed: $reason. Lens button → Rescan lenses, or Send diagnostics")
    }

    /**
     * A passing status line (clip saved, lenses found): Glass lets it go after a few seconds, the
     * classic layout keeps it until the next one, as it always did.
     */
    private fun note(msg: String) {
        lastResult = msg
        // The stats line redraws every second while frames flow, which drops it from view.
        if (!classicUi) info.postDelayed({ if (lastResult == msg) lastResult = null }, 8000)
    }

    /** Shows [msg] now (the stats line, which normally carries it, only updates while frames flow). */
    private fun showMessage(msg: String) {
        lastResult = msg
        info.text = msg
        updateUi()
    }

    private fun setupPipeline() {
        if (camera != null || ispCamera != null || stage != null) return
        if (wantIsp() && setupIspPipeline()) return
        lateinit var cam: RawCamera
        cam = try {
            if (SystemClock.elapsedRealtime() < debugGoneUntilMs) throw IllegalArgumentException("unknown device (camgone test)")
            RawCamera(this, cameraHandler, lenses.getOrNull(lensIndex), sessionVariant, inClip = pendingHandover != null) { reason ->
                runOnUiThread { onCameraFailure(cam, reason) }
            }
        } catch (e: Exception) {
            EventLog.log("Camera unavailable for lens ${lenses.getOrNull(lensIndex)?.key}", e)
            cameraNotThere(e.message ?: e.javaClass.simpleName)
            return
        }
        // One GL context for preview and encoder needs the recording's bit depth up front (EglCore).
        rendererTenBit = codec.tenBit && recordingLimits?.tenBit != false
        val r = Renderer(cam.info, cam.reader, { ts -> cam.metaFor(ts) }, { ts -> cam.metaArrived(ts) }, { cam.ispLinearLogAverage },
            rendererTenBit) { stats ->
            runOnUiThread { showStats(stats) }
        }
        // A new renderer's EVO starts from nothing: so does what it had asked of the sensor.
        evoSensorEv = 0f
        r.onEvoSensor = { ev ->
            runOnUiThread {
                if (renderer === r && evoSensorEv != ev) {
                    evoSensorEv = ev
                    applyExposure()
                }
            }
        }
        r.onNrShed = { why ->
            EventLog.log("Colour clean-up off for this clip: $why")
            runOnUiThread { note("Colour clean-up off for this clip: the phone can't keep up") }
        }
        r.onNrLighter = { why -> EventLog.log("Colour NR: Fast in place of Quality from here, $why") }
        if (recordingLimits?.tenBit == false) r.tenBitRecording = false
        rendererLens = lenses.getOrNull(lensIndex)?.key
        r.pacingLabel = rendererLens
        r.jumpZoom(zoom)
        if (appExposes()) r.meterByApp(exposureHabit())
        // Where the app exposes, the ISP's rendering isn't followed: as much gain as the main camera has, if that's known
        // (with the EV always moved it never is, as on a 15 Ultra of 2026-12-22), and else what it would start with.
        val gainOf = if (r.meter != null) mainLensIndex()?.let { lenses[it].key } else rendererLens
        r.seedAutoGain(gainOf?.let { prefs.getFloat(autoGainKey(it), Float.NaN) }?.takeIf { !it.isNaN() }
            ?: if (r.meter != null) Renderer.DEFAULT_GAIN_EV else Float.NaN)
        takeOverLevel(r)
        r.matrixEased = levelMatch
        r.expLogFrames = expLogStart
        lenses.getOrNull(lensIndex)?.let { l ->
            if (l.zoomRatio != 1f) cam.onTwoSensors = { routes.sawTwo(l, it) } else cam.focusMiddle = runByApp()
            if (cam.focusMiddle) r.middleEvery = LOOK_EVERY
        }
        cam.reader.setOnImageAvailableListener({ r.onFrameAvailable() }, Handler(cam.frameThread.looper))
        cam.onResult = { r.onFrameAvailable() } // a frame waiting for its capture result
        r.profile = profile
        r.superpixel = superpixel // made effective once the camera is set (applyAspect)
        r.cleanup = cleanup
        r.nrFast = nrFast
        r.shareColour = shareColour
        camera = cam
        renderer = r
        exposeFromLast(cam)
        applyPhotoFinish()
        // After the swap: these write to the current renderer (exposure was lost on lens switches
        // when it ran before it, e.g. Manual's digital EV).
        applyTone()
        applyLookAdjust()
        applyWbShift()
        applyExposure()
        r.glassRects = glassRects
        applyAspect()
        refreshViews(selectLabel = prefs.getString("view", null))
        applyView()
        attachSurface()
        resetFocusForLens()
        info.post(appExposureTick)
        info.post(focusTick)
        pendingHandover?.let { h ->
            pendingHandover = null
            r.resumeRecording(h) { err ->
                runOnUiThread {
                    lastResult = "Encoder surface failed: $err"
                    stopRecording()
                }
            }
        }
        updateUi()
        // The camera opens in onResume (which always follows): the camera service refuses
        // apps that aren't in the foreground yet.
    }

    private fun attachSurface() {
        val (holder, w, h) = surface ?: return
        val isp = ispRenderer
        val ispCam = ispCamera
        if (isp != null && ispCam != null) {
            val turned = display.rotation * 90
            displayQuarterTurns = if (ispCam.front) ((ispCam.sensorOrientation + turned) % 360) / 90
                else ((ispCam.sensorOrientation - turned + 360) % 360) / 90
            isp.mirror = mirrored()
            isp.attachSurface(holder.surface, w, h, displayQuarterTurns)
            return
        }
        val r = renderer ?: return
        val cam = camera ?: return
        // Quarter turns needed to show the back sensor upright at the current display rotation.
        val displayDeg = display.rotation * 90
        // Front sensors are mounted the other way round, so their rotation adds the display's.
        displayQuarterTurns = if (cam.info.front) {
            ((cam.info.sensorOrientation + displayDeg) % 360) / 90
        } else {
            ((cam.info.sensorOrientation - displayDeg + 360) % 360) / 90
        }
        r.mirror = mirrored()
        r.attachSurface(holder.surface, w, h, displayQuarterTurns)
    }

    /**
     * Treats a camera that stops delivering frames (a lens can stall in some conditions), or never
     * starts, like any other camera failure; and clears the failure count once a lens streams well.
     */
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            info.removeCallbacks(this)
            if (!resumed) return
            val isp = ispRenderer
            val ispCam = ispCamera
            if (isp != null && ispCam != null && !scanning && !retryPending && ispCam.openRequestedMs > 0) {
                val now = SystemClock.elapsedRealtime()
                val last = isp.lastFrameMs
                when {
                    last >= ispCam.openRequestedMs && now - last > 2500 -> onIspFailure(ispCam, "no frames for 2.5 s")
                    last < ispCam.openRequestedMs && now - ispCam.openRequestedMs > 8000 -> onIspFailure(ispCam, "no frames after opening")
                    cameraFailures > 0 && last >= ispCam.openRequestedMs && now - ispCam.openRequestedMs > 5000 && now - last < 500 -> {
                        cameraFailures = 0
                        if (lastResult?.startsWith("Camera problem") == true) lastResult = null
                    }
                }
            }
            val r = renderer
            val cam = camera
            if (r != null && cam != null && !scanning && !retryPending && !cam.referenceCapturing && cam.openRequestedMs > 0) {
                val now = SystemClock.elapsedRealtime()
                val last = r.lastFrameMs
                when {
                    // Frames of this open have arrived and then stopped.
                    last >= cam.openRequestedMs && now - last > 2500 -> onCameraFailure(cam, "no frames for 2.5 s")
                    // None yet since the (re)open. Logical cameras can take seconds to switch to a zoom
                    // route's lens (15 Ultra periscope: 4.2 s).
                    last < cam.openRequestedMs && now - cam.openRequestedMs > (if (cam.zoomRouted) 10_000 else 6000) ->
                        onCameraFailure(cam, "no frames after opening")
                    cameraFailures > 0 && last >= cam.openRequestedMs && now - cam.openRequestedMs > 5000 && now - last < 500 -> {
                        EventLog.log("Lens ${lenses.getOrNull(lensIndex)?.key} streaming again (layout $sessionVariant)")
                        cameraFailures = 0
                        layoutFailures = 0
                        if (lastResult?.startsWith("Camera problem") == true) lastResult = null
                    }
                }
                if (camera === cam && now - r.lastFrameMs < 1000) watchAlone(cam)
            }
            info.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(batteryReceiver, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, thermalListener)
        info.postDelayed(watchdog, 3000)
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        if (capture.ae == AeMode.PRIORITY) priorityTick.run()
        info.post(appExposureTick)
        info.post(focusTick)
        refreshViews(selectLabel = views.getOrNull(viewIndex)?.label)
        applyView()
        updateUi()
        resumed = true
        Updates.resumed(this)
        if (pendingScan) findLensesThenStart(forceScan = true) else {
            camera?.open(capture)
            openIsp()
        }
        // Once per phone and firmware, when the camera has settled (see RecordingCheck).
        if (recordingLimits == null) info.postDelayed({ startRecordingCheck() }, 5000)
    }

    /** What the recording check found on this phone (null: not checked yet). */
    internal var recordingLimits: RecordingCheck.Result? = null
        private set
    private var checkThread: Thread? = null

    private fun startRecordingCheck() {
        if (checkThread != null || recorder != null || stopping || scanning || !resumed || camera == null) return
        val largest = lenses.maxByOrNull { it.rawWidth.toLong() * it.rawHeight }?.let { it.rawWidth to it.rawHeight }
            ?: camera?.info?.size?.let { it.width to it.height } ?: return
        note("Checking what this phone records…")
        EventLog.log("Recording check: started, largest frame ${largest.first}x${largest.second}")
        checkThread = Thread({
            val r = runCatching { RecordingCheck.run(this, largest, BITRATES_4K.max()) { recorder != null || !resumed } }
                .onFailure { EventLog.log("Recording check failed", it) }.getOrNull()
            runOnUiThread {
                checkThread = null
                if (r == null) {
                    EventLog.log("Recording check: stopped (runs again later)")
                    return@runOnUiThread
                }
                EventLog.log("Recording check: box ${r.box?.let { "${it.first}x${it.second}" } ?: "none"}, " +
                    "10-bit ${r.tenBit}, max ${if (r.maxMbps > 0) "${r.maxMbps} Mbps" else "as offered"} (${r.summary})")
                applyRecordingLimits(r)
                val found = listOfNotNull(
                    if (!r.tenBit) "8-bit" else null,
                    r.box?.let { "4K up to ${it.first}×${it.second}" },
                    if (r.maxMbps > 0) "up to ${r.maxMbps} Mbps" else null)
                note(if (found.isEmpty()) "Recording check: everything works" else "This phone records " + found.joinToString(", "))
            }
        }, "recording-check").apply { start() }
    }

    private fun applyRecordingLimits(r: RecordingCheck.Result) {
        recordingLimits = r
        checkedBox = r.box
        if (!r.tenBit) renderer?.tenBitRecording = false
        if (bitrateMbps !in bitrateOptions()) setBitrate(bitrateOptions().last())
        updateUi()
    }

    /** Forgets what the check (and failed recordings) found and checks again. */
    internal fun recheckRecording() {
        RecordingCheck.clear(this)
        prefs.edit().apply { VideoCodec.entries.forEach { remove(encoderPaceKey(it)); remove(encoderBoxKey(it)); remove(encoderBoxFromKey(it)) } }.apply()
        recordingLimits = null
        checkedBox = null
        EventLog.log("Recording re-check requested")
        restartPipeline() // a fresh renderer finds its own 10-bit support again
        info.postDelayed({ startRecordingCheck() }, 3000)
    }

    /** The 4K frame of the current lens and aspect as recorded here, if smaller than the image (for Settings). */
    internal fun fourKLimit(): Pair<Int, Int>? {
        val cam = camera ?: return null
        val (w, _) = frameSize(cam, twoK = false)
        return recordedSize(cam, twoK = false).takeIf { it.first != w }
    }

    override fun onPause() {
        resumed = false
        rememberAutoGain()
        runCatching { unregisterReceiver(batteryReceiver) }
        getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener)
        orientationListener.disable()
        stopRecording() // also cancels a warm-up
        cutAfProof()
        // A burst under way is finished with the frames it has; saving goes on in the background.
        if (photoBusy) renderer?.finishPhotoNow()
        photoQueued = false
        info.removeCallbacks(retryCamera)
        retryPending = false
        camera?.close()
        ispCamera?.close()
        savePrefs()
        super.onPause()
    }

    override fun onDestroy() {
        getSystemService(android.hardware.camera2.CameraManager::class.java).unregisterAvailabilityCallback(availabilityCallback)
        renderer?.release()
        stage?.release()
        camera?.release()
        ispCamera?.close()
        ispRenderer?.release()
        cameraThread.quitSafely()
        super.onDestroy()
    }

    internal fun setSuperpixel(on: Boolean) {
        if (on == superpixel) return
        superpixel = on
        applyAspect() // the renderer and bitrate follow (syncResolution)
        settingsChanged()
        // The ISP source's stream is the recorded size: it is asked for anew.
        if (ispRunning && recorder == null && !stopping && !scanning) restartPipeline()
    }

    internal fun toggleAudio() {
        if (!audioOn && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERMISSIONS)
            return
        }
        audioOn = !audioOn
        settingsChanged()
    }

    // ---- Heat ----

    /**
     * HyperOS's PowerKeeper force-stops even the app in front once the battery passes ~48 °C (seen
     * on the Xiaomi 14: "mAllowedKillBatteryTempThreshhold is 48"; Android's own thermal status
     * still said "none" at 50 °C), and a recording cut off that way is lost. So the battery
     * temperature is watched: a warning as it climbs, and recording stops cleanly at [HOT_STOP_C].
     * Other makers do report a thermal status, some early: the realme GT Master Edition reached
     * SEVERE (heavy throttling) at 37.5–40 °C battery, which stopped every longer recording. A
     * throttled phone only records fewer frames (the renderer skips what it can't keep up with),
     * so recording stops at CRITICAL, where the system starts shutting things down.
     */
    private var batteryTempC = Float.NaN
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE
    private var heatLevel = 0

    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            val t = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (t != Int.MIN_VALUE) onHeat(t / 10f, thermalStatus)
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status -> onHeat(batteryTempC, status) }

    private fun onHeat(tempC: Float, status: Int) {
        if (status != thermalStatus) EventLog.log("Thermal status $status (battery %.1f °C)".format(tempC))
        batteryTempC = tempC
        thermalStatus = status
        val level = when {
            tempC >= HOT_STOP_C -> 3
            tempC >= HOT_WARN_C -> 2
            tempC >= WARM_C -> 1
            else -> 0
        }
        if (level != heatLevel) {
            EventLog.log("Battery %.1f °C (heat level $heatLevel → $level)".format(tempC))
            heatLevel = level
        }
        if (recorder != null && (tempC >= HOT_STOP_C || status >= PowerManager.THERMAL_STATUS_CRITICAL)) {
            EventLog.log("Stopping recording: battery %.1f °C, thermal status $status".format(tempC))
            stopRecording(if (tempC >= HOT_STOP_C) "Stopped: phone too hot (%.1f °C; the system closes apps at about 48 °C)".format(tempC)
                else "Stopped: phone too hot (the system reports critical heat)")
        }
    }

    /** One line about heat for the info text, or null while the phone is cool. */
    private fun heatNote(): String? = when {
        batteryTempC >= HOT_STOP_C -> "🌡 %.1f °C: too hot to record, let the phone cool".format(batteryTempC)
        batteryTempC >= HOT_WARN_C -> "🌡 %.1f °C: recording stops at %.0f °C".format(batteryTempC, HOT_STOP_C)
        batteryTempC >= WARM_C && (simple || infoLevel >= InfoLevel.STANDARD) -> "🌡 %.1f °C".format(batteryTempC)
        thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL -> "🌡 critical heat: too hot to record, let the phone cool"
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> "🌡 phone is throttling hard: frames will be skipped"
        thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> "🌡 phone is throttling (thermal status $thermalStatus)"
        else -> null
    }

    // ---- Recording ----

    internal fun toggleRecording() = when {
        photo -> takePhoto()
        recorder == null -> startRecording()
        else -> stopRecording()
    }

    // ---- Photo ----

    /** adb photoframes: burst length (debug; 0 = [PHOTO_FRAMES]). */
    private var debugPhotoFrames = 0

    /**
     * Photo mode's shutter: a short burst from the running RAW stream, merged (aligned) in RAW
     * and developed off the realtime path (full size, Quality colour NR on the merged frame:
     * Renderer.takePhoto), saved as a JPEG of the view and optionally the first frame's DNG
     * ([PhotoSaver]). The viewfinder keeps running, and the shutter is free again once the burst
     * is in: saving runs behind ([photoSaver]), and a press during a burst takes the next one
     * right after it (owner: "take another one almost instantly").
     */
    internal fun takePhoto() {
        val r = renderer ?: return
        val cam = camera ?: return
        if (recorder != null || stopping || scanning) return
        if (photoBusy || photosSaving.get() >= MAX_PHOTOS_SAVING) {
            photoQueued = true
            return
        }
        photoBusy = true
        photoQueued = false
        cutAfProof()
        val (fullW, _, keep) = frameSize(cam)
        val turn = recordingRotation()
        // The RAW is the sensor's image: never mirrored, and the front camera's half turn not applied.
        val rawTurn = frameTurn(baked = false).let { if (cam.info.front) (360 - it) % 360 else it }
        val lens = lenses.getOrNull(lensIndex)?.key
        // About PHOTO_BURST_NS of frames, at most PHOTO_FRAMES: Manual's long shutters get fewer.
        val frameNs = maxOf(1e9 / capture.fps, if (capture.ae == AeMode.MANUAL) capture.exposureNs.toDouble() else 0.0)
        val frames = debugPhotoFrames.takeIf { it > 0 } ?: (PHOTO_BURST_NS / frameNs).toInt().coerceIn(3, PHOTO_FRAMES)
        val battery = batteryTempC
        val raw = photoRaw
        info.postDelayed(photoTimeout, PHOTO_TIMEOUT_MS)
        updateUi()
        r.takePhoto(frames, keepRaw = raw, cropHeight = keep, onReference = { if (raw) cam.keepResult(it) }) { shot ->
            // GL thread. The tap only now, the burst taken: the motor shook a ¼ s frame when it came with the press.
            if (shot != null) tap(shutter = true)
            if (shot == null) {
                EventLog.log("Photo not taken (the camera stopped or switched)")
                runOnUiThread { photoDone("Photo not taken") }
                return@takePhoto
            }
            val dng = if (raw) cam.dngSource(shot.timestamp) else null
            savePhoto(shot, turn, dng, rawTurn, "on $lens, " + (if (turn != 0) "turned $turn°, " else "") + "battery %.1f °C".format(battery))
            runOnUiThread { photoDone(null) }
        }
    }

    /** [shot] into the save queue: JPEG (+ DNG from [dng]), the event log line, a note when saved. */
    private fun savePhoto(shot: Renderer.Photo, turn: Int, dng: Pair<android.hardware.camera2.CameraCharacteristics, android.hardware.camera2.CaptureResult>?,
                          rawTurn: Int, where: String) {
        photosSaving.incrementAndGet()
        photoSaver.execute {
            val t0 = SystemClock.elapsedRealtime()
            val saved = runCatching { PhotoSaver.save(this, shot, turn, dng, rawTurn) }
                .getOrElse { PhotoSaver.Result(null, 0, null, it.message ?: it.javaClass.simpleName) }
            val waiting = photosSaving.decrementAndGet()
            EventLog.log("${shot.summary} $where; saved in ${SystemClock.elapsedRealtime() - t0} ms" +
                (if (waiting > 0) " ($waiting more waiting)" else "") + ": " +
                (saved.jpeg?.let { "JPEG ${saved.jpegBytes / 1000} KB → $it" } ?: "no JPEG") +
                (saved.dng?.let { ", DNG → $it" } ?: "") + (saved.error?.let { " ($it)" } ?: ""))
            val msg = when {
                saved.jpeg == null -> "Photo not saved: ${saved.error}"
                saved.error != null -> "Photo saved (${saved.error})"
                saved.dng != null -> "Photo saved (JPEG + DNG)"
                else -> "Photo saved"
            }
            runOnUiThread {
                note(msg)
                if (photoQueued && !photoBusy && photo) takePhoto()
                updateUi()
            }
        }
    }

    private val photoTimeout = Runnable {
        if (!photoBusy) return@Runnable
        EventLog.log("Photo timed out")
        renderer?.cancelPhoto()
        photoDone("Photo not taken (timed out)")
    }

    /** The burst is over ([msg]: why there's no photo, else null: it's saving). */
    private fun photoDone(msg: String?) {
        info.removeCallbacks(photoTimeout)
        photoBusy = false
        msg?.let { note(it) }
        updateUi()
        applyPose()
        if (photoQueued && resumed && photo) takePhoto()
    }

    /**
     * A still while recording (asked for by someone the owner showed the app): the frame being
     * recorded, at its size, with the look (Renderer.takeSnap). No haptic tap: it would shake the clip.
     */
    internal fun takeSnap() {
        if (ispRunning) return note("A still while recording needs the RAW source")
        val r = renderer ?: return
        val cam = camera ?: return
        if (recorder == null || snapBusy || photosSaving.get() >= MAX_PHOTOS_SAVING) return
        snapBusy = true
        updateUi()
        val turn = recordingRotation()
        val lens = lenses.getOrNull(lensIndex)?.key
        r.takeSnap(frameSize(cam).third) { shot ->
            if (shot == null) {
                runOnUiThread {
                    snapBusy = false
                    updateUi()
                }
                return@takeSnap
            }
            savePhoto(shot, turn, null, 0, "on $lens" + if (turn != 0) ", turned $turn°" else "")
            runOnUiThread {
                snapBusy = false
                updateUi()
            }
        }
    }

    /**
     * Pre-roll: between pressing REC and the clip's first frame. The encoder already runs (its
     * frames are thrown away) while the GPU clocks up at full resolution and the encoder allocates
     * its buffers; see Recorder. Jumping straight in lost frames in some clips' first seconds.
     */
    internal var warmingUp = false
        private set
    /** A recording that failed only for want of 10-bit starts again (in 8-bit) once it's stopped. */
    private var retryAfterStop = false
    private val commitRecording: Runnable = object : Runnable {
        override fun run() {
            val rec = recorder
            if (!warmingUp || rec == null) return
            if (!rec.producedOutput || rec.crawls()) {
                // Nothing for it to put out: no frame has come yet (a lens only just opened, a camera service
                // starting again). It gets its pre-roll once they do.
                if (!rec.gotFrames) {
                    if (SystemClock.elapsedRealtime() - recordStartMs > NO_FRAMES_MS) stopRecording("Stopped: no frames from the camera")
                    else info.postDelayed(this, PRE_ROLL_MS)
                    return
                }
                // Nothing from the encoder in the whole pre-roll: give it a second more, then take it
                // as a size it doesn't take (Xiaomi 12 at 4096×3072: "Failed to configure w/h/f",
                // frames swallowed, nothing out, while Android said the size was fine).
                // Or it puts out three frames a second: that clip had 547 of 602 frames missing.
                if (!preRollExtended) {
                    preRollExtended = true
                    rec.countFromNow()
                    info.postDelayed(this, 1000)
                    return
                }
                val how = if (rec.producedOutput) "it only crawled along" else "it put out nothing"
                // Larger than most phones take: that's it, and no pace helps (the Xiaomi 12's was tried at three).
                val large = largeFrame(rec)
                if (!large && retryAtFrameRate(rec, "$how at ${rec.width}x${rec.height}")) return
                if (large || encoderBox == null) {
                    limitEncoder("$how at ${rec.width}x${rec.height}: retrying")
                    retryAfterStop = true
                    stopRecording()
                    return
                }
            }
            commitNow()
        }
    }

    private fun encoderPaceKey(codec: VideoCodec) = "encoderPace_${Build.MODEL}_${codec.name}"

    /** The clip before failed at its start with the encoder asked for more speed than the frame rate needs: this one isn't. */
    private var paceSuspected = false

    /** Whether to ask it for that ([Recorder.pace]): not on a phone where twice in a row a clip only began without. */
    private fun encoderHeadroom(codec: VideoCodec) = !paceSuspected && prefs.getInt(encoderPaceKey(codec), 0) < 2

    /** A clip begins: with the encoder asked for more speed, or only without, after it had failed at that. */
    private fun paceProven(rec: Recorder) {
        val key = encoderPaceKey(rec.config.codec)
        if (paceSuspected) {
            prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).apply()
            EventLog.log("The clip begins with the encoder paced for ${rec.pace} fps (${prefs.getInt(key, 0)}× in a row; from the second on it isn't asked for more)")
        } else if (rec.pace > rec.config.fps && prefs.contains(key)) {
            prefs.edit().remove(key).apply()
        }
    }

    /**
     * A clip that failed before it began, its encoder asked for more speed than the frame rate
     * needs: again without ([paceProven] keeps count). If it fails again it wasn't that, and the
     * other ways out follow (8-bit, a smaller frame). False: it wasn't asked, or the clip is running.
     */
    private fun retryAtFrameRate(rec: Recorder, why: String): Boolean {
        paceSuspected = warmingUp && rec.pace > rec.config.fps
        if (!paceSuspected) return false
        EventLog.log("Failed at the start with the encoder paced for ${rec.pace} fps ($why): again at ${rec.config.fps}")
        retryAfterStop = true
        stopRecording()
        return true
    }

    /** adb recscale=N: record at N % of the size (debug). */
    private var debugRecScale = 0
    /** adb recsize=WxH: the encoder's frame size whatever the lens's (the picture stretched to it), to time one lens at another's size. */
    private var debugRecSize: Pair<Int, Int>? = null

    /** One extra second of pre-roll for an encoder slow to start (see [commitRecording]). */
    private var preRollExtended = false
    /** The frame the recording check found this phone's encoder to take at most, if any ([RecordingCheck]). */
    private var checkedBox: Pair<Int, Int>? = null
    /**
     * What recordings have to fit inside: the check's limit, or [ENCODER_BOX] where a larger frame failed in a clip
     * ([limitEncoder]) at the phone's present temperature.
     */
    private val encoderBox: Pair<Int, Int>?
        get() = checkedBox ?: ENCODER_BOX.takeIf { limitedFrom().let { it.isFinite() && !(batteryTempC < it) } }

    private fun encoderBoxKey(c: VideoCodec = effectiveCodec()) = "encoderBox_${Build.MODEL}_${c.name}"
    private fun encoderBoxFromKey(c: VideoCodec = effectiveCodec()) = "encoderBoxFrom_${Build.MODEL}_${c.name}"

    /** The battery temperature (°C) from which on larger frames are too much for this phone's encoder; 0: always, NaN: not that anybody knows. */
    private fun limitedFrom(): Float = prefs.getFloat(encoderBoxFromKey(), Float.NaN).takeIf { it.isFinite() }
        // Found by a version that didn't ask how warm it was, and kept for good: a cool phone gets another try.
        ?: if (prefs.getBoolean(encoderBoxKey(), false)) ENCODER_COOL_C else Float.NaN

    /**
     * The encoder put out nothing for a frame larger than [ENCODER_BOX], or only crawled along ([Recorder.crawls]): clips stay
     * inside that, on this phone model, whenever it is nearly as warm as now. The Xiaomi 12's takes 4096×3072
     * at full speed while the phone is cool (its battery at 31–38 °C, a tester's six clips), and three or
     * four frames a second of it at 40. A few degrees of room, as a clip warms the phone and
     * can't change its size. One that fails on a cool phone never could.
     */
    private fun limitEncoder(what: String) {
        val from = if (batteryTempC >= ENCODER_COOL_C) batteryTempC - ENCODER_ROOM_C else 0f
        prefs.edit().putFloat(encoderBoxFromKey(), minOf(from, limitedFrom().takeIf { it.isFinite() } ?: from)).remove(encoderBoxKey()).apply()
        EventLog.log("The encoder: $what within ${ENCODER_BOX.first}x${ENCODER_BOX.second}" +
            if (from > 0f) ", as from %.1f °C on".format(java.util.Locale.US, from) else ", from now on")
    }
    private fun largeFrame(rec: Recorder) = debugRecSize == null && (rec.width > ENCODER_BOX.first || rec.height > ENCODER_BOX.second)
    /** Whether 4K is smaller than it could be only because the phone is warm (for Settings). */
    internal fun limitedByHeat() = checkedBox == null && limitedFrom() > 0f && encoderBox != null

    private fun commitNow() {
        warmingUp = false
        recorder?.takeIf { it.producedOutput && Recorder.debugPace == 0 }?.let { paceProven(it) }
        paceSuspected = false
        renderer?.commitRecording()
        ispRenderer?.commitRecording()
        recorder?.countFromNow()
        info.removeCallbacks(encoderWatch)
        info.postDelayed(encoderWatch, 1500)
        recordStartMs = SystemClock.elapsedRealtime()
        pausedMs = 0L
        updateUi()
    }

    private fun startRecording() {
        if (ispRunning) return startIspRecording()
        if (camera == null || renderer == null || stopping) return
        if (batteryTempC >= HOT_STOP_C) {
            showMessage("Phone too hot to record (%.1f °C); the system would close the app mid-recording".format(batteryTempC))
            return
        }
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            showMessage("Phone too hot to record (the system reports critical heat); let it cool")
            return
        }
        leaveUnproven() // can change the lens
        val cam = camera ?: return
        val r = renderer ?: return
        syncResolution()
        val (fullW, _, keep) = frameSize(cam)
        val recCodec = effectiveCodec()
        // Scaled down where this phone's encoder doesn't take the full frame (Xiaomi 12: 4096×2176 at most).
        val (boxW, boxH) = recordedSize(cam, effectiveSuperpixel())
        // adb recscale: smaller on purpose, to exercise and time the scaled develop path.
        val (w, h) = debugRecSize ?: if (debugRecScale in 30..99) (boxW * debugRecScale / 100 / 16 * 16) to (boxH * debugRecScale / 100 / 16 * 16) else boxW to boxH
        preRollExtended = false
        val turn = recordingRotation()
        val config = RecordConfig(recCodec, bitrateMbps, capture.fps, audioOn, cam.info.timestampsAreBoottime, turn, encoderHeadroom(recCodec))
        val rec = try {
            Recorder(this, config, w, h)
        } catch (e: Exception) {
            EventLog.log("Recorder setup failed", e)
            lastResult = "Can't record: ${e.message}"
            updateUi()
            return
        }
        rec.onFailed = { err ->
            runOnUiThread {
                if (recorder !== rec || retryAtFrameRate(rec, err)) return@runOnUiThread
                if (recCodec.tenBit && warmingUp) {
                    // The encoder took the 10-bit surface but failed on its frames: 8-bit from now on.
                    r.tenBitRecording = false
                    EventLog.log("10-bit encoding failed at the start ($err): recording in 8-bit")
                    retryAfterStop = true
                    stopRecording()
                } else {
                    stopRecording("Stopped: the encoder failed ($err)")
                }
            }
        }
        cutAfProof()
        recorder = rec
        warmingUp = true
        tap()
        recordStartMs = SystemClock.elapsedRealtime()
        lastResult = null
        EventLog.log("Recording ${w}x$h (${aspect.label}) ${recCodec.name} $bitrateMbps Mbps ${capture.fps} fps on ${lenses.getOrNull(lensIndex)?.key}, " +
            "${profile.name}, ${if (bakeLut || simple) "look baked" else "log"}" +
            (if (bakeLut && !simple && (photoTexture != 0 || photoClarity != 0 || photoDehaze != 0))
                " (texture %+d clarity %+d dehaze %+d)".format(photoTexture, photoClarity, photoDehaze) else "") + ", clean $cleanup, " +
            "eDR ${if (edrOn) "$edrHighlights/$edrShadows" else "off"}, " +
            "AE ${capture.ae.name.lowercase()}${if (capture.byApp) " (the app's)" else ""} EV %+.1f".format(exposureEv) +
            (camera?.latestMeta?.let { ", ISO ${it.iso} at 1/%.0f".format(1e9 / it.exposureNs.coerceAtLeast(1)) } ?: "") + ", " +
            (if (evoOn) "EVO %+.1f EV (sensor %+.1f), ".format(r.evoViewEv, r.evoSensorEv) else "") + "WB shift $wbWarmth/$wbTint, " +
            (if (mirrored()) "mirrored, " else "") +
            (if (turn != 0) "turned $turn° (phone held ${if (turn % 180 == 0) "upside down" else "upright"}), " else "") +
            "battery %.1f °C".format(batteryTempC))
        // In simple mode the recording is what you see, so bake the look in.
        r.startRecording(rec, capture.fps, bakeLut || simple, w, h, keep) { err ->
            runOnUiThread {
                if (recorder !== rec) return@runOnUiThread // its clip is over; another may have begun
                if (recCodec.tenBit && !r.tenBitRecording) {
                    // Found out only now (no 10-bit surface the encoder takes): straight again in 8-bit.
                    retryAfterStop = true
                    stopRecording()
                } else if (renderer !== r || !retryAtFrameRate(rec, "its surface: $err")) {
                    lastResult = "Encoder surface failed: $err"
                    stopRecording()
                }
            }
        }
        val limits = listOfNotNull(if (recCodec != codec) "8-bit" else null, if (w != fullW) "${w}×$h" else null)
        if (limits.isNotEmpty()) note("This phone records ${limits.joinToString(", ")}")
        // The preview runs at half resolution between recordings to save power; the pre-roll runs
        // at the recorded size so the GPU has clocked up before the clip starts.
        info.postDelayed(commitRecording, if (effectiveSuperpixel()) PRE_ROLL_2K_MS else PRE_ROLL_MS)
        updateUi()
    }

    /** [why]: shown with the result when something other than the user stopped the recording. */
    private fun stopRecording(why: String? = null) {
        info.removeCallbacks(commitRecording)
        // Stopped before the clip began: the encoder only ever had pre-roll, nothing to keep.
        val cancelled = warmingUp
        warmingUp = false
        val rec = recorder ?: return
        val stopFrames: ((String?) -> Unit) -> Unit = renderer?.let { r -> { done -> r.stopRecording(done) } }
            ?: ispRenderer?.let { r -> { done -> r.stopRecording(done) } } ?: return
        tap()
        // Measured now: recordedMs() leaves pauses out, and needs the recorder for an open one.
        val secs = recordedMs() / 1000.0
        val pauseCount = rec.pauses.count()
        recorder = null
        stopping = true
        updateUi()
        stopFrames { timing ->
            if (!cancelled) timing?.let { EventLog.log(it) }
            val gaps = renderer?.gaps
            rec.stop(discard = cancelled) { result ->
                if (cancelled) {
                    EventLog.log("Recording cancelled during the pre-roll" + (why?.let { ": $it" } ?: ""))
                    runOnUiThread {
                        stopping = false
                        why?.let { lastResult = it }
                        updateUi()
                        applyPose()
                        if (retryAfterStop) {
                            retryAfterStop = false
                            if (resumed) startRecording()
                        }
                    }
                    return@stop
                }
                val msg = (why?.let { "$it. " } ?: "") + "Saved ${result.frames} frames, ${result.bytes / 1_000_000} MB, " +
                    "≈%.0f Mbps".format(result.bytes * 8 / secs / 1e6) +
                    (if (result.audio) " + audio" else "") +
                    (if (pauseCount > 0) " ($pauseCount ${if (pauseCount == 1) "pause" else "pauses"})" else "") +
                    (result.error?.let { " — $it" } ?: "")
                EventLog.log("Recording: $msg → ${result.uri}")
                runOnUiThread {
                    stopping = false
                    if (why != null || result.error != null) lastResult = msg else note(msg)
                    updateUi()
                    applyPose()
                    if (retryAfterStop) { // the encoder fell behind: on in a new file ([encoderWatch])
                        retryAfterStop = false
                        if (resumed && result.error == null) {
                            startRecording()
                            note("This phone's video encoder fell behind at that size: the clip goes on in a second file, smaller")
                        }
                    } else if (why == null && result.error == null) gaps?.let { maybeSuggestLess(it, rec) }
                }
            }
        }
    }

    /**
     * A clip with holes in it, and what would have helped, said once per lens and system version.
     *
     * The camera itself left frames out: fewer a second may be all it needs. The Xiaomi 12's 0.7x takes 32.8 ms to
     * read its sensor out, of the 33.3 a frame has at 30 fps, and what the camera service then has to work out
     * for the next one often comes too late: 2–4 % of the frames missing whatever the app does, 0.2 % at 24
     * (2026-12-25). Or this phone didn't get through them: 4K with a look and dials baked in on the same phone,
     * hot, 20 a second.
     */
    private fun maybeSuggestLess(gaps: Renderer.Gaps, rec: Recorder) {
        val lens = lenses.getOrNull(lensIndex) ?: return
        val fps = rec.config.fps
        val all = gaps.camera + gaps.late + gaps.kept
        // (A hot phone's camera leaves frames out on any lens: that says nothing about this one.)
        if (recorder != null || photo || all < 5 * fps || batteryTempC >= TOO_WARM_TO_JUDGE_C) return
        val lost = gaps.camera + gaps.late
        fun once(what: String) = "gapHint_${what}_${lens.key}".let { key ->
            (prefs.getString(key, null) != Build.FINGERPRINT).also { if (it) prefs.edit().putString(key, Build.FINGERPRINT).apply() }
        }
        if (gaps.late >= GAPS_WORTH_IT && gaps.late * 100 >= all * 3 && !effectiveSuperpixel() && twoKOffered()) {
            if (!once("size")) return
            EventLog.log("Suggested 2K: $lost of $all frames missing in 4K")
            ui.showHint("This phone couldn't keep up: $lost of $all frames are missing. 2K superpixel is a quarter of the work.",
                "Use 2K", onAction = { if (recorder == null && !superpixel) setSuperpixel(true) })
        } else if (gaps.camera >= GAPS_WORTH_IT && gaps.camera * 100 >= all && fps > 24) {
            if (!once("fps")) return
            EventLog.log("Suggested 24 fps: the camera left out ${gaps.camera} of $all frames on ${lens.label} at $fps")
            ui.showHint("The phone's camera left out ${gaps.camera} of $all frames: its ${lens.label.replace("x", "×")} lens can't quite keep up with $fps a second. 24 gives it more time.",
                "Use 24 fps", onAction = { if (recorder == null) setFps(24) })
        }
    }

    /**
     * Every second and a half of a clip: an encoder that has fallen behind for good ([Recorder.crawls])
     * at a size above what nearly every phone takes. What's there is saved, and the clip goes on in a new
     * file at the size [encoderBox] now allows ([limitEncoder]).
     */
    private val encoderWatch: Runnable = object : Runnable {
        override fun run() {
            val rec = recorder ?: return
            if (warmingUp || stopping) return
            if (!rec.pauses.paused && rec.crawls() && (largeFrame(rec) || Recorder.debugCrawl > 0)) {
                Recorder.debugCrawl = 0
                limitEncoder("fell behind at ${rec.width}x${rec.height}: on in a new file")
                retryAfterStop = true
                return stopRecording("The encoder fell behind at ${rec.width}×${rec.height}: on in a new file")
            }
            rec.countFromNow()
            info.postDelayed(this, 1500)
        }
    }

    // ---- ISP source ----

    /**
     * Where the picture comes from (Settings → Source). RAW: developed here from the sensor's RAW,
     * everything in our hands. ISP: the camera's own 10-bit HLG video ([IspCamera]) with our log
     * and look on top ([IspRenderer]): one draw a frame instead of the whole develop, so the phone
     * runs cool, but the camera's noise reduction, sharpening and tone are in the picture, and
     * exposure, focus and white balance are its own (EV, AE lock and AWB lock still work; Manual,
     * Priority, tap focus, clean-up, EVO, WB trim and Snap need RAW). Video only: Photo mode
     * always develops RAW. Feedback item 110.
     */
    internal enum class Source(val label: String) { RAW("RAW"), ISP("ISP") }
    internal var source = Source.RAW
        private set
    private var ispCamera: IspCamera? = null
    private var ispRenderer: IspRenderer? = null
    private var ispEvSteps = 0
    /** Lenses the ISP source failed on in this session: they run on RAW. */
    private val ispBlocked = mutableSetOf<String?>()
    private var ispOfferedKey: String? = null
    private var ispOfferedValue = false

    /** The ISP source is what's running now. */
    internal val ispRunning get() = ispRenderer != null

    /**
     * The camera id and zoom that give a lens's processed video. A lens behind a logical camera
     * is reached by that camera's zoom, as the system camera does: a 10-bit stream asked of the
     * physical camera through it crashed the X14's camera service (2026-12-19).
     */
    private fun ispRoute(l: Lens?): Pair<String, Float>? = when {
        l == null -> null
        l.zoomRatio != 1f -> l.openId to l.zoomRatio
        // Opened by itself for RAW's sake: the phone's own video comes from the combined camera all the same.
        else -> twinOf(l)?.takeIf { it.key !in nativeFailed }?.let { it.openId to it.zoomRatio } ?: ((l.physicalId ?: l.openId) to 1f)
    }

    /** Whether the current lens has 10-bit HLG video at all (API 33+, and the camera lists it). */
    internal fun ispOffered(): Boolean {
        val l = lenses.getOrNull(lensIndex) ?: return false
        if (l.key != ispOfferedKey) {
            ispOfferedKey = l.key
            ispOfferedValue = ispRoute(l)?.let { IspCamera.offersHlg10(this, it.first) } == true
        }
        return ispOfferedValue
    }

    private fun wantIsp() = source == Source.ISP && !photo && lenses.getOrNull(lensIndex)?.key !in ispBlocked && ispOffered()

    internal fun cycleSource() = setSource(if (source == Source.RAW) Source.ISP else Source.RAW)

    internal fun setSource(s: Source) {
        if (s == source || recorder != null || stopping || photoBusy) return
        if (s == Source.ISP && !ispOffered()) {
            note("This lens has no 10-bit HLG video: the ISP source isn't available")
            updateUi()
            return
        }
        source = s
        ispBlocked.clear()
        EventLog.log("Source: ${s.name}")
        settingsChanged()
        if (!scanning && (camera != null || ispCamera != null)) restartPipeline()
    }

    /**
     * How much of the phone's own video look the ISP source keeps (owner, 1.0.0: "super saturated
     * and sharpened"): Natural turns its sharpening off, its noise reduction to the least and its
     * colour boost down ([IspCamera.naturalModes]); Clean is Natural with the phone's full
     * noise reduction; Phone's own leaves the camera's defaults.
     */
    internal enum class IspLook(val label: String) { NATURAL("Natural"), CLEAN("Clean"), PHONE("Phone's own") }
    internal var ispLook = IspLook.NATURAL
        private set

    internal fun cycleIspLook() = setIspLook(IspLook.entries[(ispLook.ordinal + 1) % IspLook.entries.size])

    internal fun setIspLook(l: IspLook) {
        if (l == ispLook || recorder != null || stopping) return
        ispLook = l
        EventLog.log("ISP picture: ${l.name}")
        settingsChanged()
        // Request keys only: the running session takes them, nothing reopens.
        ispCamera?.update(ispModes())
    }

    private fun ispModes(cam: IspCamera? = ispCamera): IspModes {
        val base = IspModes(fps = capture.fps, evSteps = ispEvSteps, aeLock = capture.ae == AeMode.LOCKED, awbLock = capture.awbLock)
        return if (ispLook == IspLook.PHONE || cam == null) base else cam.naturalModes(base, fullNr = ispLook == IspLook.CLEAN)
    }

    /** False where the lens can't be set up this way: the RAW pipeline is built instead. */
    private fun setupIspPipeline(): Boolean {
        val lens = lenses.getOrNull(lensIndex)
        val (id, zoom) = ispRoute(lens) ?: return false
        lateinit var cam: IspCamera
        val r: IspRenderer
        try {
            val size = IspCamera.streamSize(this, id, superpixel) ?: error("no video size of the sensor's shape")
            cam = IspCamera(this, cameraHandler, id, null, zoom, size) { reason -> runOnUiThread { onIspFailure(cam, reason) } }
            // One GL context for the viewfinder and the encoder: the recording's bit depth up front.
            rendererTenBit = codec.tenBit && recordingLimits?.tenBit != false
            r = IspRenderer(size.width, size.height, cam.timestampsAreBoottime, true, rendererTenBit) { stats -> runOnUiThread { showIspStats(stats) } }
        } catch (e: Exception) {
            EventLog.log("ISP source unavailable for lens ${lens?.key}", e)
            ispBlocked += lens?.key
            note("The ISP source isn't available on ${lens?.label} (${e.message}): using RAW")
            return false
        }
        EventLog.log("ISP source on lens ${lens?.key}: camera $id" + (if (zoom != 1f) " at zoom $zoom" else "") + ", ${cam.size.width}x${cam.size.height} HLG10")
        rendererLens = lens?.key
        // Exposure and focus are the camera's own here.
        if (capture.ae == AeMode.MANUAL || capture.ae == AeMode.PRIORITY || capture.af != AfMode.CONTINUOUS || capture.focusPoint != null) {
            capture = capture.copy(ae = if (capture.ae == AeMode.LOCKED) AeMode.LOCKED else AeMode.AUTO, af = AfMode.CONTINUOUS, focusPoint = null)
        }
        softAf?.cancel()
        stopSpotWatch()
        focusSquare.visibility = View.GONE
        ispEvSteps = 0
        ispCamera = cam
        ispRenderer = r
        r.profile = profile
        r.zoom = zoom
        applyTone()
        applyLookAdjust()
        applyExposure()
        r.glassRects = glassRects
        applyAspect()
        refreshViews(selectLabel = prefs.getString("view", null))
        applyView()
        attachSurface()
        updateUi()
        return true
    }

    /** Opens the ISP source's camera into its renderer (the foreground only, like [RawCamera.open]). */
    private fun openIsp() {
        val cam = ispCamera ?: return
        val r = ispRenderer ?: return
        val target = runCatching { r.cameraSurface }.getOrElse { return onIspFailure(cam, "GL setup failed") }
        cam.open(target, ispModes(cam))
    }

    /** Recorded frame of the ISP source: width, height, and the share of the stream's height it keeps (as [frameSize]). */
    private fun ispFrame(cam: IspCamera): Triple<Int, Int, Float> {
        val w = cam.size.width
        val h = cam.size.height
        if (aspect.ratio <= w.toFloat() / h + 0.01f) return Triple(w, h, 1f)
        val cropH = (Math.round(w / aspect.ratio / 16f) * 16).coerceAtMost(h)
        return Triple(w, cropH, cropH.toFloat() / h)
    }

    /**
     * The ISP source's camera failed or went quiet: two more tries, then this lens runs on RAW for
     * the session (the setting stays), so it never ends on a frozen screen.
     */
    private fun onIspFailure(cam: IspCamera, reason: String) {
        if (cam !== ispCamera || retryPending) return
        cam.close()
        stopRecording("Stopped: camera problem ($reason)")
        if (!resumed) return
        val lens = lenses.getOrNull(lensIndex)
        cameraFailures++
        if (cameraFailures <= 2) {
            val delay = 800L * cameraFailures
            EventLog.log("ISP source on lens ${lens?.key}: retry $cameraFailures/2 in $delay ms ($reason)")
            showMessage("Camera problem: $reason. Retrying ($cameraFailures/2)…")
            retryPending = true
            retryWaitStartMs = SystemClock.elapsedRealtime() + delay
            info.postDelayed(retryCamera, delay)
            return
        }
        EventLog.log("ISP source keeps failing on lens ${lens?.key} ($reason): RAW for this lens")
        ispBlocked += lens?.key
        cameraFailures = 0
        restartPipeline()
        note("The ISP source failed on ${lens?.label} ($reason): using RAW here")
    }

    private fun startIspRecording() {
        val cam = ispCamera ?: return
        val r = ispRenderer ?: return
        if (stopping) return
        if (batteryTempC >= HOT_STOP_C) {
            showMessage("Phone too hot to record (%.1f °C); the system would close the app mid-recording".format(batteryTempC))
            return
        }
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            showMessage("Phone too hot to record (the system reports critical heat); let it cool")
            return
        }
        val (fullW, fullH, keep) = ispFrame(cam)
        val recCodec = effectiveCodec()
        val (fitW, fitH) = Recorder.fitToEncoder(recCodec.mime, fullW, fullH, capture.fps)
        val (w, h) = encoderBox?.let { (bw, bh) -> Recorder.fitInside(fitW, fitH, bw, bh) } ?: (fitW to fitH)
        preRollExtended = false
        val turn = recordingRotation()
        val config = RecordConfig(recCodec, bitrateMbps, capture.fps, audioOn, cam.timestampsAreBoottime, turn, encoderHeadroom(recCodec))
        val rec = try {
            Recorder(this, config, w, h)
        } catch (e: Exception) {
            EventLog.log("Recorder setup failed", e)
            lastResult = "Can't record: ${e.message}"
            updateUi()
            return
        }
        rec.onFailed = { err -> runOnUiThread { if (recorder === rec && !retryAtFrameRate(rec, err)) stopRecording("Stopped: the encoder failed ($err)") } }
        recorder = rec
        warmingUp = true
        tap()
        recordStartMs = SystemClock.elapsedRealtime()
        lastResult = null
        EventLog.log("Recording ${w}x$h (${aspect.label}) ${recCodec.name} $bitrateMbps Mbps ${capture.fps} fps on ${lenses.getOrNull(lensIndex)?.key}, " +
            "ISP source (${cam.size.width}x${cam.size.height} HLG, ${ispLook.name} = ${cam.describeModes()}), ${profile.name}, ${if (bakeLut || simple) "look baked" else "log"}, " +
            "eDR ${if (edrOn) "$edrHighlights/$edrShadows" else "off"}, AE ${capture.ae.name.lowercase()}${if (capture.byApp) " (the app's)" else ""} EV %+.1f, ".format(exposureEv) +
            (if (mirrored()) "mirrored, " else "") + (if (turn != 0) "turned $turn°, " else "") + "battery %.1f °C".format(batteryTempC))
        r.startRecording(rec, capture.fps, bakeLut || simple, keep) { err ->
            runOnUiThread {
                if (recorder !== rec || (ispRenderer === r && retryAtFrameRate(rec, "its surface: $err"))) return@runOnUiThread
                lastResult = "Encoder surface failed: $err"
                stopRecording()
            }
        }
        // The same pre-roll as the RAW path: at 4K the camera skipped frames for the first second
        // after the encoder started (7 lost in 1.1 s with the short one, X14).
        info.postDelayed(commitRecording, if (superpixel) PRE_ROLL_2K_MS else PRE_ROLL_MS)
        updateUi()
    }

    /** ISO and shutter (ns) the ISP source's camera last used: it isn't [camera], so it has no `latestMeta`. */
    private var ispMetered: Pair<Int, Long>? = null

    /** ISO and shutter (ns) as the camera meters them; null until the lens's first frame. */
    internal fun metered(): Pair<Int, Long>? =
        if (ispRunning) ispMetered else camera?.latestMeta?.takeIf { it.exposureNs > 0 }?.let { it.iso to it.exposureNs }

    private fun showIspStats(stats: IspRenderer.Stats) {
        val cam = ispCamera ?: return
        val result = cam.latestResult
        val iso = result?.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)
        val shutter = result?.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0 }?.let { "1/${(1e9 / it).toInt()}" } ?: "-"
        val (fw, fh) = ispFrame(cam)
        exposureSlider.warn = false
        droppedFrames = stats.droppedWhileRecording
        lastEffectiveIso = iso
        ispMetered = result?.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0 }
            ?.let { ns -> iso?.let { it to ns } }
        ui.onStats()
        info.text = unbroken(buildString {
            heatNote()?.let { append(it) }
            if (!simple && infoLevel < InfoLevel.FULL) appendBriefInfo("$fw×$fh" + if (aspect != FrameAspect.OPEN_GATE) " ${aspect.label}" else "", iso, shutter)
            if (!simple && infoLevel == InfoLevel.FULL) {
                if (isNotEmpty()) append("\n")
                append("$fw×$fh" + (if (aspect != FrameAspect.OPEN_GATE) " ${aspect.label}" else "") + " · ISP source, ${ispLook.label.lowercase()} · ${profile.label} · records " +
                    (if (bakeLut) "the look" else "Log") + "\n")
                append("ISO ${iso ?: "-"} · $shutter · %.1f fps · frame %.1f ms".format(stats.fps, stats.glMs))
                if (stats.viewFps < stats.fps - 2) append(" · view %.0f fps".format(stats.viewFps))
                ispRenderer?.lutInput?.takeIf { it != profile && views.getOrNull(viewIndex) is ViewEntry.CubeFile }
                    ?.let { append("\nLUT expects ${it.label}: converting from ${profile.label}") }
            }
            appendRecording(stats.droppedWhileRecording)
            lastResult?.let { if (isNotEmpty()) append("\n"); append(it) }
        })
    }

    // ---- Looks and LUTs ----

    private fun lutDir() = File(getExternalFilesDir(null), "luts").apply { mkdirs() }

    /**
     * Copies the .cube LUTs and .look.json looks bundled in assets/luts into the LUT folder: once
     * each (deleting one there is respected), and never over a file of the same name (the user's
     * own copy, maybe edited since).
     */
    private fun installBundledLuts() {
        val installed = prefs.getStringSet("bundledLuts", emptySet())!!
        val names = assets.list("luts").orEmpty().filter {
            (it.endsWith(".cube", ignoreCase = true) || it.endsWith(Look.SUFFIX)) && it !in installed
        }
        names.forEach { name ->
            val target = File(lutDir(), name)
            if (target.exists()) return@forEach
            runCatching { assets.open("luts/$name").use { input -> target.outputStream().use { input.copyTo(it) } } }
        }
        if (names.isNotEmpty()) prefs.edit().putStringSet("bundledLuts", installed + names).apply()
    }

    /**
     * Adds the presets bundled in assets/presets (`<name>.authrec.json`, as Share writes them: the
     * owner's own, made on the phone) to the profiles, each with its look: once each, so one the
     * user deleted or renamed stays that way, and with this phone's video format like any import.
     */
    private fun installBundledPresets() {
        val installed = prefs.getStringSet("bundledPresets", emptySet())!!
        val names = assets.list("presets").orEmpty().filter { it.endsWith(Presets.SUFFIX) && it !in installed }.sorted()
        names.forEach { name ->
            runCatching {
                val text = assets.open("presets/$name").use { it.readBytes().toString(Charsets.UTF_8) }
                val result = Presets.import(text, lutDir(), profiles, here = {
                    it.copy(aspect = aspect, superpixel = superpixel, fps = capture.fps, codec = codec, bitrate = bitrateMbps,
                        recordLook = bakeLut, logProfile = profile)
                }) { file, expects -> prefs.edit().putString("lutInput:${file.name}", expects?.name ?: "NONE").apply() }
                if (profiles.none { it === result.profile }) profiles = profiles + result.profile
                EventLog.log("Bundled preset $name: ${result.note}")
            }.onFailure { EventLog.log("Bundled preset $name couldn't be installed", it) }
        }
        if (names.isNotEmpty()) {
            Profile.save(prefs, profiles)
            prefs.edit().putStringSet("bundledPresets", installed + names).apply()
        }
    }

    /** Rebuilds the view list: Log, built-in looks, the user's looks, imported .cube files. */
    private fun refreshViews(selectLabel: String?) {
        val files = lutDir().listFiles().orEmpty().sortedBy { it.name.lowercase() }
        val userLooks = files.filter { it.name.endsWith(Look.SUFFIX) }
            .mapNotNull { f -> runCatching { ViewEntry.UserLook(Look.load(f)) }.getOrNull() }
        val cubes = files.filter { it.extension.equals("cube", ignoreCase = true) }.map { ViewEntry.CubeFile(it) }
        views = listOf(ViewEntry.LogView) + Looks.presets.map { ViewEntry.BuiltIn(it) } + userLooks + cubes
        viewIndex = views.indexOfFirst { it.label == selectLabel }.takeIf { it >= 0 } ?: 1
    }

    /** Picks a file to import: a .cube LUT or a preset ([importFile] tells them apart). */
    internal fun pickLut() {
        if (keptForClip()) return
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*" // .cube has no registered MIME type (and a preset may arrive as anything)
        }, REQ_PICK_LUT)
    }

    /** The gallery ([RecordingsActivity]) on Videos, or on [pictures]: the way up this screen is, turning with the phone where this one does. */
    internal fun openGallery(pictures: Boolean = false) {
        startActivity(Intent(this, RecordingsActivity::class.java)
            .putExtra(RecordingsActivity.EXTRA_TAB, if (pictures) RecordingsActivity.TAB_PICTURES else null)
            .putExtra(LookEditorActivity.EXTRA_ORIENTATION, requestedOrientation)
            .putExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, ui.rotatesWithScreen && !debugPose))
    }

    /** Grabs the live log frame and opens the editor on the current look. */
    internal fun openLookEditor() = openOnFrame(maker = false)

    /**
     * True while a clip is under way: another screen would pause this one, which ends the clip
     * ([onPause]). Said in a toast, since the info lines are hidden behind the sheet it's tapped in.
     */
    private fun keptForClip(): Boolean {
        if (recorder == null && !warmingUp && !stopping) return false
        android.widget.Toast.makeText(this, "After the clip: this would stop the recording", android.widget.Toast.LENGTH_SHORT).show()
        return true
    }

    /**
     * Create: the editor on a new look, which starts as the current one looks (a look in use is
     * not written over: saving under its name asks first).
     */
    internal fun createLook() = openOnFrame(maker = false, new = true)

    /** Grabs the live log frame and opens Make a look (from words or a picture) on it. */
    internal fun openLookMaker() = openOnFrame(maker = true)

    /**
     * The look editor or Make a look, on the live log frame. Make a look also opens on the ISP
     * source, without a frame (it only shows the look there; the editor needs one to edit on).
     */
    private fun openOnFrame(maker: Boolean, new: Boolean = false) {
        if (keptForClip()) return
        if (ispRunning && !maker) return note("The look editor needs the RAW source")
        val sample = File(cacheDir, "look-sample.png")
        fun open(withFrame: Boolean = true) {
            val intent = Intent(this, if (maker) com.authrec.lookgen.LookGenActivity::class.java else LookEditorActivity::class.java)
                .putExtra(LookEditorActivity.EXTRA_PROFILE, profile.name)
                // The frame is the sensor's image: upright only in one pose of the phone.
                .putExtra(LookEditorActivity.EXTRA_TURN, if (camera == null) (heldDegrees.takeIf { it >= 0 } ?: 270).let { (it + 90) % 360 } else recordingRotation())
                // The editor starts the way up this screen is, and turns with the phone where this one does.
                .putExtra(LookEditorActivity.EXTRA_ORIENTATION, requestedOrientation)
                .putExtra(LookEditorActivity.EXTRA_FOLLOW_POSE, ui.rotatesWithScreen && !debugPose)
            if (withFrame) intent.putExtra(LookEditorActivity.EXTRA_SAMPLE, sample.absolutePath)
            if (maker) return startActivityForResult(intent, REQ_MAKE_LOOK)
            when (val v = views.getOrNull(viewIndex)) {
                is ViewEntry.UserLook -> intent.putExtra(LookEditorActivity.EXTRA_LOOK, v.look.file?.absolutePath)
                is ViewEntry.BuiltIn -> intent.putExtra(LookEditorActivity.EXTRA_PRESET, v.look.name)
                else -> Unit
            }
            intent.putExtra(LookEditorActivity.EXTRA_NEW, new).putExtra(LookEditorActivity.EXTRA_AI, true)
            // Texture, Clarity and Dehaze as they are now (Simple has none); and the profile in
            // use, which an edit of its look updates instead of making another beside it.
            if (!simple) intent.putExtra(LookEditorActivity.EXTRA_DIALS, intArrayOf(photoTexture, photoClarity, photoDehaze))
            if (!new) profiles.firstOrNull { profileActive(it) }?.let { intent.putExtra(LookEditorActivity.EXTRA_PROFILE_NAME, it.name) }
            debugEditorStyle?.let {
                intent.putExtra(LookEditorActivity.EXTRA_STYLE, it)
                // The editor before the Glass one, until the owner has compared them.
                if (it == "old") intent.setClass(this, OldLookEditorActivity::class.java)
            }
            startActivityForResult(intent, REQ_EDIT_LOOK)
        }
        if (ispRunning) return open(withFrame = false)  // (Make a look: the editor returned above)
        // Debug (adb editframe): a log frame from a file, so the editor opens where no camera runs (the emulator).
        debugEditFrame?.let { f ->
            runCatching { f.copyTo(sample, overwrite = true) }.onFailure { return note("editframe: ${it.message}") }
            return open()
        }
        val r = renderer ?: return if (maker) open(withFrame = false) else Unit
        r.captureLogFrame(1000) { bmp ->
            sample.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            runOnUiThread { open() }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_PICK_LUT -> data.data?.let { importFile(it) }
            // A look saved in the editor, or made in Make a look (from there, maybe through the editor).
            REQ_EDIT_LOOK, REQ_MAKE_LOOK -> data.getStringExtra(LookEditorActivity.EXTRA_LOOK)?.let { path ->
                // onResume follows and re-applies; point the selection at the saved look first.
                val saved = runCatching { Look.load(File(path)) }.getOrNull() ?: return
                refreshViews(selectLabel = ViewEntry.UserLook(saved).label)
                // Make a look's Texture / Clarity / Dehaze: camera settings, not part of the look, so
                // they're set and kept with it as a profile of the look's name (a name in use is
                // updated, as Save as profile does), and that profile is what's chosen.
                val dials = data.getIntArrayExtra(com.authrec.lookgen.LookGenActivity.EXTRA_DIALS)?.takeIf { it.size == 3 }
                // From the editor: the look was saved over the one it opened (an edit), and the
                // profile that keeps the dials (the one in use, for an edit of its look).
                val edited = data.getBooleanExtra(LookEditorActivity.EXTRA_EDITED, false)
                val profileName = data.getStringExtra(LookEditorActivity.EXTRA_PROFILE_NAME)
                var kept: Profile? = null
                dials?.let { d ->
                    photoTexture = d[0].coerceIn(-100, 100)
                    photoClarity = d[1].coerceIn(-100, 100)
                    photoDehaze = d[2].coerceIn(-100, 100)
                    // The colour on top of the look as Make a look and the editor showed it: full
                    // strength, no saturation/vibrance or WB trim (else the profile kept whatever
                    // the last look had, e.g. a −63 warmth trim, and came out unlike the preview;
                    // X14, 2026-12-21). Not for an edit of a look in place: what its strength and
                    // trims were set to is the person's, and the profile it is in keeps them.
                    if (!edited) {
                        lutStrength = 100
                        saturationPct = 100
                        vibrancePct = 0
                        wbWarmth = 0
                        wbTint = 0
                    }
                    applyLookAdjust()
                    applyWbShift()
                    applyPhotoFinish()
                    // Dials back at 0 with no profile named: a look alone holds all of it.
                    if (d.any { it != 0 } || profileName != null) {
                        val p = snapshotProfile((profileName ?: saved.name).take(Profile.MAX_NAME))
                        val i = profiles.indexOfFirst { it.name.equals(p.name, ignoreCase = true) }
                        profiles = if (i >= 0) profiles.toMutableList().also { it[i] = p } else profiles + p
                        Profile.save(prefs, profiles)
                        kept = p
                        EventLog.log("Look saved: profile \"${p.name}\" with Texture ${d[0]}, Clarity ${d[1]}, Dehaze ${d[2]}" + if (edited) " (an edit: strength and trims kept)" else "")
                    }
                }
                savePrefs()
                // Through the old editor the message doesn't know of the profile.
                data.getStringExtra(LookEditorActivity.EXTRA_MESSAGE)?.let { m ->
                    note(if (kept != null && "profile" !in m) "$m, with a profile of that name for its Texture, Clarity and Dehaze" else m)
                }
            }
        }
    }

    // ---- Presets: a profile and its look as one file (Presets) ----

    /** Writes [p] with its look to Download/AuthRec and opens the share sheet on it. */
    internal fun shareProfile(p: Profile) {
        if (keptForClip()) return
        val source = when (val v = views.firstOrNull { it.label == p.look }) {
            null -> return note("Can't share \"${p.name}\": its look \"${p.look}\" isn't here any more")
            ViewEntry.LogView -> Presets.LookSource.Log
            is ViewEntry.BuiltIn -> Presets.LookSource.BuiltIn(v.look.name)
            is ViewEntry.UserLook -> Presets.LookSource.Made(v.look)
            is ViewEntry.CubeFile -> Presets.LookSource.Cube(v.file, lutInputOf(v.file))
        }
        val version = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        Thread {
            runCatching {
                val name = Look.safeName(p.name) + Presets.SUFFIX
                // An earlier export of the same name goes: MediaStore would call this one "….authrec (2).json".
                runCatching {
                    contentResolver.delete(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${android.provider.MediaStore.Downloads.DISPLAY_NAME} = ? AND ${android.provider.MediaStore.Downloads.RELATIVE_PATH} = ?",
                        arrayOf(name, android.os.Environment.DIRECTORY_DOWNLOADS + "/AuthRec/"))
                }
                val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, Presets.MIME)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/AuthRec")
                }) ?: error("can't create $name")
                contentResolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(Presets.encode(p, source, version)) }
                EventLog.log("Preset \"${p.name}\" written to Download/AuthRec/$name")
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = Presets.MIME
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "AuthRec preset: ${p.name}")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, "Share \"${p.name}\""))
            }.onFailure { e ->
                EventLog.log("Sharing preset failed", e)
                runOnUiThread { note("Couldn't share \"${p.name}\": ${e.message}") }
            }
        }.start()
    }

    /** A file picked in Import or opened from another app: a preset, or else a .cube LUT. */
    private fun importFile(uri: Uri) {
        val head = runCatching {
            contentResolver.openInputStream(uri)!!.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (out.size() <= Presets.MAX_FILE_BYTES) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrElse { return note("Couldn't read that file: ${it.message}") }
        // Presets are JSON; a .cube starts with a title, a comment or numbers.
        if (head.firstOrNull { !it.toInt().toChar().isWhitespace() }?.toInt()?.toChar() != '{') return importLut(uri)
        if (head.size > Presets.MAX_FILE_BYTES) return note("Can't import: the file is too large")
        val result = runCatching {
            Presets.import(String(head, Charsets.UTF_8), lutDir(), profiles, here = {
                it.copy(aspect = aspect, superpixel = superpixel, fps = capture.fps, codec = codec, bitrate = bitrateMbps,
                    recordLook = bakeLut, logProfile = profile)
            }) { file, expects ->
                prefs.edit().putString("lutInput:${file.name}", expects?.name ?: "NONE").apply()
            }
        }.getOrElse { e ->
            EventLog.log("Preset import failed", e)
            return note("Can't import: ${e.message ?: "not an AuthRec preset"}")
        }
        val p = result.profile
        if (profiles.none { it === p }) {
            profiles = profiles + p
            Profile.save(prefs, profiles)
        }
        EventLog.log("Preset: ${result.note} (look \"${p.look}\")")
        refreshViews(selectLabel = views.getOrNull(viewIndex)?.label)
        // In use at once, unless a clip or a burst is under way: then it waits in the list.
        val usable = profilesUsable()
        if (usable) applyProfile(p)
        note(result.note + if (usable) "" else ": it's in Looks for after the clip")
        updateUi()
    }

    private fun importLut(uri: Uri) {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "imported.cube"
        val target = File(lutDir(), if (name.endsWith(".cube", ignoreCase = true)) name else "$name.cube")
        try {
            contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
            CubeLut.parse(target) // reject files that aren't valid 3D LUTs right away
        } catch (e: Exception) {
            target.delete()
            lastResult = "Not a usable .cube LUT: ${e.message}"
            updateUi()
            return
        }
        refreshViews(selectLabel = ViewEntry.CubeFile(target).label)
        applyView()
        note("Imported ${target.nameWithoutExtension}")
        settingsChanged()
    }

    internal fun cycleProfile() = setProfile(LogProfile.entries[(profile.ordinal + 1) % LogProfile.entries.size])

    internal fun setProfile(p: LogProfile) {
        profile = p
        renderer?.profile = profile
        ispRenderer?.profile = profile
        applyView()
        settingsChanged()
    }

    private var softenedFrom: CubeLut? = null
    private var softened: CubeLut? = null

    private fun applyView() {
        if (renderer == null && ispRenderer == null) return
        val lut = when (val v = views.getOrNull(viewIndex)) {
            null, ViewEntry.LogView -> null
            is ViewEntry.BuiltIn -> v.look.toLut(profile)
            is ViewEntry.UserLook -> v.look.toLut(profile)
            is ViewEntry.CubeFile -> runCatching { CubeLut.parse(v.file) }
                .onFailure { lastResult = "LUT error: ${it.message}" }
                .getOrNull()
        }
        val lutIn = (views.getOrNull(viewIndex) as? ViewEntry.CubeFile)?.let { lutInputOf(it.file) }
        // The same LUT softened once (a lens switch applies the view again, and the softening is
        // a sixth of a second of work on the phone).
        val shown = when {
            !lutSoften || lut == null -> lut
            softenedFrom === lut -> softened
            else -> com.authrec.color.LutSoften.soften(lut).also {
                softenedFrom = lut
                softened = it
                if (it !== lut) EventLog.log("Look %s softened: steps of up to %.2f a node now %.2f".format(
                    lut.name, com.authrec.color.LutSoften.maxStep(lut), com.authrec.color.LutSoften.maxStep(it)))
            }
        }
        renderer?.let {
            it.lutInput = lutIn
            it.setLut(shown)
        }
        ispRenderer?.let {
            it.lutInput = lutIn
            it.showLook = shown != null // the Log view: the log as recorded
            it.setLut(shown)
        }
        viewLut = shown
        hardChecks = 0
        hardSeen = 0
        applyEvo()
    }

    private fun showStats(stats: Renderer.Stats) {
        val cam = camera ?: return
        val m = stats.meta
        val shutter = if (m != null && m.exposureNs > 0) "1/${(1e9 / m.exposureNs).toInt()}" else "-"
        val (fw, fh) = frameSize(cam)
        val out = if (photo) "Photo ${cam.info.size.width}×${(cam.info.size.height * frameSize(cam).third).roundToInt()}" +
            (if (aspect != FrameAspect.OPEN_GATE) " ${aspect.label}" else "")
        else "$fw×$fh" + (if (aspect != FrameAspect.OPEN_GATE) " ${aspect.label}" else "") + if (effectiveSuperpixel()) " superpixel" else ""
        // Sensor ISO times the digital gain before the log curve: what the noise looks like.
        val gainEv = renderer?.totalGainEv ?: 0f
        val effectiveIso = m?.iso?.let { (it * Math.pow(2.0, gainEv.toDouble())).roundToInt() }
        exposureSlider.warn = (effectiveIso ?: 0) >= NOISY_ISO
        droppedFrames = stats.droppedWhileRecording
        lastEffectiveIso = effectiveIso
        maybeSuggestEdr()
        maybeSuggestSoften()
        ui.onStats()
        info.text = unbroken(buildString {
            heatNote()?.let { append(it) }
            if (!simple && infoLevel < InfoLevel.FULL) appendBriefInfo(out, m?.iso, shutter)
            if (!simple && infoLevel == InfoLevel.FULL) {
                if (isNotEmpty()) append("\n")
                // Pro records the look only with Settings → Record on Look (Simple always): said here,
                // or Log clips come as a surprise (owner: "Pro only records Log").
                append("$out · ${profile.label}" + (if (photo) "" else " · records " + if (bakeLut) "the look" else "Log") + "\n")
                append("ISO ${m?.iso ?: "-"} (≈${effectiveIso?.let { isoText(it) } ?: "-"} with gain) · $shutter · gain %+.1f EV · %.1f fps · frame %.1f ms".format(
                    gainEv, stats.fps, stats.gpuMs))
                // A viewfinder drawing fewer frames than are recorded looks choppy (the GL thread is behind).
                if (stats.viewFps < stats.fps - 2) append(" · view %.0f fps".format(stats.viewFps))
                renderer?.lutInput?.takeIf { it != profile && views.getOrNull(viewIndex) is ViewEntry.CubeFile }
                    ?.let { append("\nLUT expects ${it.label}: converting from ${profile.label}") }
                appendPriorityWarning()
                appendEvoInfo()
                if (m != null && m.shading == null) append("\nno lens shading map")
            }
            appendRecording(stats.droppedWhileRecording)
            lastResult?.let { if (isNotEmpty()) append("\n"); append(it) }
        })
    }

    /** The info text below Full: see [InfoLevel]. [frame]: the size that is recorded or taken. */
    private fun StringBuilder.appendBriefInfo(frame: String, iso: Int?, shutter: String) {
        fun line(text: String) { if (isNotEmpty()) append("\n"); append(text) }
        if (infoLevel == InfoLevel.STANDARD) line(frame + if (photo) "" else " · records " + if (bakeLut) "the look" else "Log")
        if (infoLevel >= InfoLevel.BASIC) line("ISO ${iso ?: "-"} · $shutter")
        appendPriorityWarning()
        if (infoLevel == InfoLevel.STANDARD) appendEvoInfo()
    }

    private fun StringBuilder.appendPriorityWarning() {
        if (ispRunning || capture.ae != AeMode.PRIORITY || !priorityAtLimit) return
        if (isNotEmpty()) append("\n")
        append("⚠ priority limits reached: image darker than target")
    }

    /** What EVO does, and what eDR could bring back. */
    private fun StringBuilder.appendEvoInfo() {
        renderer?.takeIf { evoOn }?.let { r ->
            append("\nEVO " + when (r.evoMode) {
                Evo.Mode.OFF -> "off in Manual"
                Evo.Mode.HOLD -> "held %+.1f EV".format(r.evoViewEv)
                Evo.Mode.RUN -> "%+.1f EV".format(r.evoViewEv)
            })
            if (abs(r.evoSensorEv) > 0.01f) append(" (sensor %+.1f)".format(r.evoSensorEv))
            if (r.evoBlownWithout > 0.005f) append(" · blown %.0f%% → %.0f%%".format(r.evoBlownWithout * 100, r.evoBlown * 100))
            if (!r.sensorRangeStops.isNaN()) append(" · sensor range ≈%.1f stops".format(r.sensorRangeStops))
        }
        renderer?.recoverableClipFraction?.takeIf { it > 0.01f && !edrOn && edrAvailable() }
            ?.let { append("\n%.0f%% of the view blown out; eDR can bring it back".format(it * 100)) }
    }

    /**
     * The clip being recorded. Glass has the time in its REC pill, so below Standard it says nothing
     * here unless frames get lost (owner: "off could also show frame drops (if they do happen …)").
     */
    private fun StringBuilder.appendRecording(dropped: Int) {
        val rec = recorder?.takeIf { !warmingUp && (classicUi || !simple) } ?: return
        val level = if (simple) InfoLevel.FULL else infoLevel
        val lost = if (dropped == 1) "1 frame dropped" else "$dropped frames dropped"
        if (!classicUi && level < InfoLevel.STANDARD) {
            if (dropped > 0) append((if (isNotEmpty()) "\n" else "") + "⚠ $lost")
            return
        }
        val secs = recordedMs() / 1000
        if (isNotEmpty()) append("\n")
        append("%s %d:%02d".format(if (paused) "❚❚ PAUSED" else "● REC", secs / 60, secs % 60))
        if (level < InfoLevel.STANDARD) {
            if (dropped > 0) append(" · ⚠ $lost")
            return
        }
        append(" · " + if (bakeLut || simple) "look baked in" else "clean log")
        if (simple) return
        val mb = rec.bytesWritten / 1_000_000
        if (level == InfoLevel.FULL) append(" · %d frames · %d MB · dropped %d".format(rec.framesWritten, mb, dropped))
        else append(" · %d MB".format(mb) + if (dropped > 0) " · ⚠ $lost" else "")
    }

    /**
     * A stats line wraps between its " · " items, not inside one: upright, "frame 8.9 ms" left its
     * "ms" alone on the next line (QA, 2026-11-13). Long items (a file's name) still wrap.
     */
    private fun unbroken(text: String) = text.lines().joinToString("\n") { line ->
        if (" · " !in line) line
        else line.split(" · ").joinToString("\u00A0· ") { if (it.length <= 30) it.replace(' ', '\u00A0') else it }
    }

    /** An ISO to read: in k / M past 100 000 (the EV slider's gain on a dark scene gave "≈2026213"). */
    internal fun isoText(iso: Int) = when {
        iso >= 1_000_000 -> "%.1fM".format(iso / 1e6)
        iso >= 100_000 -> "${(iso / 1000.0).roundToInt()}k"
        else -> "$iso"
    }

    /** Sensor ISO × the digital gain before the log curve, as of the last stats update. */
    internal var lastEffectiveIso: Int? = null
        private set

    /** Seconds in a row the view has shown blown highlights that the RAW still holds. */
    private var clipSeconds = 0

    /**
     * Simple mode, once ever: when bright parts stay blown out in the view although the RAW holds
     * them (what eDR fixes), suggest eDR and say what it does.
     */
    private fun maybeSuggestEdr() {
        val r = renderer ?: return
        if (!simple || edrOn || recorder != null || !edrAvailable() || prefs.getBoolean("edrHintShown", false)) {
            clipSeconds = 0
            return
        }
        clipSeconds = if (r.recoverableClipFraction > EDR_HINT_CLIP) clipSeconds + 1 else 0
        if (clipSeconds < 3) return
        prefs.edit().putBoolean("edrHintShown", true).apply()
        EventLog.log("Suggested eDR (%.0f%% of the view blown out, recoverable)".format(r.recoverableClipFraction * 100))
        showEdrHint()
    }

    /** Stats updates since the look changed, and checks in a row that found the scene in its hard steps. */
    private var hardChecks = 0
    private var hardSeen = 0

    private fun softenHintKey() = "softenHint:" + (views.getOrNull(viewIndex)?.label ?: "")

    /**
     * Once per look: when the look in use has hard steps between neighbouring colours and a good
     * part of the scene sits in them (flat patches with hard borders; LutSoften), offer to soften
     * the look. Checked every third stats update, on a small copy of one frame, and only until
     * the look has had its hint.
     */
    private fun maybeSuggestSoften() {
        val r = renderer ?: return
        if (lutSoften || viewLut == null || recorder != null || photoBusy || !r.lookHasHardSteps) return
        if (++hardChecks % 3 != 0 || prefs.getBoolean(softenHintKey(), false)) return
        val key = softenHintKey()
        r.measureHardSteps { share ->
            runOnUiThread {
                if (key != softenHintKey() || lutSoften) return@runOnUiThread
                hardSeen = if (share > SOFTEN_HINT_SHARE) hardSeen + 1 else 0
                if (hardSeen < 2) return@runOnUiThread
                prefs.edit().putBoolean(key, true).apply()
                EventLog.log("Suggested softening the look (%.0f%% of the view in its hard steps)".format(share * 100))
                showSoftenHint()
            }
        }
    }

    private fun showSoftenHint() = ui.showHint("This look has hard steps between colours, and they show in this scene as flat patches.",
        "Soften the look", onAction = { setLutSoften(true) })

    private fun showEdrHint() = ui.showHint("Bright parts are blowing out. eDR brings them back and lifts the shadows a little.",
        "Turn on eDR", onAction = { setEdr(true) })

    /**
     * adb control, for testing without touching the phone
     * (adb shell am start -n com.authrec/.CameraActivity --es cmd rec ...). Extras:
     * cmd = rec | stop | edit (look editor) | create (the editor on a new look) | makelook (Make a look) | dumpcams (log every camera id) | refshot (RAW+ISP JPEG
     *   reference into files/ref/, see tools/refshot),
     * codec = HEVC_10 | HEVC_8 | AVC_8, bitrate = Mbps, fps = 24|25|30, source = RAW | ISP,
     * bake / superpixel / audio / wblock / simple = true|false, profile = APPLE_LOG | SLOG3 | LOGC3,
     * view = index into the view list, ae = AUTO | LOCKED | MANUAL | PRIORITY, ev = EV (float),
     * iso = ISO, shutter = 1/x denominator, af = CONTINUOUS | MANUAL, focus = diopters (float),
     * clean = 0..3, strength / sat / vib = percent (vib: -100..100),
     * tap = "x,y" in 0..1 image coordinates, lens = lens key (e.g. "0", "3", "5/4"), chip = "1x" | "2.6x" … (as a tap on
     *   that lens in the controls: the app chooses the way to it),
     * teleroute = auto | direct | combined (kept: a lens that has two ways to it always by itself, or never, see
     *   camera.LensRoutes), routeforget = true (`--ez`: what was found out about them, and how bright the lenses are
     *   against each other), afdead = true (`--ez`: lenses opened by themselves have no autofocus from the next one on),
     * levelmatch = false (`--ez`: a lens starts at its own brightness, with whatever colours the phone gives its first
     *   frames, as before 2026-12-22: gl.LevelHandover, Renderer.easeMatrix),
     * rawlens = "open/physical" + zoom = ratio (stream an arbitrary route; not saved),
     * owntaps = true (taps on a lens opened by itself go to our contrast AF),
     * afverbose = true|false (log AF state every frame), layout = 0..2 (session layout, see
     * RawCamera.variant), cmd = failcam (simulate a camera failure) | rescan, lock = true (with tap:
     * lock focus there), afreset = true (as a double-tap), fullpreview = true|false (full-res preview),
     * fakeheat = °C (pretend battery temperature, until the next real reading) after fakeheatdelay ms,
     * lutinput = APPLE_LOG | SLOG3 | LOGC3 | NONE (what the selected imported LUT expects),
     * tonehi / tonelo = -100..100 (the eDR curve; switches eDR on), edr = true|false, evo = true|false (`--ez`), evostrength = 0..3 (`--ei`),
     * evoverbose = true (`--ez`: log EVO's state twice a second), evodim = weight (`--ef`: EVO's midtone guard, 0 = off),
     * evodump = true (`--ez`: log EVO's measure of the scene once, 3 s later, for tools/evosim),
     * explog = frames (`--ei`: log every frame's exposure and each part of the gain for that many frames), explogstart =
     *   the same for each lens's first frames from the next lens change on,
     * evostep = EV (`--ef`, with explog: EVO asks this of the sensor and takes it back every 75 logged frames),
     * camgone = ms (`--ei`: 2.5 s later the camera fails and the camera service has no cameras for that long),
     * wbwarm / wbtint = -100..100 (white balance trim), mirror = true (front camera as a mirror image),
     * ui = glass | classic (rebuilds the screen),
     * edrhint = reset (the one-time eDR suggestion may come again) | show (show it now),
     * aspect = 4:3 | 16:9 | 2:1 | 2.39:1 (recorded frame), viewfinder = fit | fill (the whole image | the recorded frame
     * as large as the screen allows), glasstiming = true (log the backdrop's GPU time),
     * glassrim = 0..3 (`--ei`: the Glass rim: the old hairline | sheen | sheen + the scene's light (default) | that stronger),
     * glasslit = 1..5 (`--ei`: lit shapes' fill, see GlassBackdrop.litStyle; 2 ships), glassgrid = N (`--ei`: squares a side the glass shapes are drawn with),
     * glassbend = 0..4 (`--ei`: how the glass bends, see GlassBackdrop.bendStyle; 3 ships), glass = a,b,c,d,e (`--es`: the glass's size for 4, see GlassBackdrop.glass),
     * scene = <image file> | off (a picture in the camera image's place, to look at the controls over any scene;
     *   a bare name is a file in the app's external files folder: `adb push x.jpg /sdcard/Android/data/com.authrec/files/`),
     * stage = true (with scene: no camera at all, the picture and the controls' glass only; works on the emulator;
     *   until the app is stopped),
     * pipetiming = true (log each pipeline stage's time, with glFinish between them; pipefinish = false: without it,
     * the GL thread's own time per stage),
     * quads = false (full-size clips, and without colour NR the viewfinder between clips, take the longer way through
     * the GPU of before 2026-12-22; quadsidle = false: only the viewfinder does; quadsnr = false: only clips with colour NR;
     * quads2k = false: only 2K clips without colour NR, as those with it do;
     * quadshalf = false: 2K clips and the viewfinder with colour NR take all of it, not only its last passes),
     * pulsems = ms (`--ei`: the REC dot's steps; 16 = at the display's rate, as before 2026-12-22),
     * quadcheck = true (the next viewfinder frame developed both ways; the event log says what they differ by),
     * rawcopy = true (the camera's RAW is copied for the GPU as before 2026-12-22, not read from the camera's buffer),
     * stamps = 0 | 1 | 2 (--ei: capture results whose time isn't their image's, the lens's own | the combined camera's too),
     * rawmark = false (with layout = 0: the RAW stream isn't marked as the GPU's, as before 2026-12-22: camera.RawMark),
     * nrdebug = true (log colour NR's frame-wide motion measure every 30 frames),
     * bakedview = false (view math per pixel instead of the baked view LUT, to compare),
     * recdebug = split | dropkey | bars | off (encoder output handling: deliver frames in pieces /
     * lose the first key frame; bars: colour bars in the recording; see Recorder),
     * encpace = fps (`--ei`: the pace asked of the encoder; 30 = the frame rate's, as before 2026-12-22; 0 = the usual; -1 = none),
     * scaledshort = false (`--ez`: 4K clips on a phone whose encoder takes a smaller frame go the long way, as before 2026-12-25),
     * encbox = off | °C (what's known of the encoder's trouble with frames larger than 4096×2160: forget it, or as if found
     *   from that battery temperature on; 0 = always; see also fakeheat), enccrawl =
     *   seconds (`--ei`: once, as if the encoder fell behind that far into a clip, whatever its size; 0 = off),
     * encbuffers = true|false (the encoder's buffers made ahead; false = one by one in the first draws, as before 2026-12-22),
     * open = settings | adjust | ae | iso | shutter | wb | fps | recordings (open that panel or
     * screen, for screenshots on phones that refuse injected taps),
     * recscale = 30..99 (`--ei`: record at that % of the size, to time the scaled develop path; 0 = off),
     * slowframe = ms (`--ei`: each recorded frame takes that much longer, a hot phone's backlog; 0 = off),
     * nightiso = effective ISO where the night limit starts (`--ei`, until the next lens switch; 0 = off),
     * nrfast = true|false (`--ez`: colour NR's Fast variant instead of Quality),
     * nrlighter = true|false (`--ez`: Fast in Quality's place, as where Quality turned out too much for the phone),
     * photo = true|false (`--ez`: Photo mode), cmd = photo (take one, in Photo mode), photoraw =
     * true|false (`--ez`: a DNG too), photoframes = burst length (`--ei`, 0 = default),
     * photomerge = false (`--ez`: no burst merge, to compare), photoalign = false (`--ez`: merged
     * without aligning), photoshake = quads (`--ei`: each burst frame read that far off, 0 = off),
     * photoedge = false (`--ez`: merge burst frames past their own edge too, the smeared bands of before 2026-12-19),
     * photocolour = false (`--ez`: a photo's red and blue as plain differences from green, before 2026-12-23), sharecolour = false (`--ez`:
     * every pixel's own colour to the encoder), encopts = "key=value,…" | off (more settings for the encoder; its own are listed in logcat),
     * photodemosaic = false (`--ez`: photos demosaiced as video is, the dotted edges under LED light of before 2026-12-19),
     * photonr = 0..3 (`--ei`: a photo's colour NR: off, low, normal, high), photonrold = true (`--ez`: the video NR run
     * four times on the view, as before 2026-12-19),
     * texture / clarity / dehaze = −100..100 (`--ei`: Photo mode's dials), cmd = snap (a still while recording),
     * presetsave / preset / presetdelete = name (save the current settings as a profile, apply one, delete one),
     * presetshare = name (write it as a file and open the share sheet), presetimport = uri (import that file),
     * turn = 0 | 90 | 180 | 270 (`--ei`: as if the phone were held that many degrees clockwise from landscape: the
     * screen turns; -1 = follow the sensor again), layerturn = the same for the controls' layer alone (as before 2026-12-19),
     * torch = true|false (`--ez`), haptics = true|false (`--ez`: the taps at REC, stop, pause and a photo),
     * zoom = digital zoom on the lens in use (`--ef`; past the next lens's field of view that lens takes over),
     * lutsoften = true|false (`--ez`: hard looks softened), softenhint = reset | show (the offer to soften a look),
     * fakelenses = "0.6x,1x,2.6x" | off (Glass's lens control drawn for these back lenses, to look at its layout),
     * settingssheet = 1 | 0 (`--ei`: Glass's settings sheet with tabs, or the flat list before 2026-12-19, to compare;
     * until the process ends. On a running app the screen is rebuilt for it and the intent's other extras are dropped:
     * send them in a second command).
     */
    internal fun handleCommands(intent: Intent?) {
        // Launchers add their own extras (Xiaomi's sends e.g. "profile"); only adb-style intents
        // without the launcher category are commands.
        if (intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true) return
        val extras = intent?.extras ?: return
        if (extras.containsKey("settingssheet") && (extras.getInt("settingssheet") != 0) != com.authrec.ui.tabbedSettings) {
            com.authrec.ui.tabbedSettings = extras.getInt("settingssheet") != 0
            if (!classicUi && !recording) {
                recreate()
                return
            }
        }
        if (recorder == null) {
            if (extras.containsKey("simple")) setSimple(extras.getBoolean("simple"))
            if (extras.containsKey("photo")) setPhoto(extras.getBoolean("photo"))
            if (extras.containsKey("photoraw")) setPhotoRaw(extras.getBoolean("photoraw"))
            extras.getString("codec")?.let { setCodec(VideoCodec.valueOf(it)) }
            extras.getString("source")?.let { v -> Source.entries.firstOrNull { it.name == v }?.let { setSource(it) } }
            extras.getString("isplook")?.let { v -> IspLook.entries.firstOrNull { it.name == v }?.let { setIspLook(it) } }
            if (extras.containsKey("bitrate")) bitrateMbps = extras.getInt("bitrate")
            if (extras.containsKey("bake")) bakeLut = extras.getBoolean("bake")
            if (extras.containsKey("superpixel")) setSuperpixel(extras.getBoolean("superpixel"))
            if (extras.containsKey("audio")) audioOn = extras.getBoolean("audio") &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            extras.getString("profile")?.let {
                profile = LogProfile.valueOf(it)
                renderer?.profile = profile
                applyView()
            }
            var c = capture
            if (extras.containsKey("fps")) c = c.copy(fps = extras.getInt("fps"))
            extras.getString("ae")?.let { c = c.copy(ae = AeMode.valueOf(it)) }
            if (extras.containsKey("iso")) c = c.copy(iso = extras.getInt("iso"))
            if (extras.containsKey("shutter")) c = c.copy(exposureNs = 1_000_000_000L / extras.getInt("shutter"))
            if (extras.containsKey("wblock")) c = c.copy(awbLock = extras.getBoolean("wblock"))
            extras.getString("af")?.let { c = c.copy(af = AfMode.valueOf(it), focusPoint = null) }
            if (extras.containsKey("focus")) c = c.copy(focusDiopters = extras.getFloat("focus"))
            if (extras.containsKey("torch")) c = c.copy(torch = extras.getBoolean("torch"))
            if (c != capture) setCapture(c)
        }

        // Debug: stream an arbitrary route, e.g. rawlens=5/4 zoom=2.6 (not saved to the lens list).
        extras.getString("rawlens")?.takeIf { recorder == null }?.let { route ->
            val (openId, physId) = route.split("/").let { it[0] to it.getOrNull(1) }
            val cm = getSystemService(android.hardware.camera2.CameraManager::class.java)
            val c = cm.getCameraCharacteristics(physId ?: openId)
            val size = LensProbe.rawSize(c)!!
            val focal = c.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
            val sensor = c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
            val lens = Lens(openId, physId, false, focal * 43.27f / kotlin.math.hypot(sensor.width, sensor.height), size.width, size.height,
                "test $route", extras.getFloat("zoom", 1f))
            lenses = lenses.filterNot { it.label.startsWith("test ") } + lens
            switchLens(lenses.lastIndex, remember = false, exact = true)
        }
        if (extras.containsKey("afdead")) com.authrec.camera.RawCamera.debugAfDead = extras.getBoolean("afdead")
        if (extras.containsKey("levelmatch")) levelMatch = extras.getBoolean("levelmatch")
        if (extras.containsKey("appae")) appAe = extras.getBoolean("appae")
        if (extras.containsKey("alonedark")) LensRoutes.debugDark = extras.getFloat("alonedark")
        if (extras.getBoolean("routeforget")) {
            routes.forget()
            aloneFailed.clear()
            aloneSecondGo.clear()
            prefs.edit().apply { prefs.all.keys.filter { it.startsWith("levelDiffs_") }.forEach { remove(it) } }.apply()
        }
        extras.getString("teleroute")?.let { v ->
            LensRoutes.Force.entries.firstOrNull { it.name.equals(v, ignoreCase = true) }?.let { routes.force = it }
            aloneFailed.clear()
            if (recorder == null && routeTo(lensIndex) != lensIndex) switchLens(lensIndex, keepZoom = true)
        }
        extras.getString("lens")?.let { key ->
            lenses.indexOfFirst { it.key == key }.takeIf { it >= 0 && it != lensIndex && recorder == null }?.let { switchLens(it, exact = true) }
        }
        // As a tap on that lens's chip: the way there is the app's choice. (Commands arrive before onResume, taps when the picture is there.)
        extras.getString("chip")?.let { factor ->
            info.postDelayed({
                lensOrder().firstOrNull { lenses[it].label.substringBefore(' ') == factor }?.takeIf { it != lensIndex }?.let { switchLens(it) }
            }, 1000)
        }
        if (extras.containsKey("stamps")) com.authrec.camera.RawCamera.debugStamps = extras.getInt("stamps")
        if (extras.containsKey("rawmark")) com.authrec.camera.RawMark.off = !extras.getBoolean("rawmark")
        // Debug: force a session layout (see RawCamera.variant) on the current lens.
        if (extras.containsKey("layout") && recorder == null) {
            sessionVariant = extras.getInt("layout").coerceIn(0, 2)
            restartPipeline()
        }
        if (extras.containsKey("ev")) setExposureEv(extras.getFloat("ev"))
        if (extras.containsKey("clean")) {
            cleanup = extras.getInt("clean").coerceIn(0, 3)
            renderer?.cleanup = cleanup
        }
        if (extras.containsKey("nrfast")) setNrFast(extras.getBoolean("nrfast"))
        if (extras.containsKey("nrlighter")) Renderer.qualityTooMuch = extras.getBoolean("nrlighter")
        if (extras.containsKey("view")) {
            viewIndex = extras.getInt("view").coerceIn(0, views.lastIndex)
            applyView()
        }
        // Debug: the current imported LUT's expected input (APPLE_LOG | SLOG3 | LOGC3 | NONE = as is).
        extras.getString("lutinput")?.let { v ->
            (views.getOrNull(viewIndex) as? ViewEntry.CubeFile)?.let { prefs.edit().putString("lutInput:${it.file.name}", v).apply() }
            applyView()
        }
        if (extras.containsKey("tonehi") || extras.containsKey("tonelo")) {
            setEdrCurve(extras.getInt("tonehi", edrHighlights), extras.getInt("tonelo", edrShadows))
        }
        if (extras.containsKey("edr")) setEdr(extras.getBoolean("edr"))
        if (extras.containsKey("evo")) setEvo(extras.getBoolean("evo"))
        if (extras.containsKey("evostrength")) setEvoStrength(extras.getInt("evostrength"))
        if (extras.containsKey("evoverbose")) renderer?.evoVerbose = extras.getBoolean("evoverbose")
        if (extras.containsKey("evostep")) renderer?.evoTestStep = extras.getFloat("evostep")
        if (extras.containsKey("camgone")) info.postDelayed({
            debugGoneUntilMs = SystemClock.elapsedRealtime() + extras.getInt("camgone")
            camera?.let { onCameraFailure(it, "camera error DEVICE (camgone test)") }
        }, 2500)
        if (extras.containsKey("explog")) renderer?.expLogFrames = extras.getInt("explog")
        if (extras.containsKey("explogstart")) expLogStart = extras.getInt("explogstart")
        if (extras.containsKey("evodim")) renderer?.evoDimWeight = extras.getFloat("evodim")
        if (extras.getBoolean("evodump")) info.postDelayed({ renderer?.evoDump = true }, 3000)
        if (extras.containsKey("lutsoften")) setLutSoften(extras.getBoolean("lutsoften"))
        if (extras.containsKey("zoom")) setZoom(extras.getFloat("zoom"))
        when (extras.getString("softenhint")) {
            "reset" -> prefs.edit().apply { prefs.all.keys.filter { it.startsWith("softenHint:") }.forEach { remove(it) } }.apply()
            "show" -> showSoftenHint()
        }
        when (extras.getString("edrhint")) {
            "reset" -> prefs.edit().remove("edrHintShown").apply()
            "show" -> showEdrHint()
        }
        if (extras.containsKey("mirror")) setMirrorFront(extras.getBoolean("mirror"))
        if (extras.containsKey("wbwarm") || extras.containsKey("wbtint")) {
            setWbShift(extras.getInt("wbwarm", wbWarmth), extras.getInt("wbtint", wbTint))
        }
        if (extras.containsKey("strength") || extras.containsKey("sat") || extras.containsKey("vib")) {
            setLookAdjust(extras.getInt("strength", lutStrength), extras.getInt("sat", saturationPct), extras.getInt("vib", vibrancePct))
        }
        if (extras.containsKey("owntaps")) ownTaps = extras.getBoolean("owntaps")
        if (extras.containsKey("afverbose")) camera?.afVerbose = extras.getBoolean("afverbose")
        extras.getString("tap")?.split(",")?.map { it.toFloat() }?.let { (u, v) -> focusAt(u, v, lock = extras.getBoolean("lock", false)) }
        if (extras.getBoolean("afreset", false)) resetFocusToAuto()
        if (extras.containsKey("fullpreview")) renderer?.previewFullRes = extras.getBoolean("fullpreview")
        if (extras.containsKey("glasstiming")) renderer?.glassTiming = extras.getBoolean("glasstiming")
        extras.getString("scene")?.let {
            com.authrec.gl.Renderer.scenePath = when {
                it == "off" -> null
                it.startsWith("/") -> it
                else -> java.io.File(getExternalFilesDir(null), it).path
            }
            if (extras.getBoolean("stage", false) || stage != null) com.authrec.gl.Renderer.scenePath?.let { path -> enterStage(path) }
        }
        if (extras.containsKey("glassgrid")) com.authrec.gl.GlassBackdrop.grid = extras.getInt("glassgrid")
        if (extras.containsKey("glassbend")) com.authrec.gl.GlassBackdrop.bendStyle = extras.getInt("glassbend")
        extras.getString("glass")?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }?.takeIf { it.size == 5 }?.let {
            com.authrec.gl.GlassBackdrop.glass = it.toFloatArray()
        }
        if (extras.containsKey("glassrim") || extras.containsKey("glasslit")) {
            com.authrec.gl.GlassBackdrop.rimStyle = extras.getInt("glassrim", com.authrec.gl.GlassBackdrop.rimStyle)
            com.authrec.gl.GlassBackdrop.litStyle = extras.getInt("glasslit", com.authrec.gl.GlassBackdrop.litStyle)
            fun redraw(v: android.view.View) {
                v.invalidate()
                (v as? android.view.ViewGroup)?.let { for (i in 0 until it.childCount) redraw(it.getChildAt(i)) }
            }
            redraw(window.decorView)
        }
        if (extras.containsKey("pipetiming")) renderer?.pipeTiming = extras.getBoolean("pipetiming")
        if (extras.containsKey("pipefinish")) renderer?.pipeFinish = extras.getBoolean("pipefinish")
        if (extras.containsKey("quads")) renderer?.quadsOn = extras.getBoolean("quads")
        if (extras.containsKey("pulsems")) com.authrec.ui.Pulse.stepMs = extras.getInt("pulsems").toLong()
        if (extras.containsKey("quadsidle")) renderer?.quadsIdle = extras.getBoolean("quadsidle")
        if (extras.containsKey("quadsnr")) renderer?.quadsNr = extras.getBoolean("quadsnr")
        if (extras.containsKey("quadshalf")) renderer?.quadsHalf = extras.getBoolean("quadshalf")
        if (extras.containsKey("quads2k")) renderer?.quads2k = extras.getBoolean("quads2k")
        if (extras.containsKey("quadcheck")) renderer?.quadCheck = extras.getBoolean("quadcheck")
        if (extras.containsKey("rawcopy")) renderer?.rawCopy = extras.getBoolean("rawcopy")
        if (extras.containsKey("knock")) renderer?.knock = extras.getInt("knock")
        if (extras.containsKey("knockcycle")) renderer?.knockCycle = extras.getBoolean("knockcycle")
        extras.getString("knockorder")?.let { v -> renderer?.knockOrder = v.split(',').mapNotNull { it.trim().toIntOrNull() }.toIntArray() }
        if (extras.containsKey("nrdebug")) renderer?.nrDebug = extras.getBoolean("nrdebug")
        if (extras.containsKey("nightiso")) renderer?.nightKneeIso = extras.getInt("nightiso").toFloat()
        if (extras.containsKey("bakedview")) renderer?.bakeViewLut = extras.getBoolean("bakedview")
        extras.getString("recdebug")?.let {
            Recorder.debugSplitFrames = it == "split"
            Recorder.debugDropFirstKey = it == "dropkey"
            Recorder.debugBars = it == "bars"
        }
        if (extras.containsKey("sharecolour")) shareColour = extras.getBoolean("sharecolour").also { renderer?.shareColour = it }
        extras.getString("encopts")?.let { Recorder.debugOptions = if (it == "off") "" else it }
        if (extras.containsKey("encpace")) Recorder.debugPace = extras.getInt("encpace")
        if (extras.containsKey("scaledshort")) renderer?.scaledShort = extras.getBoolean("scaledshort")
        if (extras.containsKey("enccrawl")) Recorder.debugCrawl = extras.getInt("enccrawl")
        extras.getString("encbox")?.let { v ->
            prefs.edit().remove(encoderBoxKey()).apply { v.toFloatOrNull()?.let { putFloat(encoderBoxFromKey(), it) } ?: remove(encoderBoxFromKey()) }.apply()
        }
        if (extras.containsKey("encbuffers")) Recorder.buffersAhead = extras.getBoolean("encbuffers")
        // Debug: pretend the battery is this hot (until the next real reading), e.g. fakeheat=47.5.
        if (extras.containsKey("fakeheat")) {
            info.postDelayed({ onHeat(extras.getFloat("fakeheat"), thermalStatus) }, extras.getInt("fakeheatdelay", 500).toLong())
        }
        extras.getString("fakelenses")?.let { v -> com.authrec.ui.fakeLensLabels = if (v == "off") null else v.split(",").map { it.trim() } }
        savePrefs()
        updateUi()
        extras.getString("aspect")?.let { v -> FrameAspect.entries.firstOrNull { it.label == v || it.name == v }?.let { setAspect(it) } }
        extras.getString("viewfinder")?.let { setViewFill(it == "fill") }
        extras.getString("ui")?.let { setClassicUi(it == "classic") }
        if (extras.containsKey("recscale")) debugRecScale = extras.getInt("recscale")
        if (extras.containsKey("recsize")) debugRecSize = extras.getString("recsize")?.split("x")?.mapNotNull { it.toIntOrNull() }
            ?.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }?.let { it[0] to it[1] }
        if (extras.containsKey("slowframe")) Renderer.debugSlowFrameMs = extras.getInt("slowframe")
        if (extras.containsKey("recshake")) Renderer.debugShakePx = extras.getInt("recshake")
        if (extras.containsKey("photoframes")) debugPhotoFrames = extras.getInt("photoframes")
        if (extras.containsKey("photomerge")) Renderer.debugPhotoMerge = extras.getBoolean("photomerge")
        if (extras.containsKey("photoalign")) Renderer.debugPhotoAlign = extras.getBoolean("photoalign")
        if (extras.containsKey("photoshake")) Renderer.debugPhotoShake = extras.getInt("photoshake")
        if (extras.containsKey("photoedge")) Renderer.debugPhotoEdge = extras.getBoolean("photoedge")
        if (extras.containsKey("haptics")) setHaptics(extras.getBoolean("haptics"))
        if (extras.containsKey("zoomlens")) setZoomLens(extras.getBoolean("zoomlens"))
        extras.getString("infolevel")?.let { v -> InfoLevel.entries.find { it.name.equals(v, ignoreCase = true) }?.let { setInfoLevel(it) } }
        if (extras.containsKey("photonr")) setPhotoNr(extras.getInt("photonr"))
        if (extras.containsKey("photonrold")) Renderer.debugPhotoNrOld = extras.getBoolean("photonrold")
        if (extras.containsKey("photocolour")) Renderer.debugPhotoColour = extras.getBoolean("photocolour")
        if (extras.containsKey("photodemosaic")) Renderer.debugPhotoDemosaic = extras.getBoolean("photodemosaic")
        if (extras.containsKey("texture") || extras.containsKey("clarity") || extras.containsKey("dehaze")) {
            setPhotoFinish(extras.getInt("texture", photoTexture), extras.getInt("clarity", photoClarity), extras.getInt("dehaze", photoDehaze))
        }
        if (extras.containsKey("turn")) info.postDelayed({
            // As if the phone were held that way: quarter turns clockwise from landscape; -1 = the sensor again.
            val turn = extras.getInt("turn")
            debugPose = turn >= 0
            if (debugPose) {
                heldDegrees = (270 + turn) % 360
                applyPose()
            }
        }, 600)
        extras.getString("editframe")?.let { name ->
            debugEditFrame = if (name == "off") null else File(name).takeIf { it.isAbsolute } ?: File(getExternalFilesDir(null), name)
        }
        extras.getString("editor")?.let { debugEditorStyle = it.takeIf { s -> s != "off" } }
        if (extras.containsKey("layerturn")) info.postDelayed({ ui.setTurn(extras.getInt("layerturn")) }, 600)
        extras.getString("presetsave")?.let { saveProfile(it.trim()) }
        extras.getString("preset")?.let { name -> profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { applyProfile(it) } ?: note("No profile \"$name\"") }
        extras.getString("presetshare")?.let { name -> profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { shareProfile(it) } }
        extras.getString("presetimport")?.let { importFile(Uri.parse(it)) }
        extras.getString("presetdelete")?.let { name -> profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { deleteProfile(it) } }
        extras.getString("open")?.let { name ->
            info.postDelayed({
                when (name) {
                    "recordings", "gallery" -> openGallery()
                    "pictures" -> openGallery(pictures = true)
                    else -> ui.openForTest(name)
                }
            }, 1200)
        }
        when (extras.getString("cmd")) {
            // Give the camera a moment to start when launched and told to record in one go.
            "rec" -> info.postDelayed({ if (recorder == null) startRecording() }, 1500)
            // Photo mode's shutter (switches to Photo mode first); after 2.5 s, so AE and the auto gain have settled.
            "photo" -> {
                if (!photo) setPhoto(true)
                info.postDelayed({ takePhoto() }, 2500)
            }
            "stop" -> stopRecording()
            "pause" -> togglePause()
            "snap" -> takeSnap()
            "edit" -> info.postDelayed({ openLookEditor() }, 1500)
            "create" -> info.postDelayed({ createLook() }, 1500)
            "makelook" -> info.postDelayed({ openLookMaker() }, 1500)
            "dumpcams" -> Thread { dumpCameras() }.start()
            // Exercises the failure handling: the camera closes as if the HAL had reported an error
            // (after the resume that follows this intent), and the next `count` opens fail too.
            "failcam" -> info.postDelayed({
                RawCamera.debugFailOpens = extras.getInt("count", 0)
                camera?.simulateFailure()
            }, 2000)
            "rescan" -> rescanLenses()
            "refshot" -> info.postDelayed({
                camera?.referenceCapture(File(getExternalFilesDir(null), "ref")) { msg ->
                    Log.i(TAG, msg)
                    runOnUiThread { lastResult = msg }
                }
            }, 1500)
        }
    }

    /** Debug: logs what every camera id (listed or hidden) reports about focus, ISO and routing. */
    private fun dumpCameras() {
        Diagnostics.cameraReport(this).lines().forEach { Log.i(TAG, it) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQ_PERMISSIONS) return
        permissions.zip(grantResults.toList()).forEach { (perm, result) ->
            val granted = result == PackageManager.PERMISSION_GRANTED
            when (perm) {
                Manifest.permission.CAMERA -> if (granted) findLensesThenStart() else info.text = "Camera permission is required."
                Manifest.permission.RECORD_AUDIO -> audioOn = granted
            }
        }
        updateUi()
    }

    companion object {
        /** Renderer.photoNrStrength for [photoNr]'s off, low, normal, high. */
        private val PHOTO_NR_STRENGTHS = floatArrayOf(0f, 0.5f, 1f, 2f)
        private const val TAG = "AuthRec"
        private const val REQ_PERMISSIONS = 1
        private const val REQ_PICK_LUT = 2
        private const val REQ_EDIT_LOOK = 3
        private const val REQ_MAKE_LOOK = 4
        /** Fallback RAW log-average for AE: Priority if no measurement exists yet. */
        private const val DEFAULT_PRIORITY_TARGET = 0.025
        /** How many EV off gl/AutoExposure's line this phone's own exposure lies on average, and how many can be at most. */
        private const val MOST_HABIT = 0.7f
        /** Of a lens by itself, every how many frames the middle is looked at for its autofocus ([focusTick]). */
        private const val LOOK_EVERY = 6
        private val HABIT_KEY = "exposureHabit_${Build.MODEL}"
        val BITRATES_2K = listOf(25, 50, 75, 100)
        val BITRATES_4K = listOf(50, 100, 150)
        /** Largest change of Priority's exposure per update (0.3 EV). */
        private val PRIORITY_STEP_UP = Math.pow(2.0, 0.3)
        private val PRIORITY_STEP_DOWN = Math.pow(2.0, -0.3)
        /** Retries of a failing lens before falling back to the main lens. */
        private const val MAX_CAMERA_RETRIES = 6
        /** Battery temperatures (°C): show it, warn, stop recording (PowerKeeper kills at ~48). */
        private const val WARM_C = 43f
        private const val HOT_WARN_C = 45f
        private const val HOT_STOP_C = 47f
        /** eDR's default curve: highlights well down, shadows up a little. */
        const val EDR_HIGHLIGHTS = -75
        const val EDR_SHADOWS = 30
        /** Share of the view blown out (but held by the RAW) that makes Simple suggest eDR. */
        private const val EDR_HINT_CLIP = 0.04f
        /** Digital zoom's limit on one lens. */
        internal const val MAX_ZOOM = 6f
        /** What nearly every phone's video encoder takes. */
        private val ENCODER_BOX = 4096 to 2160
        /** An encoder that fails below this battery temperature isn't just too warm ([limitEncoder]). */
        private const val ENCODER_COOL_C = 36f
        private const val ENCODER_ROOM_C = 4f
        /** Frames missing from a clip before anything is suggested ([maybeSuggestLess]); from this battery temperature on, nothing is. */
        private const val GAPS_WORTH_IT = 5
        private const val TOO_WARM_TO_JUDGE_C = 41.5f
        /** Share of the view in a look's hard steps from which softening is offered. */
        private const val SOFTEN_HINT_SHARE = 0.03f
        /** ± range of the EV slider. */
        const val EV_RANGE = 8f
        /** Half-size of a tapped contrast-AF region (0..1 of the image; the measure weights its centre). */
        private const val TAP_AF_HALF = 0.06f
        /** Effective ISO from which the exposure slider's value turns amber. */
        private const val NOISY_ISO = 3200
        /** Photo mode: frames in a burst (~0.3–0.5 s), and how long a photo may take before it's given up. */
        private const val PHOTO_FRAMES = 8
        private const val PHOTO_BURST_NS = 2e9
        private const val PHOTO_TIMEOUT_MS = 10_000L
        /** Photos waiting to be saved before the shutter waits too (~50 MB of picture each). */
        private const val MAX_PHOTOS_SAVING = 3
        /** The shutter's two taps, this far apart. */
        private const val SHUTTER_GAP_MS = 22L
        /** Pre-roll before a clip starts (see [warmingUp]): 4K, and 2K superpixel. */
        private const val PRE_ROLL_MS = 1000L
        private const val PRE_ROLL_2K_MS = 500L
        /** How long it waits for the first frame. (The watchdog gives up a camera that sends none before that, after 6 to 10 s.) */
        private const val NO_FRAMES_MS = 12_000L
        private const val LUT_INPUT_MENU = 9_000
        private const val LUT_INPUT_BASE = 9_001
        private const val RESCAN_ITEM = 10_000
        private const val RECHECK_ITEM = 10_004
        private const val DIAGNOSTICS_ITEM = 10_001
        private const val BENCH_ITEM = 10_002
        private const val STYLE_ITEM = 10_003
        private const val IMPORT_ITEM = 10_004
        private const val PROFILE_GROUP = 7
        private const val PROFILE_EDIT_GROUP = 8
        private const val PROFILE_HEADER = 11_000
        private const val PROFILE_SAVE = 11_001
        private const val PROFILE_EDIT_MENU = 11_002
        private const val PROFILE_BASE = 12_000
        private const val PROFILE_EDIT_BASE = 13_000
        private const val PROFILE_SHARE_MENU = 11_003
        private const val PROFILE_IMPORT = 11_004
        private const val PROFILE_SHARE_BASE = 14_000
        private const val VIEW_DELETE_MENU = 11_005
        private const val VIEW_DELETE_BASE = 15_000
        private const val MAKE_LOOK_ITEM = 11_006
        private const val CREATE_LOOK_ITEM = 11_007
        private const val SHELF_MENU = 11_010
        private const val SHELF_BASE = 16_000
    }
}
