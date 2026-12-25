package com.authrec.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import com.authrec.EventLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** A camera we can stream RAW from: opened as [openId], optionally routed to physical lens [physicalId]. */
data class Lens(
    val openId: String,
    val physicalId: String?,
    val front: Boolean,
    /** 35 mm-equivalent focal length. */
    val equivFocalMm: Float,
    val rawWidth: Int,
    val rawHeight: Int,
    var label: String = "",
    /** For a physical lens behind a logical camera: zoom ratio that makes the logical camera switch to it (1 = don't set). */
    val zoomRatio: Float = 1f,
    /** The HAL only streams this physical lens's RAW with another stream on the logical camera. */
    val logicalStream: Boolean = false,
    /** The nearest it focuses, in dioptres (33: 3 cm); 0: its focus is fixed; NaN: saved before this was asked. */
    var closest: Float = Float.NaN,
) {
    /** The zoom may hand over to it; a macro or a small extra sensor has its own button only ([LensProbe.nameAll]). */
    var zooms = true
    /** The id whose characteristics describe this sensor. */
    val sensorId get() = physicalId ?: openId
    val key get() = if (physicalId != null) "$openId/$physicalId" else openId

    fun toJson() = JSONObject().put("openId", openId).put("physicalId", physicalId ?: JSONObject.NULL)
        .put("front", front).put("equiv", equivFocalMm.toDouble()).put("w", rawWidth).put("h", rawHeight).put("label", label)
        .put("zoom", zoomRatio.toDouble()).put("logicalStream", logicalStream)
        .apply { if (closest.isFinite()) put("closest", closest.toDouble()) }

    companion object {
        fun fromJson(j: JSONObject) = Lens(
            j.getString("openId"), j.optString("physicalId").takeIf { !j.isNull("physicalId") && it.isNotEmpty() },
            j.getBoolean("front"), j.getDouble("equiv").toFloat(), j.getInt("w"), j.getInt("h"), j.getString("label"),
            j.optDouble("zoom", 1.0).toFloat(),
            j.optBoolean("logicalStream", false),
            j.optDouble("closest").toFloat(),
        )
    }
}

/**
 * Finds every lens that really streams RAW to us. Phones (Xiaomi especially) hide lenses from
 * cameraIdList or expose them only as physical sub-cameras, and some advertised ones don't
 * actually deliver frames, so each candidate is opened briefly and its frames checked: do they
 * arrive, and do they contain an image rather than a frozen constant?
 *
 * Routes, tried in this order (safest first; later ones are skipped once a sensor works):
 * 1. listed camera ids; 2. hidden ids opened directly; 3. zoom routes: the logical camera with
 * CONTROL_ZOOM_RATIO set so it switches to the lens, its RAW taken from the physical stream (how
 * the phone's own app reaches them; on the Xiaomi 14 telephoto this also gets native AF);
 * 4. physical streams without zoom, only where no zoom route exists.
 *
 * Probing can take the camera HAL down (the Xiaomi 15 Ultra's did, and every later test then
 * failed with "unknown device"), so every test waits for the camera service to report the cameras
 * first; a route that leaves it down isn't retried, one that failed for a passing reason (busy,
 * disconnected) is, once. Listed cameras are never dropped because of a failed test: losing the
 * main camera to a bad moment would leave the app useless.
 *
 * Results are cached per firmware. A route that takes the app itself down twice is skipped, and
 * so is one that took the camera service down (on this firmware): the 15 Ultra's 0.6x route did
 * that on every scan, costing seconds and leaving the HAL shaky for the tests after it. A lens an
 * earlier scan of the same firmware found is kept when a rescan misses it: a slow lens (the
 * 15 Ultra's periscope needed 0.4–4.2 s for its first frame) shouldn't vanish from the menu
 * because of one unlucky test; if it really doesn't work, the camera's own failure handling
 * falls back to the main lens.
 */
class LensProbe(private val context: Context) {

    private val cm = context.getSystemService(CameraManager::class.java)
    private val prefs = context.getSharedPreferences("lenses", Context.MODE_PRIVATE)

    fun cached(): List<Lens>? {
        if (prefs.getString("fingerprint", null) != Build.FINGERPRINT || prefs.getInt("version", 0) != VERSION) return null
        val arr = JSONArray(prefs.getString("lenses", null) ?: return null)
        return List(arr.length()) { Lens.fromJson(arr.getJSONObject(it)) }.takeIf { it.isNotEmpty() }?.also { saved ->
            if (saved.any { it.closest.isNaN() }) {
                saved.forEach { l ->
                    if (l.closest.isNaN()) l.closest = runCatching { closestFocus(cm.getCameraCharacteristics(l.sensorId)) }.getOrDefault(0f)
                }
                prefs.edit().putString("lenses", JSONArray(saved.map { it.toJson() }).toString()).apply()
            }
            // Named anew, not as they were saved: before 1.0.3 in the phone's language ("2,6x", which nothing could read back), and macros as zoom factors.
            nameAll(saved)
        }
    }

    fun clearCache() = prefs.edit().remove("lenses").remove("fingerprint").apply()

    private enum class Kind { LISTED, HIDDEN, ZOOM_NATIVE_AF, ZOOM_FALLBACK, PHYSICAL }

    private class Candidate(val lens: Lens, val kind: Kind)

    /** [transient]: the camera service lost, refused or was still busy with the device, so a retry may work. */
    private class Outcome(val ok: Boolean, val message: String, val zoom: Float = 1f, val transient: Boolean = false)

    /**
     * Blocking; call off the main thread. [progress] gets human-readable status lines. Returns null
     * and saves nothing if [keepGoing] turns false mid-scan: cameras can't be opened from the
     * background, so a scan the user walked away from would record every lens as broken.
     */
    fun scan(progress: (String) -> Unit, keepGoing: () -> Boolean): List<Lens>? {
        val t0 = SystemClock.elapsedRealtime()
        fun stamp() = "+%.1f s".format((SystemClock.elapsedRealtime() - t0) / 1000.0)
        // A test that never finished probably took the app down; a second strike skips that route.
        val strikes = JSONObject(prefs.getString("strikes", null) ?: "{}")
        prefs.getString("probing", null)?.let {
            strikes.put(it, strikes.optInt(it) + 1)
            prefs.edit().putString("strikes", strikes.toString()).remove("probing").commit()
            EventLog.log("Lens scan: the test of $it never finished last time (strike ${strikes.optInt(it)})")
        }

        // Routes that took the camera service down, and what the last scan found, on this firmware.
        val crashed = if (prefs.getString("crashedFingerprint", null) == Build.FINGERPRINT) {
            JSONArray(prefs.getString("crashedRoutes", null) ?: "[]").let { a -> (0 until a.length()).map { a.getString(it) }.toMutableSet() }
        } else mutableSetOf()
        // Saved at once: a scan abandoned halfway must not forget it.
        fun saveCrashed() = prefs.edit().putString("crashedRoutes", JSONArray(crashed.toList()).toString())
            .putString("crashedFingerprint", Build.FINGERPRINT).commit()
        val previous = if (prefs.getString("fingerprint", null) == Build.FINGERPRINT) runCatching {
            JSONArray(prefs.getString("lenses", null) ?: "[]").let { a -> List(a.length()) { Lens.fromJson(a.getJSONObject(it)) } }
        }.getOrDefault(emptyList()) else emptyList()

        val thread = HandlerThread("lens-probe").apply { start() }
        val handler = Handler(thread.looper)
        val availability = Availability(handler)
        try {
            val listed = runCatching { cm.cameraIdList.toList() }.getOrDefault(emptyList())
            // A camera we were just using (rescan) may still be closing.
            availability.waitFor(listed, 5000).takeIf { it > 300 }?.let { EventLog.log("Lens scan: waited $it ms for the cameras to be free") }

            val all = candidates(listed)
            val candidates = all.filter { it.kind == Kind.LISTED || (strikes.optInt(it.lens.key) < 2 && it.lens.key !in crashed) }
            EventLog.log("Lens scan: ${candidates.size} candidates: " + candidates.joinToString { "${it.lens.key}${zoomNote(it.lens)} ${it.kind}" })
            progress("Finding lenses: ${candidates.size} candidates")
            val working = mutableListOf<Lens>()
            val seen = mutableSetOf<String>()
            val workingSensors = mutableSetOf<String>()
            // Every candidate's outcome, kept for Send diagnostics (the scan's log may be gone by then).
            val results = JSONArray()
            all.filter { it !in candidates }.forEach {
                results.put("${it.lens.key}: skipped (" +
                    (if (it.lens.key in crashed) "took the camera service down in an earlier scan" else "the app died during its test twice") + ")")
            }

            for ((i, c) in candidates.withIndex()) {
                if (!keepGoing()) {
                    prefs.edit().remove("probing").commit()
                    EventLog.log("Lens scan stopped at ${stamp()}: the app went to the background")
                    return null
                }
                val lens = c.lens
                // The same sensor often shows up several times (as an id, a physical lens, a clone); keep the first that works.
                if (signature(lens) in seen) continue
                if ((c.kind == Kind.ZOOM_FALLBACK || c.kind == Kind.PHYSICAL) && sensorKey(lens) in workingSensors) continue
                progress("Testing lens ${i + 1}/${candidates.size} (${lens.key})")
                val ids = (listed + lens.openId).distinct()
                // Every test starts on a healthy camera service (a previous one may have taken it down).
                availability.waitFor(ids, 10_000).takeIf { it !in 0..300 }?.let {
                    EventLog.log("Lens scan: camera service ${if (it < 0) "still not ready after 10 s" else "ready after $it ms"} before testing ${lens.key}")
                }
                prefs.edit().putString("probing", lens.key).commit()
                val logicalStream = c.kind == Kind.PHYSICAL
                var outcome = test(lens, handler, logicalStream)
                if (!outcome.ok) {
                    val waited = availability.waitFor(ids, 10_000)
                    if (waited !in 0..500) {
                        // The cameras vanished after this test: the route itself took the HAL down, and
                        // trying it again would only do that again (in later scans too).
                        outcome = Outcome(false, "${outcome.message} (camera service restarted after this test, " +
                            (if (waited < 0) "not back after 10 s" else "back after $waited ms") + "; not tried again on this firmware)")
                        if (c.kind != Kind.LISTED && crashed.add(lens.key)) saveCrashed()
                    } else if (outcome.transient) {
                        // Busy or briefly unavailable: worth one more go.
                        EventLog.log("Lens ${lens.key} failed (${outcome.message}); retrying")
                        val retry = test(lens, handler, logicalStream)
                        outcome = if (retry.ok) retry else Outcome(false, "${outcome.message}; retry: ${retry.message}")
                        if (!retry.ok) availability.waitFor(ids, 10_000)
                    }
                }
                prefs.edit().remove("probing").commit()
                val line = "${stamp()} ${lens.key} (${"%.0f".format(lens.equivFocalMm)} mm eq, ${lens.rawWidth}x${lens.rawHeight}" +
                    "${zoomNote(lens)}, ${c.kind.name.lowercase()}): ${outcome.message}"
                results.put(line)
                EventLog.log("Lens scan: $line")
                if (outcome.ok) {
                    working += lens.copy(zoomRatio = outcome.zoom, logicalStream = logicalStream)
                    seen += signature(lens)
                    workingSensors += sensorKey(lens)
                }
            }

            // Listed cameras are what the phone officially offers: if one failed only because of a bad
            // moment, losing it would leave e.g. just the front camera until the next rescan.
            for (front in listOf(false, true)) {
                if (working.any { it.front == front }) continue
                val keep = all.firstOrNull { it.kind == Kind.LISTED && it.lens.front == front }?.lens ?: continue
                working += keep
                results.put("${keep.key}: kept although its test failed (listed camera)")
                EventLog.log("Lens scan: keeping listed camera ${keep.key} although its test failed")
            }
            // Lenses the last scan of this firmware found, missed this time (but not crash routes).
            for (old in previous) {
                if (working.any { it.key == old.key || sensorKey(it) == sensorKey(old) } || old.key in crashed) continue
                if (all.none { it.lens.key == old.key }) continue // the phone no longer offers that route
                working += old.copy(label = "")
                results.put("${old.key}: kept from the previous scan (its test failed this time)")
                EventLog.log("Lens scan: keeping ${old.key} from the previous scan although its test failed")
            }
            nameAll(working)
            results.put("scan took ${stamp()}")
            EventLog.log("Lens scan done in ${stamp()}: " + working.joinToString { "${it.label} (${it.key}${zoomNote(it)})" })
            prefs.edit()
                .putString("fingerprint", Build.FINGERPRINT)
                .putInt("version", VERSION)
                .putString("probeResults", results.toString(1))
                .putString("lenses", JSONArray(working.map { it.toJson() }).toString())
                .apply()
            return working
        } finally {
            availability.close()
            thread.quitSafely()
        }
    }

    private fun zoomNote(l: Lens) = if (l.zoomRatio != 1f) " @%.2fx".format(l.zoomRatio) else ""

    /** Every id that answers, plus physical sub-lenses of logical cameras, that offers RAW; in test order. */
    private fun candidates(listed: List<String>): List<Candidate> {
        // Hidden ids go past 31 on some phones (a Galaxy A54's framework log named 23, 56, 58 and
        // 60; MotionCam's lens discovery tries 0–99). An id that doesn't exist costs one quick
        // failed lookup.
        val ids = (listed + (0..99).map { it.toString() }).distinct()
        val direct = mutableListOf<Candidate>()
        val routes = mutableListOf<Candidate>()
        for (id in ids) {
            val c = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val logical = describe(id, null, c)
            logical?.let { direct += Candidate(it, if (id in listed) Kind.LISTED else Kind.HIDDEN) }
            if (logical == null) continue
            val zoomRange = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            for (pid in c.physicalCameraIds) {
                val pc = runCatching { cm.getCameraCharacteristics(pid) }.getOrNull() ?: continue
                val phys = describe(id, pid, pc) ?: continue
                val zoom = phys.equivFocalMm / logical.equivFocalMm
                // The logical camera's own main sensor: opening the logical camera already is that route.
                if (abs(zoom - 1f) < 0.15f) continue
                if (zoomRange != null && zoom >= zoomRange.lower * 0.95f && zoom <= zoomRange.upper) {
                    val hasAf = (pc.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
                    // Telephotos with AF get the phone's own (fast, phase-detect + laser) AF this way, so
                    // they're worth having next to a direct route; other zoom routes are only a fallback.
                    val kind = if (hasAf && zoom > 1.2f) Kind.ZOOM_NATIVE_AF else Kind.ZOOM_FALLBACK
                    routes += Candidate(phys.copy(zoomRatio = zoom.coerceAtLeast(zoomRange.lower)), kind)
                } else {
                    routes += Candidate(phys, Kind.PHYSICAL)
                }
            }
        }
        // One route of each kind per physical lens (listed logical cameras come first, so they win).
        val zoomRoutes = routes.filter { it.kind != Kind.PHYSICAL }.distinctBy { it.lens.physicalId }
        val physicalRoutes = routes.filter { it.kind == Kind.PHYSICAL && zoomRoutes.none { z -> z.lens.physicalId == it.lens.physicalId } }
            .distinctBy { it.lens.physicalId }
        return direct.sortedBy { if (it.kind == Kind.LISTED) 0 else 1 } + zoomRoutes.sortedBy { it.lens.physicalId } + physicalRoutes
    }

    private fun describe(openId: String, physicalId: String?, c: CameraCharacteristics): Lens? {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) return null
        val size = rawSize(c) ?: return null
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val equiv = focal * 43.27f / hypot(sensor.width, sensor.height)
        val front = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        return Lens(openId, physicalId, front, equiv, size.width, size.height, closest = closestFocus(c))
    }

    /** Zoom routes are kept alongside the direct route to the same sensor: they behave differently. */
    private fun signature(l: Lens) = "${sensorKey(l)}/${l.zoomRatio != 1f}"

    /** Identifies the sensor regardless of route. */
    private fun sensorKey(l: Lens) = "${l.front}/${"%.0f".format(l.equivFocalMm)}/${l.rawWidth}x${l.rawHeight}"

    /**
     * Opens the lens, streams RAW for up to ~2.5 s (6.5 s for the first frame on zoom routes) and
     * checks the frames. On a zoom route whose RAW stays silent while the logical camera reports
     * another lens active, the zoom is stepped up a little (the switch-over point isn't always the
     * focal-length ratio).
     */
    @SuppressLint("MissingPermission")
    private fun test(lens: Lens, handler: Handler, logicalStream: Boolean): Outcome {
        val c = try {
            cm.getCameraCharacteristics(lens.sensorId)
        } catch (e: Exception) {
            return Outcome(false, "error: ${e.message}", transient = isTransient(e))
        }
        val black = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.getOffsetForIndex(0, 0) ?: 0
        val white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val deviceRef = AtomicReference<CameraDevice?>(null)
        val openError = AtomicReference<Outcome?>(null)
        val abandoned = AtomicBoolean(false)
        try {
            cm.openCamera(lens.openId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (abandoned.get()) { d.close(); return }
                    deviceRef.set(d)
                    opened.countDown()
                }
                override fun onDisconnected(d: CameraDevice) {
                    openError.compareAndSet(null, Outcome(false, "disconnected", transient = true))
                    d.close()
                    opened.countDown()
                }
                override fun onError(d: CameraDevice, e: Int) {
                    openError.compareAndSet(null, Outcome(false, "camera error $e", transient = e != ERROR_CAMERA_DISABLED))
                    d.close()
                    opened.countDown()
                }
                override fun onClosed(d: CameraDevice) = closed.countDown()
            }, handler)
        } catch (e: Exception) {
            return Outcome(false, "error: ${e.message}", transient = isTransient(e))
        }
        if (!opened.await(4, TimeUnit.SECONDS)) {
            abandoned.set(true)
            return Outcome(false, "open timed out", transient = true)
        }
        val d = deviceRef.get() ?: return openError.get() ?: Outcome(false, "open failed", transient = true)

        val reader = ImageReader.newInstance(lens.rawWidth, lens.rawHeight, ImageFormat.RAW_SENSOR, 3)
        // A small YUV stream next to the RAW, as real sessions have (RawCamera's metering stream):
        // RAW alone took the realme GT Master Edition's camera HAL down on its main camera in every
        // scan, and a RAW-only physical session the 15 Ultra's. On zoom routes and physical lenses
        // it's on the logical camera, where the HAL wants a stream anyway.
        val yuvSize = try {
            cm.getCameraCharacteristics(lens.openId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.let { sizes -> sizes.firstOrNull { it.width == 640 && it.height == 480 } ?: sizes.filter { it.width >= 320 }.minByOrNull { it.width * it.height } }
        } catch (e: Exception) {
            null
        } ?: Size(640, 480)
        val yuv = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
        }
        val frames = AtomicInteger(0)
        val firstFrameMs = AtomicLong(0L)
        val stats = AtomicReference<Pair<Double, Double>?>(null)
        val activeId = AtomicReference<String?>(null)
        val t0 = SystemClock.elapsedRealtime()
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val n = frames.incrementAndGet()
            if (n == 1) firstFrameMs.set(SystemClock.elapsedRealtime() - t0)
            // Sample a coarse grid of pixels once auto exposure has had a moment.
            if (n >= 8) stats.set(sample(img, black, white))
            img.close()
        }, handler)

        var zoom = lens.zoomRatio
        var session: CameraCaptureSession? = null
        val outcome = try {
            val configured = CountDownLatch(1)
            d.createCaptureSession(SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOfNotNull(
                    OutputConfiguration(reader.surface).apply { lens.physicalId?.let { setPhysicalCameraId(it) } },
                    OutputConfiguration(yuv.surface),
                ),
                { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; configured.countDown() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { configured.countDown() }
                },
            ))
            if (!configured.await(4, TimeUnit.SECONDS)) {
                Outcome(false, "session timed out", transient = true)
            } else {
                val s = session
                if (s == null) {
                    Outcome(false, "RAW session rejected")
                } else {
                    val callback = object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(cs: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                            result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { activeId.set(it) }
                        }
                    }
                    fun stream() = s.setRepeatingRequest(d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                        addTarget(yuv.surface)
                        if (zoom != 1f) set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                    }.build(), callback, handler)
                    stream()
                    val maxZoom = cm.getCameraCharacteristics(lens.openId).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: zoom
                    var bumps = 0
                    // A logical camera can take seconds to switch to a lens (15 Ultra periscope: first
                    // frame after 0.4 s in one scan, nothing within 2.5 s in another, 4.2 s in use).
                    var waitUntil = t0 + if (lens.zoomRatio != 1f) 6500L else 2500L
                    while (stats.get() == null) {
                        SystemClock.sleep(50)
                        val now = SystemClock.elapsedRealtime()
                        if (frames.get() > 0) {
                            // Once frames flow, 8 of them shouldn't take long.
                            if (now - t0 - firstFrameMs.get() > 2500) break
                            continue
                        }
                        if (now > waitUntil) break
                        val active = activeId.get()
                        if (zoom > 1f && lens.physicalId != null && active != null && active != lens.physicalId &&
                            now - t0 > 2500L + 1500L * bumps && bumps < 3 && zoom < maxZoom) {
                            zoom = (zoom * 1.08f).coerceAtMost(maxZoom)
                            bumps++
                            EventLog.log("Lens ${lens.key}: lens $active still active, trying zoom %.2f".format(zoom))
                            stream()
                            waitUntil = maxOf(waitUntil, now + 2500)
                        }
                    }
                    runCatching { s.stopRepeating() }
                    val note = activeId.get()?.let { ", active lens $it" } ?: ""
                    if (frames.get() == 0) {
                        Outcome(false, "no frames$note")
                    } else {
                        val st = stats.get()
                        when {
                            st == null -> Outcome(false, "only ${frames.get()} frames in 2.5 s$note")
                            // A broken route delivers constant buffers (zero or frozen): no variation at all.
                            // A dark scene still has sensor noise, so judge by variation only, never by
                            // brightness (a dim room at night once made a working telephoto look "black").
                            st.second < 0.0003 -> Outcome(false, "flat frames (mean %.5f, std %.5f)".format(st.first, st.second))
                            else -> Outcome(true, "ok (${frames.get()} frames, first after ${firstFrameMs.get()} ms" +
                                (if (zoom != lens.zoomRatio) ", zoom %.2f".format(zoom) else "") + "$note)", zoom = zoom)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Outcome(false, "error: ${e.message}", transient = isTransient(e))
        } finally {
            runCatching { session?.close() }
            runCatching { d.close() }
            // The next test (or the real session) opens a camera right away; let this one shut down first.
            closed.await(3, TimeUnit.SECONDS)
            reader.close()
            yuv.close()
        }
        return outcome
    }

    /** Errors that say more about the camera service's state at that moment than about the lens. */
    private fun isTransient(e: Throwable): Boolean {
        val reason = (e as? CameraAccessException)?.reason
        val msg = e.message.orEmpty()
        return reason == CameraAccessException.CAMERA_DISCONNECTED || reason == CameraAccessException.CAMERA_IN_USE ||
            reason == CameraAccessException.MAX_CAMERAS_IN_USE || "unknown device" in msg || "No such file" in msg
    }

    /**
     * Which cameras the camera service reports busy or gone (listed ids only: Xiaomi's framework
     * drops status updates for hidden ones).
     */
    private inner class Availability(handler: Handler) : CameraManager.AvailabilityCallback() {
        private val unavailable = Collections.synchronizedSet(mutableSetOf<String>())

        init {
            cm.registerAvailabilityCallback(this, handler)
            // The current status of every camera arrives right after registering.
            SystemClock.sleep(150)
        }

        override fun onCameraAvailable(id: String) { unavailable -= id }
        override fun onCameraUnavailable(id: String) { unavailable += id }

        fun close() = cm.unregisterAvailabilityCallback(this)

        /**
         * Waits until every id in [ids] is known to the camera service again (a crashed HAL takes
         * seconds to come back) and none is busy. Returns the time waited, or -1 on timeout.
         */
        fun waitFor(ids: Collection<String>, timeoutMs: Long): Long {
            val start = SystemClock.elapsedRealtime()
            while (true) {
                val waited = SystemClock.elapsedRealtime() - start
                val known = ids.all { runCatching { cm.getCameraCharacteristics(it) }.isSuccess }
                if (known && ids.none { it in unavailable }) return waited
                if (waited > timeoutMs) return -1
                SystemClock.sleep(100)
            }
        }
    }

    private fun sample(img: android.media.Image, black: Int, white: Int): Pair<Double, Double> {
        val plane = img.planes[0]
        val buf = plane.buffer
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (gy in 1 until 48) for (gx in 1 until 64) {
            // Even coordinates: always the same CFA colour, so colour doesn't masquerade as texture.
            val x = (img.width * gx / 64) and 1.inv()
            val y = (img.height * gy / 48) and 1.inv()
            val v = (buf.getShort(y * plane.rowStride + x * 2).toInt() and 0xFFFF)
            val f = (v - black).toDouble() / (white - black)
            sum += f
            sumSq += f * f
            n++
        }
        val mean = sum / n
        return mean to sqrt((sumSq / n - mean * mean).coerceAtLeast(0.0))
    }

    companion object {
        /** From here on a lens is for things right in front of it (dioptres: 20 is 5 cm). Main lenses and telephotos stop at 5–12. */
        private const val MACRO_FROM = 20f
        /** A longer lens is worth zooming to if it draws things this much finer than the main lens. */
        private const val FINER = 1.4f

        /**
         * Names back lenses by their zoom factor relative to the main (≈24 mm eq) one, the front
         * one "Front", and says which the zoom may go to ([Lens.zooms]).
         *
         * Many phones have a third camera that only looks like a telephoto by its focal length: the
         * Xiaomi 12's "2.1x" is a 5 MP macro. Two things tell, whatever the phone. It focuses
         * nearer than about 5 cm, and isn't wider than the main lens (some ultrawides focus as near,
         * the 15 Ultra's for one): that is a macro, and called so. And it draws things hardly
         * finer than the main lens's picture enlarged to the same view (× 1.3 there, where a real 2.6x has × 2.6),
         * from a far smaller sensor: then the zoom goes on in the main lens's picture, and the lens is there for its button. This
         * also catches the 2 MP extras that report no focus distance.
         */
        fun nameAll(lenses: List<Lens>) {
            val main = lenses.filter { !it.front }.minByOrNull { abs(it.equivFocalMm - 24f) }
            lenses.forEach { l ->
                val times = l.equivFocalMm / (main?.equivFocalMm ?: 24f)
                val finer = times * l.rawWidth / (main?.rawWidth ?: l.rawWidth)
                val macro = !l.front && l !== main && times >= 0.95f && l.closest >= MACRO_FROM
                l.zooms = !l.front && !macro && (l === main || times < 0.95f || finer >= FINER)
                l.label = when {
                    l.front -> "Front"
                    macro -> "Macro"
                    else -> "%.1fx".format(java.util.Locale.US, times).replace(".0x", "x")
                }
                // A direct route to a sensor that also has a zoom route is the backup (contrast AF).
                if (l.zoomRatio == 1f && l.physicalId == null && lenses.any { it.zoomRatio != 1f && it.physicalId == l.openId }) {
                    l.label += " (backup AF)"
                }
            }
            distinctLabels(lenses)
        }

        private fun closestFocus(c: CameraCharacteristics) =
            c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.takeIf { it.isFinite() } ?: 0f

        /**
         * Back lenses that came out with the same label get their megapixels on all but the largest:
         * the POCO M6 Pro's main lens and its 2 MP one (same field of view) were both "1x"
         * (diagnostics 2026-11-07). Applied to saved lenses too, so no rescan is needed.
         */
        private fun distinctLabels(lenses: List<Lens>) {
            lenses.filter { !it.front && " " !in it.label }.groupBy { it.label }.values.filter { it.size > 1 }.forEach { same ->
                val largest = same.maxBy { it.rawWidth.toLong() * it.rawHeight }
                same.filter { it !== largest }.forEach { l ->
                    l.label += " %dMP".format(Math.round(l.rawWidth.toLong() * l.rawHeight / 1e6).coerceAtLeast(1))
                }
            }
        }

        /** Bump to force a rescan after changing how lenses are found (9: test streams carry a YUV stream, ids 0–99). */
        private const val VERSION = 9
        private const val ERROR_CAMERA_DISABLED = CameraDevice.StateCallback.ERROR_CAMERA_DISABLED

        /** RAW size closest to 4096×3072 (binned open gate). */
        fun rawSize(c: CameraCharacteristics): Size? =
            c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
                ?.minByOrNull { abs(it.width - 4096) + abs(it.height - 3072) }
    }
}
