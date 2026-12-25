package com.authrec.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.authrec.EventLog
import com.authrec.color.ColorCalibration
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Static facts about the RAW stream the pipeline needs to interpret frames. */
data class SensorInfo(
    val cameraId: String,
    val size: Size,
    /** Where red sits in the 2×2 CFA block, as (x, y). */
    val redOffset: Pair<Int, Int>,
    val sensorOrientation: Int,
    val front: Boolean,
    /** True if frame timestamps use the boot-time clock (elapsedRealtimeNanos), else CLOCK_MONOTONIC. */
    val timestampsAreBoottime: Boolean,
    /** Exposure compensation range in steps of [evStep] EV. */
    val evRange: Range<Int>,
    val evStep: Float,
    val isoRange: Range<Int>,
    val exposureRangeNs: Range<Long>,
    /** Sensor area that metering regions are expressed in. */
    val activeArray: Rect,
    /** Closest focus in diopters (1/m); 0 means fixed focus. */
    val minFocusDiopters: Float,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
)

/**
 * CONTINUOUS: the ISP's own continuous AF (it ignores AF regions on Xiaomi). TAP: the ISP's
 * one-shot AF at [CaptureSettings.focusPoint], held until triggered again (the activity
 * re-triggers it to follow a tapped spot). SOFTWARE: our own contrast-detect AF drives the lens
 * like MANUAL (for lenses whose ISP AF doesn't run for third-party apps, e.g. Xiaomi's hidden
 * telephoto, or ignores spots and triggers, e.g. zoom routes).
 */
enum class AfMode { CONTINUOUS, TAP, MANUAL, SOFTWARE }

/**
 * AUTO / LOCKED: the ISP's auto exposure. MANUAL: user ISO and shutter. PRIORITY: our own loop
 * that keeps shutter and ISO inside user limits; it drives [CaptureSettings.iso] /
 * [CaptureSettings.exposureNs] like MANUAL does.
 */
enum class AeMode { AUTO, LOCKED, MANUAL, PRIORITY }

/** Everything the repeating capture request is built from. */
data class CaptureSettings(
    val fps: Int = 30,
    val ae: AeMode = AeMode.AUTO,
    /** AUTO and LOCKED, but it's the app that sets [iso] and [exposureNs] (gl/AutoExposure). */
    val byApp: Boolean = false,
    /** Exposure compensation in [SensorInfo.evStep] units (AUTO and LOCKED). */
    val evSteps: Int = 0,
    /** Manual mode only. */
    val iso: Int = 400,
    val exposureNs: Long = 1_000_000_000L / 60,
    val awbLock: Boolean = false,
    val af: AfMode = AfMode.CONTINUOUS,
    /** Tapped spot in the image (0..1 on both axes) that AF and AE are weighted to; null = whole scene. */
    val focusPoint: PointF? = null,
    /** On a lens opened by itself ([RawCamera.focusMiddle]): continuous autofocus looks at more than the middle ([FocusArea]). */
    val focusWide: Boolean = false,
    /** MANUAL only: 0 = infinity, [SensorInfo.minFocusDiopters] = closest. */
    val focusDiopters: Float = 0f,
    /** Photo mode: MANUAL's shutter may stay open past a frame (to [RawCamera.PHOTO_LONGEST_NS]); the frame lasts as long. */
    val longExposure: Boolean = false,
    /** The flash unit lit steadily (a video light), where the lens has one ([RawCamera.hasTorch]). */
    val torch: Boolean = false,
)

/** Per-frame metadata from the ISP's 3A, applied by our own pipeline instead of the ISP. */
class FrameMeta(
    /** White balance gains in colour order R, G_even, G_odd, B. */
    val wbGains: FloatArray,
    /** Row-major 3×3: white-balanced camera RGB → linear sRGB/Rec.709. */
    val ccm: DoubleArray,
    /** Black level per 2×2 position, row-major ((0,0), (1,0), (0,1), (1,1)). */
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    /** Lens shading gains, 4 per cell (R, G_even, G_odd, B), row-major; null if not reported. */
    val shading: FloatArray?,
    val shadingCols: Int,
    val shadingRows: Int,
    val iso: Int,
    val exposureNs: Long,
    /** Where the lens is focused, in diopters (0 = infinity). */
    val focusDiopters: Float,
    /** CaptureResult.CONTROL_AF_STATE (0 = inactive). */
    val afState: Int,
    /** The lens reports it's still travelling to the requested focus position. */
    val lensMoving: Boolean,
    /**
     * Sensor noise for normalised RAW values x: variance = noise[0]·x + noise[1] (the greens'
     * SENSOR_NOISE_PROFILE), or null if the lens doesn't report it. Drives colour NR's motion test.
     */
    val noise: FloatArray? = null,
    /** The lens's own SENSOR_TIMESTAMP for the capture. */
    val timestamp: Long = 0L,
    /** The f-number (0: not reported). A few phones' main lenses have more than one, and use them to expose. */
    val aperture: Float = 0f,
    /**
     * The same capture's SENSOR_TIMESTAMP in the combined camera's result, for a lens reached through one:
     * the time of the sensor it calls active, and what its images are stamped with, ours too. The two are
     * the same as long as our lens is the active one. The Xiaomi 15 Ultra's 4.1x never is (the 3x is), so
     * by its own time not one frame found its result (0 of 90, 2026-12-22); its 3x now and then isn't.
     */
    val combinedTimestamp: Long = 0L,
) {
    /** Whether this belongs to the RAW image with [imageTimestamp]. */
    fun isOf(imageTimestamp: Long) = imageTimestamp != 0L && (imageTimestamp == timestamp || imageTimestamp == combinedTimestamp)
}

/**
 * Opens the main back camera's 16-bit RAW stream with the ISP's auto exposure / white balance
 * still running, so we get its 3A decisions as metadata while doing all image processing ourselves.
 *
 * Everything that touches the device or session runs on [handler]'s thread, including close and
 * release, so a lens switch can't pull the session out from under a request being built.
 */
class RawCamera(
    private val context: Context,
    private val handler: Handler,
    /** Which lens to stream; null = first back camera with RAW. */
    private val lens: Lens?,
    /**
     * Session layout, most complete first. The activity steps down when a lens fails before its
     * first frame (some HALs reject or fall over on a combination others take):
     * 0 = RAW + small metering stream, video template; 1 = RAW + 640 px metering stream, preview
     * template; 2 = RAW only (no ISP brightness for the auto gain, and lenses whose 3A needs
     * processed output report placeholder exposure; never used on zoom routes, which need it).
     */
    val variant: Int = 0,
    /** This lens takes over a running clip (see [RawMark]). */
    inClip: Boolean = false,
    /** Called on the camera thread when the camera fails or disconnects; the device is closed by then. */
    private val onFailure: (String) -> Unit,
) {
    val info: SensorInfo
    val reader: ImageReader
    private val metering: ImageReader?

    private val rawMark: RawMark

    /** The session failed before its first frame. True if its RAW stream had the GPU's mark: the next try goes without. */
    fun markFailed() = rawMark.fails()

    /** Most conservative [variant] this lens can use. */
    val lastVariant get() = if (zoomRouted || lens?.logicalStream == true) 1 else 2

    /** Capture results in the current session, and when the current open was requested (elapsedRealtime). */
    @Volatile var resultsSeen = 0
        private set
    private var activeLens: String? = null
    private var activeLensChanges = 0
    /**
     * On a zoom route: its results have named another lens as the active one for long, and never
     * this one, while this one's RAW came, so the combined camera runs both (see [LensRoutes]).
     * Camera thread, once a session.
     */
    @Volatile var onTwoSensors: ((active: String) -> Unit)? = null
    /** How many results in a row have named another lens; -1: one of this session has named ours. */
    private var otherActive = 0
    @Volatile var openRequestedMs = 0L
        private set
    /** A [referenceCapture] has the session: no preview frames until it's done. */
    @Volatile var referenceCapturing = false
        private set

    @Volatile var latestMeta: FrameMeta? = null
        private set
    /** The last few frames' metadata, so a RAW image can be paired with its own (see [metaFor]). */
    private val recentMeta = ArrayDeque<FrameMeta>()

    /**
     * The metadata of the capture with [timestamp] (the RAW image's), else the latest. The latest
     * can be a frame off, which didn't matter until exposure changes were evened out per frame.
     */
    fun metaFor(timestamp: Long): FrameMeta? {
        val exact = synchronized(recentMeta) {
            recentMeta.lastOrNull { it.isOf(timestamp) }.also {
                if (it != null) orphans.clear()
                else if (orphans.lastOrNull() != timestamp) {
                    orphans.addLast(timestamp)
                    if (orphans.size == ORPHANS_TO_TELL) EventLog.log("${lens?.key ?: info.cameraId}: no frame finds its own capture result " +
                        "(the nearest is ${"%.2f".format(nearestMs(timestamp))} ms off): they're no longer waited for")
                    while (orphans.size > ORPHANS_TO_TELL) orphans.removeFirst()
                }
            }
        }
        if (metaLookups < 90) {
            metaLookups++
            if (exact != null) metaMatched++
            if (exact != null && exact.timestamp != timestamp) metaByCombined++
            if (metaLookups == 90) rawMark.works()
            if (metaLookups == 90) EventLog.log("${lens?.key ?: info.cameraId}: $metaMatched of 90 frames matched their metadata by timestamp" +
                if (metaByCombined > 0) ", $metaByCombined of them by the combined camera's" else "")
        }
        return exact ?: latestMeta
    }
    private var metaLookups = 0
    private var metaMatched = 0
    private var metaByCombined = 0

    /**
     * The latest frames whose capture result hadn't come when they were developed and hasn't since, with
     * [recentMeta]'s lock. [ORPHANS_TO_TELL] in a row and there's no telling results and images of this
     * camera together: waiting for them ([metaArrived]) would only hold the picture up. The viewfinder,
     * which then goes on with the newest frame, showed one in three. A result that's merely late ends it.
     */
    private val orphans = ArrayDeque<Long>()

    /** How far the RAW image with [timestamp] is from the capture result nearest to it, for the event log. */
    private fun nearestMs(timestamp: Long) = recentMeta.flatMap { listOf(it.timestamp, it.combinedTimestamp) }
        .filter { it != 0L }.minOfOrNull { abs(it - timestamp) / 1e6 } ?: Double.NaN

    /** The last few capture results (the lens's own on physical routes), with [recentMeta]'s lock. */
    private val recentResults = ArrayDeque<CaptureResult>()
    /** A photo's first frame: its result is kept past [recentResults]' few (see [keepResult]). */
    private var keptTimestamp = 0L
    private var keptResult: CaptureResult? = null

    /**
     * Keeps the capture result of the RAW image with [timestamp] (now, or when it arrives) for
     * [dngSource]: a photo's burst outlasts the few results held otherwise.
     */
    fun keepResult(timestamp: Long) = synchronized(recentMeta) {
        keptTimestamp = timestamp
        keptResult = resultOf(timestamp)
    }

    /**
     * What DngCreator needs for the RAW image with [timestamp]: this lens's characteristics and
     * its capture result (null if that result is gone or never came).
     */
    fun dngSource(timestamp: Long): Pair<CameraCharacteristics, CaptureResult>? = synchronized(recentMeta) {
        keptResult?.takeIf { keptTimestamp == timestamp }
            ?: resultOf(timestamp)
    }?.let { characteristics to it }

    /** The capture result of the RAW image with [timestamp]: [recentResults] and [recentMeta] go in step. */
    private fun resultOf(timestamp: Long): CaptureResult? =
        recentResults.getOrNull(recentMeta.indexOfLast { it.isOf(timestamp) })

    /** Whether the capture result for the RAW image with [timestamp] has arrived yet, or isn't worth waiting for ([orphans]). */
    fun metaArrived(timestamp: Long): Boolean = synchronized(recentMeta) {
        orphans.size >= ORPHANS_TO_TELL || recentMeta.any { it.isOf(timestamp) }
    }

    /** Runs on the camera thread after each capture result is stored (a held frame may now be ready). */
    @Volatile var onResult: (() -> Unit)? = null

    /**
     * Log-average linear brightness of the ISP's own rendering of the scene (from the small
     * processed stream), or NaN until the first frame. The renderer matches our brightness to it.
     */
    @Volatile var ispLinearLogAverage: Float = Float.NaN
        private set

    private val characteristics: CameraCharacteristics
    private val staticBlack: FloatArray
    private val staticWhite: Float
    // Camera thread only.
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    /** An open is in flight or done; makes repeated open() calls harmless. */
    private var opened = false
    /**
     * A session with this layout was asked for: failures before that (an open refused while the
     * camera service restarts) say nothing about the layout (see CameraActivity.onCameraFailure).
     */
    @Volatile var layoutTried = false
        private set
    /** Bumped by every open and close: callbacks from an older open are ignored. */
    private var generation = 0
    private var capturesFailed = 0

    init {
        val cm = context.getSystemService(CameraManager::class.java)
        val (id, chars) = if (lens != null) {
            lens.openId to cm.getCameraCharacteristics(lens.sensorId)
        } else {
            cm.cameraIdList.asSequence()
                .map { it to cm.getCameraCharacteristics(it) }
                .firstOrNull { (_, c) ->
                    c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK &&
                        c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
                // Shown as "Camera unavailable: …". Some makers keep RAW for their own camera app
                // (Samsung's A-series: every camera LIMITED, no RAW capability), which no app can change.
                } ?: error("this phone doesn't give apps RAW from any back camera (AuthRec needs it)")
        }

        characteristics = chars
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // RAW_SENSOR keeps the sensor's full bit depth (14-bit on the Xiaomi 14 main camera).
        val size = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.minByOrNull { abs(it.width - OPEN_GATE_W) + abs(it.height - OPEN_GATE_H) }
            ?: error("Camera $id has no RAW_SENSOR stream")

        val redOffset = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1 to 0
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 0 to 1
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 1 to 1
            else -> 0 to 0
        }
        info = SensorInfo(
            cameraId = id,
            size = size,
            redOffset = redOffset,
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT,
            timestampsAreBoottime = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0),
            evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 1f,
            isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200),
            exposureRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L),
            activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, size.width, size.height),
            minFocusDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
            maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
        )

        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        staticBlack = FloatArray(4) { i -> pattern?.getOffsetForIndex(i % 2, i / 2)?.toFloat() ?: 0f }
        staticWhite = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

        // 6, not 4: at 4K a GL frame now and then takes 80–150 ms (the encoder's buffers being
        // allocated at a clip's start, the odd slow frame later), and with 4 buffers, one of them
        // held back for its capture result, the camera ran out and failed captures in bursts;
        // the 0.6x once stopped delivering altogether after one (2026-10-19). 10, not 6: a
        // recording lets up to 8 frames wait (Renderer.MAX_PENDING_RECORDING) before it skips
        // any, and they must come out of the reader's share, not the camera's. 12: beside those and
        // one coming in, up to 3 the GPU is still reading (RawBuffers). Buffers are only
        // allocated when a backlog needs them (25 MB each at 4K).
        rawMark = RawMark(context, lens?.key ?: id, wanted = variant == 0, inClip = inClip)
        reader = try {
            ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 12, rawMark.usage)
        } catch (e: RuntimeException) { // Android promises only the CPU's use for RAW
            if (!rawMark.used) throw e
            rawMark.fails()
            rawMark.used = false
            ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 12)
        }

        // A small processed stream nobody looks at: on some lenses (Xiaomi's front and hidden
        // telephoto) the ISP only runs auto exposure / white balance while it has processed
        // output to produce, and with RAW alone it reports placeholder values.
        val aspect = size.width.toFloat() / size.height
        val minWidth = if (variant == 0) 320 else 640
        metering = if (variant.coerceAtMost(lastVariant) >= 2) null else {
            val yuvSize = map.getOutputSizes(ImageFormat.YUV_420_888)
                .filter { it.width >= minWidth && abs(it.width.toFloat() / it.height - aspect) < 0.02f }
                .minByOrNull { it.width * it.height } ?: Size(640, 480)
            ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    r.acquireLatestImage()?.use { ispLinearLogAverage = yLogAverage(it) }
                }, handler)
            }
        }
    }

    @SuppressLint("MissingPermission") // CameraActivity checks CAMERA before opening
    fun open(settings: CaptureSettings) {
        this.settings = settings
        // Set here too, so the watchdog never compares against an older open while this one queues.
        openRequestedMs = SystemClock.elapsedRealtime()
        resultsSeen = 0
        handler.post { if (!opened && !gone) openNow() }
    }

    private val name get() = "lens ${lens?.key ?: info.cameraId}${lens?.zoomRatio?.takeIf { it != 1f }?.let { " @%.2fx".format(it) } ?: ""}"

    private fun sinceOpenMs() = SystemClock.elapsedRealtime() - openRequestedMs

    @SuppressLint("MissingPermission")
    private fun openNow() {
        val gen = ++generation
        opened = true
        layoutTried = false
        resultsSeen = 0
        metaLookups = 0
        metaMatched = 0
        metaByCombined = 0
        synchronized(recentMeta) { orphans.clear() }
        otherActive = 0
        aeSettled = false
        referenceCapturing = false // one cut short by a close never finished
        capturesFailed = 0
        openRequestedMs = SystemClock.elapsedRealtime()
        EventLog.log("Opening $name, session layout $variant")
        try {
            context.getSystemService(CameraManager::class.java).openCamera(info.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (gen != generation) { d.close(); return }
                    device = d
                    EventLog.log("Camera ${info.cameraId} opened after ${sinceOpenMs()} ms")
                    if (debugFailOpens > 0) {
                        debugFailOpens--
                        fail("simulated failure before the first frame")
                        return
                    }
                    createSession(d)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (gen == generation) fail("camera disconnected (another app took it, or the camera service restarted)")
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (gen == generation) fail("camera error ${errorName(error)}")
                }
            }, handler)
        } catch (e: Exception) {
            fail("can't open camera ${info.cameraId}: ${e.message}", e)
        }
    }

    /** Closes everything and tells the activity, which decides whether to retry. Camera thread. */
    private fun fail(reason: String, e: Throwable? = null) {
        EventLog.log("$name failed ${sinceOpenMs()} ms after opening ($resultsSeen results, layout $variant): $reason", e)
        closeNow()
        onFailure(reason)
    }

    private fun errorName(code: Int) = when (code) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "IN_USE"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "DISABLED"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "DEVICE"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "SERVICE"
        else -> "$code"
    }

    private fun createSession(d: CameraDevice) {
        val gen = generation
        layoutTried = true
        // With zoom routing, the metering stream stays on the logical camera: that's where its
        // 3A (and the active lens's native AF) runs, and HALs want a logical stream anyway.
        val outputs = listOfNotNull(
            output(reader.surface),
            metering?.let { if (zoomRouted || lens?.logicalStream == true) OutputConfiguration(it.surface) else output(it.surface) },
        )
        val layout = "RAW ${info.size.width}x${info.size.height}${lens?.physicalId?.let { " (physical $it)" } ?: ""}${if (rawMark.used) " (also the GPU's)" else ""}" +
            (metering?.let { " + YUV ${it.width}x${it.height}" } ?: " only")
        // Some lens routes are rejected by the HAL with an exception rather than onConfigureFailed.
        try {
            d.createCaptureSession(SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (gen != generation) { s.close(); return }
                        session = s
                        EventLog.log("Session configured after ${sinceOpenMs()} ms: $layout")
                        applySettings(triggerAf = false)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (gen == generation) fail("session rejected: $layout")
                    }
                },
            ))
        } catch (e: Exception) {
            fail("session setup failed ($layout): ${e.message}", e)
        }
    }

    /** Applies [settings] to the running stream (or remembers them until the session is up). */
    fun update(settings: CaptureSettings) {
        this.settings = settings
        // One waiting is enough, it sends the latest: a drag on the focus bar asks faster than the camera service answers.
        if (updateWaiting.compareAndSet(false, true)) handler.post {
            updateWaiting.set(false)
            applySettings(triggerAf = false)
        }
    }
    private val updateWaiting = AtomicBoolean(false)

    /** Focuses once at [CaptureSettings.focusPoint] (TAP) and holds; call again to refocus there. */
    fun tapToFocus(settings: CaptureSettings) {
        this.settings = settings
        handler.post { applySettings(triggerAf = true) }
    }

    private fun applySettings(triggerAf: Boolean) {
        val d = device ?: return
        val s = session ?: return
        val st = settings
        try {
            val builder = buildRequest(d, listOfNotNull(reader.surface, metering?.surface))
            s.setRepeatingRequest(builder.build(), captureCallback, handler)
            if (triggerAf && st.af == AfMode.TAP && info.minFocusDiopters > 0f && !zoomRouted) {
                // One-shot scan; AF_MODE_AUTO then holds focus until the next trigger.
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(builder.build(), captureCallback, handler)
            }
        } catch (e: Exception) {
            // A session that just closed or errored; its own callback reports the failure.
            Log.w(TAG, "$name: request not applied: ${e.message}")
        }
    }

    /** Log-average of the Y plane on a coarse grid, decoded to linear (sRGB-ish transfer). */
    private fun yLogAverage(img: android.media.Image): Float {
        val plane = img.planes[0]
        val buf = plane.buffer
        var sum = 0.0
        var n = 0
        for (gy in 1 until 24) for (gx in 1 until 32) {
            val x = img.width * gx / 32
            val y = img.height * gy / 24
            val v = (buf.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF) / 255.0
            val lin = Math.pow((v + 0.055) / 1.055, 2.4)
            sum += Math.log(lin + 1e-4)
            n++
        }
        return Math.exp(sum / n).toFloat()
    }

    /** Output targeting our lens (routed to the physical sub-camera when there is one). */
    private fun output(surface: Surface) = OutputConfiguration(surface).apply { lens?.physicalId?.let { setPhysicalCameraId(it) } }

    /** Repeating-request settings (exposure, focus, white balance) for [targets]. */
    private fun buildRequest(d: CameraDevice, targets: List<Surface>): CaptureRequest.Builder {
        val st = settings
        val frameNs = 1_000_000_000L / st.fps
        val region = st.focusPoint?.let { meteringRegion(it) }
        return d.createCaptureRequest(if (variant == 0) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
            targets.forEach { addTarget(it) }
            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_LOCK, st.awbLock)
            // Logical multi-cameras pick their active lens (and run that lens's native AF) from the zoom ratio.
            lens?.zoomRatio?.takeIf { it != 1f }?.let { set(CaptureRequest.CONTROL_ZOOM_RATIO, it) }
            when (if (st.byApp) AeMode.PRIORITY else st.ae) {
                AeMode.AUTO, AeMode.LOCKED -> {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(st.fps, st.fps))
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, st.evSteps.coerceIn(info.evRange.lower, info.evRange.upper))
                    set(CaptureRequest.CONTROL_AE_LOCK, st.ae == AeMode.LOCKED && aeSettled)
                }
                AeMode.MANUAL, AeMode.PRIORITY -> {
                    // Exposure can't be longer than the frame, unless Photo mode lets the frame last longer.
                    val longest = if (st.longExposure && st.ae == AeMode.MANUAL) {
                        maxOf(frameNs, minOf(info.exposureRangeNs.upper, PHOTO_LONGEST_NS))
                    } else frameNs
                    val exposure = st.exposureNs.coerceIn(info.exposureRangeNs.lower, longest)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(frameNs, exposure))
                    set(CaptureRequest.SENSOR_SENSITIVITY, st.iso.coerceIn(info.isoRange.lower, info.isoRange.upper))
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                }
            }
            when {
                // Fixed-focus lenses (ultrawide, front) only accept AF off.
                info.minFocusDiopters <= 0f -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                debugAfDead && !zoomRouted && (st.af == AfMode.CONTINUOUS || st.af == AfMode.TAP) -> {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                }
                // Continuous AF follows the tapped spot, if any; AUTO focuses there once and holds (a lock).
                st.af == AfMode.CONTINUOUS || st.af == AfMode.TAP -> {
                    set(CaptureRequest.CONTROL_AF_MODE,
                        if (st.af == AfMode.TAP) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    val area = region ?: if (focusMiddle) box(if (st.focusWide) WIDE else MIDDLE) else null
                    if (area != null && info.maxAfRegions > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(area))
                }
                else -> {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, st.focusDiopters.coerceIn(0f, info.minFocusDiopters))
                }
            }
            // The torch: on with AE on or off alike (never an AE flash mode), for as long as the stream runs.
            if (hasTorch) set(CaptureRequest.FLASH_MODE, if (st.torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            // Photo mode asks for optical stabilization; otherwise it's the template's (the HAL's) default.
            if (st.longExposure && hasOis) {
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
            // A tapped spot also weights auto exposure, unless exposure is ours (manual / priority).
            if (st.ae in listOf(AeMode.AUTO, AeMode.LOCKED) && region != null && info.maxAeRegions > 0) {
                set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
            }
        }
    }

    /**
     * The camera we open has a flash unit (on zoom routes the logical camera's, which is where the
     * request goes). Xiaomi 14: every back camera id reports one, the hidden ones too. No torch
     * brightness: the X14 reports one level inside a session (FLASH_TORCH_STRENGTH_MAX_LEVEL; its
     * 100 are the standalone flashlight's, refused while an app has a camera open).
     */
    val hasTorch: Boolean by lazy {
        runCatching {
            val chars = if (lens != null && lens.openId != lens.sensorId) {
                context.getSystemService(CameraManager::class.java).getCameraCharacteristics(lens.openId)
            } else characteristics
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }.getOrDefault(false)
    }

    /** The camera we open offers optical stabilization (X14: 1x, 2.6x and their routes; not 0.6x or front). */
    val hasOis: Boolean by lazy {
        runCatching {
            val chars = if (lens != null && lens.openId != lens.sensorId) {
                context.getSystemService(CameraManager::class.java).getCameraCharacteristics(lens.openId)
            } else characteristics
            chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        }.getOrDefault(false)
    }

    /** True when the lens is reached through a logical camera's zoom (its native 3A/AF runs there). */
    val zoomRouted get() = lens?.zoomRatio?.let { it != 1f } == true

    /** Active array of the camera we open; for zoom routes that's the logical camera's. */
    private val requestArray: Rect by lazy {
        if (zoomRouted) context.getSystemService(CameraManager::class.java).getCameraCharacteristics(lens!!.openId)
            .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: info.activeArray
        else info.activeArray
    }

    /**
     * ~10% of the frame around [p] (0..1 in our image), in the opened camera's active-array
     * coordinates. With CONTROL_ZOOM_RATIO those coordinates already describe the zoomed view
     * (the full array = what's on screen), so no extra zoom mapping is needed.
     */
    private fun meteringRegion(p: PointF): MeteringRectangle {
        val a = requestArray
        val half = a.width() / 20
        val cx = (a.left + p.x * a.width()).toInt()
        val cy = (a.top + p.y * a.height()).toInt()
        val x = (cx - half).coerceIn(a.left, a.right - 2 * half)
        val y = (cy - half).coerceIn(a.top, a.bottom - 2 * half)
        return MeteringRectangle(x, y, 2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    /**
     * For a lens opened by itself instead of through its combined camera: continuous autofocus is told
     * where to look, at [MIDDLE] or [WIDE]. Left to itself the X14's telephoto came to rest far out of
     * focus, and called it in focus, in 23 of 32 tries from four distances (a dim room, without and with
     * the torch); with a box of 30 to 70 % of the frame in none of 64 (2026-12-22). The whole frame is
     * worse again (2 of 16), and lets a busy background win over what's in the middle.
     */
    @Volatile var focusMiddle = false

    /** Left, top, right, bottom in 0..1 of our image. */
    private fun box(b: FloatArray): MeteringRectangle {
        val a = requestArray
        return MeteringRectangle(a.left + (b[0] * a.width()).toInt(), a.top + (b[1] * a.height()).toInt(),
            ((b[2] - b[0]) * a.width()).toInt(), ((b[3] - b[1]) * a.height()).toInt(), MeteringRectangle.METERING_WEIGHT_MAX)
    }

    @Volatile private var settings = CaptureSettings()
    /** Auto exposure has settled in this session: only then is it locked, if it's to be. Locked from the first request it has nothing to lock. */
    private var aeSettled = false

    /**
     * Debug/calibration: briefly swaps the session for RAW + JPEG, lets 3A settle, then captures
     * one frame of both at the same instant. Writes into [dir]: raw.bin (tightly packed 16-bit
     * Bayer), meta.json (everything needed to process it the way our pipeline does, plus the
     * sensor's calibration matrices) and isp.jpg (the phone's own processing of that frame).
     * The preview pauses for a few seconds, then the normal session comes back.
     */
    fun referenceCapture(dir: File, asYuv: Boolean = false, onDone: (String) -> Unit): Boolean = handler.post {
        val d = device ?: return@post onDone("camera not open")
        // No frames reach the preview meanwhile: the activity's watchdog must not take that for a
        // stalled lens (it reopened the camera under the capture, which then crashed).
        referenceCapturing = true
        dir.mkdirs()
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val aspect = info.size.width.toFloat() / info.size.height
        // (The Xiaomi 12's camera service loses a JPEG asked for along with RAW: then a smaller YUV picture, as compressed here.)
        val jpegSize = map.getOutputSizes(if (asYuv) ImageFormat.YUV_420_888 else ImageFormat.JPEG)
            .filter { abs(it.width.toFloat() / it.height - aspect) < 0.03f && (!asYuv || it.width <= 1600) }
            .maxBy { it.width * it.height }
        val raw = ImageReader.newInstance(info.size.width, info.size.height, ImageFormat.RAW_SENSOR, 3)
        val jpeg = ImageReader.newInstance(jpegSize.width, jpegSize.height, if (asYuv) ImageFormat.YUV_420_888 else ImageFormat.JPEG, 2)
        var capturing = false
        var pending = 2
        fun done(msg: String) {
            if (!referenceCapturing) return
            onDone(msg)
            raw.close()
            jpeg.close()
            runCatching {
                session?.close()
                session = null
                createSession(d)
            }
            // Counts as a fresh open for the watchdog: frames take a moment to come back.
            openRequestedMs = SystemClock.elapsedRealtime()
            referenceCapturing = false
        }
        raw.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (capturing && File(dir, "raw.bin").length() == 0L) {
                val plane = img.planes[0]
                val rowBytes = img.width * 2
                val row = ByteArray(rowBytes)
                File(dir, "raw.bin").outputStream().buffered().use { out ->
                    for (y in 0 until img.height) {
                        plane.buffer.position(y * plane.rowStride)
                        plane.buffer.get(row)
                        out.write(row)
                    }
                }
                if (--pending == 0) done("reference saved to $dir")
            }
            img.close()
        }, handler)
        jpeg.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            File(dir, "isp.jpg").outputStream().use { out ->
                if (asYuv) {
                    YuvImage(nv21(img), ImageFormat.NV21, img.width, img.height, null).compressToJpeg(Rect(0, 0, img.width, img.height), 98, out)
                } else {
                    val buf = img.planes[0].buffer
                    ByteArray(buf.remaining()).also { buf.get(it); out.write(it) }
                }
            }
            img.close()
            if (--pending == 0) done("reference saved to $dir")
        }, handler)

        File(dir, "raw.bin").delete()
        File(dir, "isp.jpg").delete()
        session?.close()
        session = null
        d.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(output(raw.surface), output(jpeg.surface)),
            { handler.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) = failSoft {
                    session = s
                    val preview = buildRequest(d, listOf(raw.surface))
                    s.setRepeatingRequest(preview.build(), captureCallback, handler)
                    // Let auto exposure / white balance settle in the new session, then stop the
                    // stream and let in-flight frames drain so the only RAW frame saved is the still.
                    handler.postDelayed({ failSoft { s.stopRepeating() } }, 2500)
                    handler.postDelayed({
                        failSoft {
                            val still = buildRequest(d, listOf(raw.surface, jpeg.surface)).apply {
                                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                            }
                            capturing = true
                            s.capture(still.build(), object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(cs: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                                    File(dir, "meta.json").writeText(referenceMeta(result, jpegSize).toString(2))
                                }

                                override fun onCaptureBufferLost(cs: CameraCaptureSession, request: CaptureRequest, target: Surface, frame: Long) {
                                    if (asYuv || target !== jpeg.surface) return done("the camera lost a picture")
                                    raw.close()
                                    jpeg.close()
                                    referenceCapture(dir, asYuv = true, onDone)
                                }
                            }, handler)
                        }
                    }, 3000)
                }

                /** The camera can be closed under the capture (activity paused): give up quietly. */
                private fun failSoft(block: () -> Unit) {
                    try {
                        block()
                    } catch (e: Exception) {
                        Log.w(TAG, "Reference capture interrupted", e)
                        done("reference capture interrupted: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = done("RAW+JPEG session rejected")
            },
        ))
    }

    /** A camera's YUV picture as [YuvImage] takes it: the brightness, then V and U in turns. */
    private fun nv21(img: Image): ByteArray {
        val w = img.width
        val h = img.height
        val out = ByteArray(w * h * 3 / 2)
        val (y, u, v) = img.planes
        for (row in 0 until h) for (x in 0 until w) out[row * w + x] = y.buffer.get(row * y.rowStride + x * y.pixelStride)
        for (row in 0 until h / 2) for (x in 0 until w / 2) {
            val at = w * h + row * w + x * 2
            out[at] = v.buffer.get(row * v.rowStride + x * v.pixelStride)
            out[at + 1] = u.buffer.get(row * u.rowStride + x * u.pixelStride)
        }
        return out
    }

    private fun referenceMeta(result: CaptureResult, jpegSize: Size): JSONObject {
        val m = toMeta(result)
        fun arr(f: FloatArray) = JSONArray().apply { f.forEach { put(it.toDouble()) } }
        fun mat(t: android.hardware.camera2.params.ColorSpaceTransform?) =
            t?.let { JSONArray().apply { for (i in 0 until 9) put(it.getElement(i % 3, i / 3).toDouble()) } }
        val c = characteristics
        return JSONObject().apply {
            put("width", info.size.width)
            put("height", info.size.height)
            put("redOffset", JSONArray(listOf(info.redOffset.first, info.redOffset.second)))
            put("black", arr(m.blackLevel))
            put("white", m.whiteLevel.toDouble())
            put("wbGains", arr(m.wbGains))
            put("ccm", JSONArray().apply { m.ccm.forEach { put(it) } })
            put("iso", m.iso)
            put("exposureNs", m.exposureNs)
            m.shading?.let {
                put("shadingCols", m.shadingCols)
                put("shadingRows", m.shadingRows)
                put("shading", arr(it))
            }
            result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { n -> put("neutral", JSONArray(n.map { it.toDouble() })) }
            put("colorMatrix1", mat(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)))
            put("colorMatrix2", mat(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)))
            put("forwardMatrix1", mat(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)))
            put("forwardMatrix2", mat(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)))
            put("calibration1", mat(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)))
            put("calibration2", mat(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)))
            put("illuminant1", c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
            put("illuminant2", c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())
            put("jpegWidth", jpegSize.width)
            put("jpegHeight", jpegSize.height)
        }
    }

    /** Debug: behaves as if the HAL had reported a device error. */
    fun simulateFailure() = handler.post { if (opened) fail("simulated failure") }

    /** Closes the device (asynchronously, on the camera thread); [open] can follow at once. */
    fun close() = handler.post { closeNow() }

    /** Closes the device and the readers; the camera object can't be used after this. */
    fun release(): Boolean {
        gone = true
        return handler.post { closeForGood() }
    }
    /** Released: an [open] still waiting its turn behind a close doesn't open it any more (the next lens's camera would find it in use). */
    @Volatile private var gone = false

    private fun closeForGood() {
        closeNow()
        reader.close()
        metering?.close()
        frameThread.quitSafely()
    }

    private fun closeNow() {
        generation++
        opened = false
        val t0 = SystemClock.elapsedRealtime()
        val had = device != null
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        val ms = SystemClock.elapsedRealtime() - t0
        if (had && ms > 300) EventLog.log("$name: closing took $ms ms")
    }

    private var afLogged = 0L
    /** Debug: log AF state on every frame. */
    @Volatile var afVerbose = false

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
            // Single failed frames happen; only a run of them is worth a line in the event log.
            capturesFailed++
            if (capturesFailed == 1 || capturesFailed == 10 || capturesFailed == 100) {
                EventLog.log("$name: capture failed (reason ${failure.reason}, $capturesFailed so far, $resultsSeen ok)")
            }
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (++resultsSeen == 1) {
                EventLog.log("$name: first frame ${sinceOpenMs()} ms after opening" +
                    (result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let { ", read out in %.1f ms".format(it / 1e6) } ?: "") +
                    (result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { ", active lens $it" } ?: "") +
                    (if (hasOis) ", OIS " + if (result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) == CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_ON) "on" else "off" else ""))
            }
            // A logical camera changing the sensor behind it re-arranges its pipeline while our RAW
            // stream runs (X14 2.6x through camera 5: slow and choppy in the hand, never on a desk):
            // each change goes to the log, the first twenty of a session.
            val active = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            if (resultsSeen == 1) {
                activeLens = active
                activeLensChanges = 0
            } else if (active != activeLens) {
                if (++activeLensChanges <= 20) EventLog.log("$name: the logical camera went from lens $activeLens to $active (frame $resultsSeen, ${sinceOpenMs()} ms after opening)")
                activeLens = active
            }
            if (zoomRouted && otherActive >= 0) when (active) {
                null -> otherActive = 0
                lens?.physicalId -> otherActive = -1
                else -> if (++otherActive >= LensRoutes.RESULTS_TO_TELL && metaLookups >= LensRoutes.RESULTS_TO_TELL) {
                    onTwoSensors?.invoke(active)
                    onTwoSensors = null
                }
            }
            if (settings.ae == AeMode.AUTO && !settings.byApp) result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { noteFlicker(it) }
            if (!aeSettled) {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                if (ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || resultsSeen >= 45) {
                    aeSettled = true
                    if (settings.ae == AeMode.LOCKED) applySettings(triggerAf = false)
                }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - afLogged > (if (afVerbose) 0 else 2000)) {
                afLogged = now
                Log.d(TAG, "AF lens=${lens?.key ?: info.cameraId} mode=${result.get(CaptureResult.CONTROL_AF_MODE)} " +
                    "state=${result.get(CaptureResult.CONTROL_AF_STATE)} lensState=${result.get(CaptureResult.LENS_STATE)} " +
                    "focus=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} ae=${result.get(CaptureResult.CONTROL_AE_STATE)} " +
                    "iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}x${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(100_000)?.div(10.0)} ms " +
                    "boost=${result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)} " +
                    "wb=${result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { "%.2f/%.2f".format(it.red / it.greenEven, it.blue / it.greenEven) }} awb=${result.get(CaptureResult.CONTROL_AWB_STATE)} active=${result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)}")
            }
            // A physical lens's own white balance, matrix and shading arrive in its physical result.
            val physical = lens?.physicalId?.let { result.physicalCameraTotalResults[it] }
            // Without one, the logical result describes whichever lens it calls active, which on the
            // 15 Ultra's periscope route was the 3x: worth knowing when colours look off.
            val origin = when {
                loggedSources || lens?.physicalId == null -> "" // only the first frame's is logged
                physical != null -> ", from lens ${lens.physicalId}'s own result"
                else -> ", from the logical camera's result (active lens ${result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)})"
            }
            val combined = if (physical != null) result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L else 0L
            // Odd metadata from an unusual lens must never take the app down; keep the last good frame's.
            runCatching { toMeta(physical ?: result, origin, combined) }
                .onSuccess { meta ->
                    latestMeta = meta
                    synchronized(recentMeta) {
                        recentMeta.addLast(meta)
                        while (recentMeta.size > RESULTS_KEPT) recentMeta.removeFirst()
                        recentResults.addLast(physical ?: result)
                        while (recentResults.size > RESULTS_KEPT) recentResults.removeFirst()
                        if (meta.isOf(keptTimestamp) && keptResult == null) keptResult = physical ?: result
                        if (orphans.any { meta.isOf(it) }) orphans.clear()
                    }
                    onResult?.invoke()
                }
                .onFailure { Log.w(TAG, "bad metadata from lens ${lens?.key}", it) }
        }
    }

    /** [origin]: where the metadata came from, for the event log line about the first frame. */
    private fun toMeta(result: CaptureResult, origin: String = "", combinedTimestamp: Long = 0L): FrameMeta {
        // Not every lens reports the ISP's colour decisions (Xiaomi's hidden/front lenses may not),
        // so fall back step by step: ISP gains → scene neutral → daylight; ISP matrix → sensor calibration.
        // (A camera that measured nothing may say "not a number": the Xiaomi 12's with the RAW stream alone.)
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toDouble() }?.toDoubleArray()?.takeIf { n -> n.all { it.isFinite() && it > 0.0 } }
        val ispGains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            ?.let { floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue) }
            ?.takeIf { g -> g.any { it != 1f } && g.all { it.isFinite() && it > 0f } } // all-ones means "not actually provided"
        val sceneNeutral = neutral ?: calibration?.daylightNeutral()
        val gains = ispGains ?: sceneNeutral?.let { n ->
            floatArrayOf((n[1] / n[0]).toFloat(), 1f, 1f, (n[1] / n[2]).toFloat())
        } ?: floatArrayOf(1f, 1f, 1f, 1f)
        val ispCcm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            ?.let { t -> DoubleArray(9) { i -> t.getElement(i % 3, i / 3).toDouble() } }
            ?.takeIf { m -> m.indices.any { abs(m[it] - IDENTITY[it]) > 1e-3 } && m.all { it.isFinite() } }
        val ccm = ispCcm
            ?: sceneNeutral?.let { n -> runCatching { calibration?.camToRec709(n) }.getOrNull() }
            ?: IDENTITY
        val black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) ?: staticBlack
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.toFloat() ?: staticWhite

        // Pairs in CFA channel order (R, G_even, G_odd, B); the greens carry most of the brightness.
        val noise = result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.takeIf { it.isNotEmpty() }?.let { pairs ->
            val greens = if (pairs.size >= 3) listOf(pairs[1], pairs[2]) else pairs.toList()
            floatArrayOf(greens.map { it.first }.average().toFloat(), greens.map { it.second }.average().toFloat())
        }?.takeIf { n -> n.all { it.isFinite() && it >= 0f } && n[0] > 0f } // (all zeros, from the Xiaomi 12's macro: none, or every speck is a movement)
        val shadingMap = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val shading = shadingMap?.let { m ->
            FloatArray(m.gainFactorCount).also { m.copyGainFactors(it, 0) }
        }
        if (!loggedSources) {
            loggedSources = true
            fun f(v: Number) = "%.3f".format(v.toDouble())
            EventLog.log("$name colour: white balance " +
                "${if (ispGains != null) "ISP" else if (neutral != null) "scene neutral" else if (sceneNeutral != null) "daylight default" else "none"} " +
                "${gains.joinToString(" ", "[", "]") { f(it) }}, matrix " +
                "${if (ispCcm != null) "ISP" else if (sceneNeutral != null && calibration != null) "sensor calibration" else "none"} " +
                "${ccm.joinToString(" ", "[", "]") { f(it) }}, black ${black.joinToString("/") { "%.1f".format(it) }}, white ${"%.0f".format(white)}, " +
                "lens shading ${shadingMap?.let { "${it.columnCount}x${it.rowCount}" } ?: "none"}, " +
                "noise ${noise?.let { "%.2e·x + %.2e".format(it[0], it[1]) } ?: "not reported"}, " +
                "ISO ${result.get(CaptureResult.SENSOR_SENSITIVITY)} at 1/${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { (1e9 / it).toInt() }}$origin")
        }

        return FrameMeta(
            wbGains = gains,
            ccm = ccm,
            blackLevel = black,
            whiteLevel = white,
            shading = shading,
            shadingCols = shadingMap?.columnCount ?: 0,
            shadingRows = shadingMap?.rowCount ?: 0,
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0,
            focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
            afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: 0,
            lensMoving = result.get(CaptureResult.LENS_STATE) == CaptureResult.LENS_STATE_MOVING,
            timestamp = (result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) + if (debugStamps >= 1) 7_000_000L else 0L,
            combinedTimestamp = combinedTimestamp + if (debugStamps >= 2) 7_000_000L else 0L,
            noise = noise,
            aperture = result.get(CaptureResult.LENS_APERTURE)?.takeIf { it > 0f } ?: onlyAperture,
        )
    }

    private var loggedSources = false
    private val calibration = ColorCalibration.from(characteristics)
    /** The f-number, on a lens that has just one (0: it doesn't say); also for results that leave it out. */
    val aperture get() = onlyAperture
    private val onlyAperture = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.singleOrNull() ?: 0f

    /**
     * For [reader]'s listener alone: the RAW stream lets only its newest frame wait ([RawMark]), so one is lost
     * whenever its thread is a frame late, and the camera thread waits for the camera service. Made last: a
     * constructor that throws leaves no thread behind.
     */
    val frameThread = HandlerThread("raw frames", Process.THREAD_PRIORITY_VIDEO).apply { start() }

    companion object {
        private const val TAG = "AuthRec"
        /** Debug: this many upcoming opens fail right after opening (exercises the retry ladder). */
        @Volatile var debugFailOpens = 0
        /** Debug (adb afdead): lenses opened by themselves have no autofocus, as on phones where it doesn't run for apps. */
        @Volatile var debugAfDead = false

        /** One period of the lamps' flicker (ns), by the shutters the phones' own exposure keeps to: 1/100 s and its multiples, or 1/120 s. */
        @Volatile var flickerNs = 1e7
            private set
        private var otherFlicker = 0
        private fun noteFlicker(ns: Long) {
            if (ns < 8_000_000 || ns > 45_000_000) return
            fun off(period: Double) = (ns / period).let { abs(it - Math.round(it)) }
            val other = if (flickerNs == 1e7) 1e9 / 120 else 1e7
            // For a second on end: the X14's goes to 1/120 for a few frames now and then.
            otherFlicker = if (off(other) < 0.02 && off(flickerNs) > 0.1) otherFlicker + 1 else 0
            if (otherFlicker >= 30) {
                flickerNs = other
                otherFlicker = 0
            }
        }
        /** The part of the picture that counts for focus when nothing is tapped (left, top, right, bottom in 0..1), and what does if that shows nothing. */
        val MIDDLE = floatArrayOf(0.3f, 0.3f, 0.7f, 0.7f)
        val WIDE = floatArrayOf(0.15f, 0.15f, 0.85f, 0.85f)
        /** Photo mode's longest manual shutter: a few frames of it still fit a ~2 s burst. */
        const val PHOTO_LONGEST_NS = 500_000_000L
        /** Capture results remembered: after a stall of the GL thread the reader holds its oldest 12 frames, not the newest. */
        private const val RESULTS_KEPT = 40
        /** So many frames in a row without their capture result, about a second's: none will find theirs ([orphans]). */
        private const val ORPHANS_TO_TELL = 30
        /** adb stamps = 1: a lens's own result has another time than its images (the 15 Ultra's 4.1x), 2: so has the combined camera's. */
        @Volatile var debugStamps = 0
        const val OPEN_GATE_W = 4096
        const val OPEN_GATE_H = 3072
        private val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
    }
}
