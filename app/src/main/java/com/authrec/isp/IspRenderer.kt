package com.authrec.isp

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.authrec.EventLog
import com.authrec.color.ColorMath
import com.authrec.color.CubeLut
import com.authrec.color.LogProfile
import com.authrec.color.Primaries
import com.authrec.gl.EglCore
import com.authrec.gl.Gl
import com.authrec.gl.GlassBackdrop
import com.authrec.gl.GlassRect
import com.authrec.gl.PipelineShaders
import com.authrec.gl.Renderer
import com.authrec.record.Recorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The ISP source's GL thread (prototype, feedback item 110). The camera's HLG frames arrive in a
 * SurfaceTexture ([cameraSurface]); each one is drawn straight from that external texture, once
 * into the encoder's surface as our log (or with the look baked in) and once into the viewfinder
 * with the look. No intermediate image: per recorded 4K frame the GPU does one draw of
 * [IspShaders.fragment], where the RAW path uploads 25 MB and runs prep + demosaic compute passes.
 *
 * Recording works as in gl/Renderer: a pre-roll until [commitRecording], frame time = sensor time
 * minus the first frame's, lost frames counted from timestamp gaps.
 */
internal class IspRenderer(
    private val width: Int,
    private val height: Int,
    private val timestampsAreBoottime: Boolean,
    /** false: let the driver convert Y'CbCr → R'G'B' even when it can hand over the codes. */
    private val wantY2y: Boolean,
    /** Bit depth of the one EGL config the viewfinder and the encoder share: the codec's. */
    private val tenBit: Boolean,
    private val onStats: (Stats) -> Unit,
) {
    /** [glMs]: this thread's time per frame, of which [latchMs] taking the camera's frame, [encodeMs] the encoder draw + hand-over, [viewMs] the viewfinder draw + swap. */
    data class Stats(val fps: Double, val glMs: Double, val viewFps: Double, val frames: Long, val dataSpace: Int, val y2y: Boolean,
                     val latchMs: Double, val encodeMs: Double, val viewMs: Double, val droppedWhileRecording: Int)

    @Volatile var profile = LogProfile.SLOG3
    /** Stops on top of the nominal HLG scale ([NOMINAL_GAIN]). */
    @Volatile var gainEv = 0f
    /** Viewfinder: the look on the log (false: the plain log, as recorded). */
    @Volatile var showLook = true
    @Volatile var lutStrength = 1f
    @Volatile var saturation = 1f
    @Volatile var vibrance = 0f
    @Volatile var toneHighlights = 0f
    @Volatile var toneShadows = 0f
    /** The log encoding the LUT expects when it isn't [profile] (as Renderer.lutInput). */
    @Volatile var lutInput: LogProfile? = null
    /** Y'CbCr range: null = by the buffers' dataspace. */
    @Volatile var fullRange: Boolean? = null
    @Volatile var rotation = 0
    @Volatile var mirror = false
    /** Share of the image's height a recording keeps (its centre band, as Renderer.frameCrop); the viewfinder marks the rest. */
    @Volatile var frameCrop = 1f
    /** The viewfinder fills the screen with the recorded frame (as Renderer.viewFill, see Renderer.place). */
    @Volatile var viewFill = false
    /** Digital zoom: the middle 1/zoom of the image, in the viewfinder and the recording (as Renderer's, without its easing). */
    @Volatile var zoom = 1f
    private fun zoomed(crop: FloatArray?): FloatArray? {
        val z = zoom
        if (z <= 1.0005f) return crop
        val c = crop ?: FULL
        return floatArrayOf(c[0] + c[2] * (1f - 1f / z) / 2f, c[1] + c[3] * (1f - 1f / z) / 2f, c[2] / z, c[3] / z)
    }
    /**
     * Glass controls over the viewfinder, drawn with the image behind them (as Renderer.glassRects).
     * New shapes are drawn at once over the frame on screen ([redrawGlass]).
     */
    @Volatile var glassRects: List<GlassRect> = emptyList()
        set(value) {
            field = value
            if (glassQueued.compareAndSet(false, true)) handler.post { glassQueued.set(false); if (!released) redrawGlass() }
        }
    private val glassQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    /** The shapes the screen shows now; null: nothing drawn on this surface yet. */
    private var drawnRects: List<GlassRect>? = null

    /**
     * The screen again with the camera's frame as it stands and the shapes as they are now (see
     * Renderer.redrawGlass). Not while recording: frames reach this thread one by one, so
     * whether one is waiting for the encoder can't be seen from here, and the viewfinder is drawn
     * with every frame there anyway.
     */
    private fun redrawGlass() {
        if (windowSurface == EGL14.EGL_NO_SURFACE || drawnRects == null || glassRects === drawnRects || recording != null) return
        egl.makeCurrent(windowSurface)
        drawView(again = true)
        EGL14.eglSwapBuffers(egl.display, windowSurface)
    }
    /** Elapsed-realtime ms of the last frame, for the activity's watchdog and the probe. */
    @Volatile var lastFrameMs = 0L
        private set
    @Volatile var frames = 0L
        private set

    private val thread = HandlerThread("isp-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private var released = false

    private lateinit var egl: EglCore
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var viewW = 0
    private var viewH = 0
    private var program = 0
    private var y2y = false
    private var oesTex = 0
    private lateinit var surfaceTexture: SurfaceTexture
    private val ready = CountDownLatch(1)
    private var surface: Surface? = null
    private val texMatrix = FloatArray(16)
    /** The image inside the buffer, from the SurfaceTexture's matrix without its rotation: x, y, width, height. */
    private val box = floatArrayOf(0f, 0f, 1f, 1f)
    private var dataSpace = 0

    @Volatile private var pendingLut: CubeLut? = null
    @Volatile private var lutEnabled = false
    private var lutTex = 0
    private var lutSize = 2

    /** The camera's output: blocks until the GL thread has made it. */
    val cameraSurface: Surface
        get() {
            ready.await(3, TimeUnit.SECONDS)
            return surface ?: error("ISP renderer: GL setup failed")
        }

    init {
        handler.post {
            runCatching { setupGl() }.onFailure { Log.e(TAG, "ISP renderer setup failed", it) }
            ready.countDown()
        }
    }

    private fun post(block: () -> Unit) = handler.post { if (!released) block() }

    private fun setupGl() {
        egl = EglCore(preferTenBit = tenBit)
        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        y2y = wantY2y && "GL_EXT_YUV_target" in extensions
        program = Gl.renderProgram(IspShaders.vertex, IspShaders.fragment(y2y))
        oesTex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        for (p in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) {
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES30.GL_LINEAR)
        }
        for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T)) {
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES30.GL_CLAMP_TO_EDGE)
        }
        surfaceTexture = SurfaceTexture(oesTex).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ if (!released) onFrame() }, handler)
        }
        surface = Surface(surfaceTexture)
        lutTex = uploadLut(CubeLut("identity", 2, floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)))
        Gl.check("ISP setup")
        Log.i(TAG, "ISP renderer ${width}x$height: ${if (y2y) "Y'CbCr codes (GL_EXT_YUV_target), our matrix" else "the driver's RGB"}, " +
            "EGL ${egl.recordableBits}-bit recordable")
    }

    fun attachSurface(surface: Surface, w: Int, h: Int, rotationQuarterTurns: Int) = post {
        releaseWindowSurface()
        drawnRects = null
        viewW = w
        viewH = h
        rotation = rotationQuarterTurns
        screen = surface
        showOn(surface, 0)
    }

    /** What the viewfinder is to be shown on; null: nothing. */
    private var screen: Surface? = null

    /** The renderer before this one may still have [surface], as in gl.Renderer. */
    private fun showOn(surface: Surface, tries: Int) {
        if (released || screen !== surface || windowSurface != EGL14.EGL_NO_SURFACE) return
        windowSurface = runCatching { egl.createWindowSurface(surface) }.getOrElse {
            if (tries == 0 || tries == 50) EventLog.log("The screen isn't free yet for the ISP renderer${if (tries > 0) ", after 5 s" else ""}", it)
            handler.postDelayed({ showOn(surface, tries + 1) }, 100)
            return
        }
        egl.makeCurrent(windowSurface)
        EGL14.eglSwapInterval(egl.display, 0)
    }

    fun detachSurface() = post {
        screen = null
        releaseWindowSurface()
    }

    private fun releaseWindowSurface() {
        drawnRects = null
        if (windowSurface == EGL14.EGL_NO_SURFACE) return
        egl.makeCurrent(EGL14.EGL_NO_SURFACE)
        egl.destroySurface(windowSurface)
        windowSurface = EGL14.EGL_NO_SURFACE
    }

    /** null shows the plain log. */
    fun setLut(lut: CubeLut?) {
        pendingLut = lut
        lutEnabled = lut != null
    }

    // ---- Recording ----

    private class Recording(val recorder: Recorder, val bake: Boolean, val keep: Float, val surface: EGLSurface, val frameNs: Long,
                            val onFailed: (String) -> Unit) {
        var failed = false
        var preroll = true
        var commitPending = false
        var originNs = -1L
        var firstTimestamp = -1L
        var lastTimestamp = -1L
        var dropped = 0
        val gaps = StringBuilder()
        var clipFrames = 0
        var viewFrames = 0
        var clipMs = 0.0
        var slowestMs = 0.0
        var slowestSwapMs = 0.0
        /** Time paused before the frames now being recorded (see Recorder.pauses). */
        var shiftNs = 0L
    }

    private var recording: Recording? = null

    /** [keep]: the share of the image's height the frame holds (its centre band). */
    fun startRecording(recorder: Recorder, fps: Int, bake: Boolean, keep: Float = 1f, onFailed: (String) -> Unit) = handler.post {
        if (released) return@post onFailed("camera closed")
        try {
            check(egl.recordableBits == (if (recorder.config.codec.tenBit) 10 else 8)) { "EGL config doesn't fit the codec's bit depth" }
            recording = Recording(recorder, bake, keep.coerceIn(0.1f, 1f), egl.createWindowSurface(recorder.inputSurface), 1_000_000_000L / fps, onFailed)
            recorder.makeBuffers()
        } catch (e: Exception) {
            onFailed(e.message ?: e.javaClass.simpleName)
        }
    }

    fun commitRecording() = post { recording?.commitPending = true }

    /** [onStopped] gets a line about the clip's frame timing (GL thread). */
    fun stopRecording(onStopped: (String?) -> Unit) = handler.post {
        if (released) return@post onStopped(null)
        val summary = recording?.let {
            if (!it.failed) {
                egl.makeCurrent(EGL14.EGL_NO_SURFACE)
                egl.destroySurface(it.surface)
            }
            "ISP recording timing: ${it.dropped} frames lost" + (if (it.gaps.isNotEmpty()) " (at${it.gaps})" else "") +
                ", average frame %.1f ms, slowest %.0f ms, slowest encoder hand-over %.0f ms, preview showed %d of %d frames"
                    .format(if (it.clipFrames > 0) it.clipMs / it.clipFrames else 0.0, it.slowestMs, it.slowestSwapMs, it.viewFrames, it.clipFrames)
        }
        recording = null
        onStopped(summary)
    }

    fun release() {
        val done = CountDownLatch(1)
        handler.post {
            released = true
            recording?.takeIf { !it.failed }?.let { egl.destroySurface(it.surface) }
            recording = null
            runCatching { backdrop?.release() }
            backdrop = null
            releaseWindowSurface()
            runCatching {
                surface?.release()
                surfaceTexture.release()
            }
            runCatching { egl.release() }
            thread.quitSafely()
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
    }

    // ---- Frames ----

    private var statsStart = 0L
    private var statsFrames = 0
    private var statsViews = 0
    private var statsNs = 0L
    private var lastViewNs = 0L
    private var latchNs = 0L
    private var encodeNs = 0L
    private var viewNs = 0L

    /** The shortest time a frame has taken from the sensor to here lately (the ISP's own delay, ~100 ms on the X14). */
    private var minLagNs = Long.MAX_VALUE

    private fun onFrame() {
        val t0 = SystemClock.elapsedRealtimeNanos()
        egl.makeCurrent(windowSurface)
        surfaceTexture.updateTexImage()
        val timestamp = surfaceTexture.timestamp
        val lag = t0 - timestamp
        minLagNs = if (minLagNs == Long.MAX_VALUE) lag else minOf(minLagNs + 100_000L, lag)
        surfaceTexture.getTransformMatrix(texMatrix)
        updateBox()
        val t1 = SystemClock.elapsedRealtimeNanos()
        if (frames == 0L) {
            dataSpace = if (android.os.Build.VERSION.SDK_INT >= 33) surfaceTexture.dataSpace else 0
            Log.i(TAG, "ISP first frame: dataspace 0x%x (%s), transform %s, box %s".format(dataSpace, dataSpaceName(dataSpace),
                texMatrix.joinToString(" ") { "%.3f".format(it) }, box.joinToString(" ") { "%.4f".format(it) }))
        }
        frames++
        lastFrameMs = SystemClock.elapsedRealtime()
        pendingLut?.let {
            lutTex = uploadLut(it, lutTex)
            lutSize = it.size
            pendingLut = null
        }
        capture?.let { takeCapture(it, timestamp) }
        val rec = recording
        val t2 = SystemClock.elapsedRealtimeNanos()
        if (rec != null) encodeFrame(rec, timestamp)
        val t3 = SystemClock.elapsedRealtimeNanos()
        // The viewfinder: every frame, unless frames are waiting behind this one while recording
        // (then at least every 100 ms, as the RAW path does). Waiting shows as a frame arriving
        // later than they usually do: the ISP's own delay is in every frame (measured against the
        // sensor's time alone, every frame counted as late and the viewfinder ran at 8 fps).
        val late = timestampsAreBoottime && lag - minLagNs > 50_000_000L
        if (windowSurface != EGL14.EGL_NO_SURFACE && (rec == null || !late || SystemClock.elapsedRealtimeNanos() - lastViewNs >= 100_000_000L)) {
            drawView()
            EGL14.eglSwapBuffers(egl.display, windowSurface)
            lastViewNs = SystemClock.elapsedRealtimeNanos()
            statsViews++
            rec?.let { if (!it.preroll && !it.recorder.pauses.paused) it.viewFrames++ }
        }
        val ns = SystemClock.elapsedRealtimeNanos() - t0
        latchNs += t1 - t0
        encodeNs += t3 - t2
        viewNs += t0 + ns - t3
        rec?.takeIf { !it.preroll && !it.recorder.pauses.paused }?.let {
            it.clipMs += ns / 1e6
            it.slowestMs = maxOf(it.slowestMs, ns / 1e6)
        }
        statsNs += ns
        statsFrames++
        val now = SystemClock.elapsedRealtime()
        if (statsStart == 0L) statsStart = now
        if (now - statsStart >= 1000) {
            val secs = (now - statsStart) / 1000.0
            onStats(Stats(statsFrames / secs, statsNs / 1e6 / statsFrames, statsViews / secs, frames, dataSpace, y2y,
                latchNs / 1e6 / statsFrames, encodeNs / 1e6 / statsFrames, viewNs / 1e6 / statsFrames, rec?.dropped ?: 0))
            statsStart = now
            statsFrames = 0
            statsViews = 0
            statsNs = 0
            latchNs = 0
            encodeNs = 0
            viewNs = 0
        }
    }

    /**
     * Where the image sits in the buffer. The SurfaceTexture's matrix also turns the picture for
     * a portrait screen; we want the buffer as the sensor wrote it (rows top first, like the RAW
     * frames), so only its extent is taken: the corners' bounding box.
     */
    private fun updateBox() {
        var x0 = 1f; var y0 = 1f; var x1 = 0f; var y1 = 0f
        for (c in 0 until 4) {
            val s = (c and 1).toFloat()
            val t = (c shr 1).toFloat()
            val x = texMatrix[0] * s + texMatrix[4] * t + texMatrix[12]
            val y = texMatrix[1] * s + texMatrix[5] * t + texMatrix[13]
            x0 = minOf(x0, x); x1 = maxOf(x1, x); y0 = minOf(y0, y); y1 = maxOf(y1, y)
        }
        box[0] = x0; box[1] = y0; box[2] = x1 - x0; box[3] = y1 - y0
    }

    private fun isFullRange() = fullRange ?: ((dataSpace shr 27) and 7 == 1) // DataSpace.RANGE_FULL

    /** [out]: IspShaders' uOut. */
    private fun useProgram(out: Int, rotationQuarterTurns: Int, mirrored: Boolean, crop: FloatArray? = null) {
        GLES30.glUseProgram(program)
        Gl.bindTexture(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(Gl.uniform(program, "uTex"), 0)
        Gl.bindTexture(1, GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glUniform1i(Gl.uniform(program, "uOut"), out)
        GLES30.glUniform1i(Gl.uniform(program, "uRotation"), rotationQuarterTurns)
        GLES30.glUniform1i(Gl.uniform(program, "uMirror"), if (mirrored) 1 else 0)
        val c = crop ?: FULL
        GLES30.glUniform4f(Gl.uniform(program, "uCrop"), c[0], c[1], c[2], c[3])
        GLES30.glUniform4f(Gl.uniform(program, "uBox"), box[0], box[1], box[2], box[3])
        GLES30.glUniform1i(Gl.uniform(program, "uFullRange"), if (isFullRange()) 1 else 0)
        val p = profile
        GLES30.glUniform1f(Gl.uniform(program, "uGain"), NOMINAL_GAIN * 2f.pow(gainEv))
        GLES30.glUniformMatrix3fv(Gl.uniform(program, "uToTarget"), 1, false,
            ColorMath.toGlColumnMajor(ColorMath.convert(Primaries.REC2020, p.primaries)), 0)
        GLES30.glUniform1i(Gl.uniform(program, "uCurve"), p.shaderId)
        // The view half, per pixel (PipelineShaders.viewCommon; no baked view LUT in the prototype).
        GLES30.glUniform1i(Gl.uniform(program, "uUseLut"), if (lutEnabled) 1 else 0)
        val lutIn = lutInput?.takeIf { it != p }
        GLES30.glUniform1i(Gl.uniform(program, "uLutConvert"), if (lutIn != null) 1 else 0)
        if (lutIn != null) {
            GLES30.glUniform1i(Gl.uniform(program, "uLutCurve"), lutIn.shaderId)
            GLES30.glUniformMatrix3fv(Gl.uniform(program, "uLutGamut"), 1, false,
                ColorMath.toGlColumnMajor(ColorMath.convert(p.primaries, lutIn.primaries)), 0)
        }
        val toneOn = abs(toneHighlights) > 0.001f || abs(toneShadows) > 0.001f
        GLES30.glUniform1i(Gl.uniform(program, "uTone"), if (toneOn) 1 else 0)
        if (toneOn) {
            GLES30.glUniform1f(Gl.uniform(program, "uToneHi"), toneHighlights)
            GLES30.glUniform1f(Gl.uniform(program, "uToneLo"), toneShadows)
            val toXyz = ColorMath.rgbToXyz(p.primaries)
            GLES30.glUniform3f(Gl.uniform(program, "uLumaW"), toXyz[3].toFloat(), toXyz[4].toFloat(), toXyz[5].toFloat())
        }
        GLES30.glUniform1f(Gl.uniform(program, "uLutSize"), lutSize.toFloat())
        GLES30.glUniform1f(Gl.uniform(program, "uLutStrength"), lutStrength)
        GLES30.glUniform1f(Gl.uniform(program, "uSaturation"), if (out == 1) saturation else 1f)
        GLES30.glUniform1f(Gl.uniform(program, "uVibrance"), if (out == 1) vibrance else 0f)
    }

    private var backdrop: GlassBackdrop? = null
    private var lastGlassNs = 0L
    private var viewTex = 0
    private var viewFbo = 0
    private var viewTexW = 0
    private var viewTexH = 0
    private var copyProgram = 0
    private var maskProgram = 0
    private val density = android.content.res.Resources.getSystem().displayMetrics.density

    /** [again]: the same frame once more, for new glass shapes ([redrawGlass]); the blurred copy is kept. */
    private fun drawView(again: Boolean = false) {
        val quarter = rotation % 2 == 1
        val imgAspect = if (quarter) height.toFloat() / width else width.toFloat() / height
        val place = Renderer.place(imgAspect, frameCrop, bandAcross = !quarter, viewW, viewH, viewFill)
        val vw = place.w
        val vh = place.h
        val letterbox = place.rect
        // The part of the image on screen: the zoom's middle, less what Fill puts past the screen.
        val crop = place.crop(quarter, zoom)
        val out = if (showLook) 1 else 0
        val rects = glassRects
        drawnRects = rects
        if (rects.isNotEmpty()) {
            // The Glass controls show the image behind them (GlassBackdrop), which wants it as a
            // texture: the view is made once at the size it has on screen, of the part on screen
            // only (rows top first, like the RAW path's view textures) and the screen and the
            // glass both draw from that.
            val tw = (if (quarter) vh else vw).coerceAtLeast(2)
            val th = (if (quarter) vw else vh).coerceAtLeast(2)
            ensureViewTarget(tw, th)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, viewFbo)
            GLES30.glViewport(0, 0, tw, th)
            useProgram(out, 2, true, crop) // upside down for GL: its row 0 gets the image's top
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            val glass = backdrop ?: GlassBackdrop().also { backdrop = it }
            val now = SystemClock.elapsedRealtimeNanos()
            // Every frame behind an open frosted panel, as in Renderer (this source has the time for it in a clip too).
            val refresh = !again && (rects.any { GlassBackdrop.frosted(it, viewH) } ||
                now - lastGlassNs >= if (recording == null) 50_000_000L else 500_000_000L)
            if (refresh) lastGlassNs = now
            glass.prepare(viewTex, tw, th, rotation, mirror, letterbox, viewW, viewH, place.keep, refresh = refresh)
            clearScreen()
            GLES30.glViewport(letterbox[0], letterbox[1], vw, vh)
            if (copyProgram == 0) copyProgram = Gl.renderProgram(IspShaders.vertex, IspShaders.copyFragment)
            GLES30.glUseProgram(copyProgram)
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, viewTex)
            GLES30.glUniform1i(Gl.uniform(copyProgram, "uImg"), 0)
            GLES30.glUniform1i(Gl.uniform(copyProgram, "uRotation"), rotation)
            GLES30.glUniform1i(Gl.uniform(copyProgram, "uMirror"), if (mirror) 1 else 0)
            GLES30.glUniform4f(Gl.uniform(copyProgram, "uCrop"), 0f, 0f, 1f, 1f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            drawFrameMask(place)
            glass.drawShapes(rects, viewW, viewH, density)
            return
        }
        clearScreen()
        GLES30.glViewport(letterbox[0], letterbox[1], vw, vh)
        useProgram(out, rotation, mirror, crop)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        drawFrameMask(place)
    }

    private fun clearScreen() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    private fun ensureViewTarget(w: Int, h: Int) {
        if (w == viewTexW && h == viewTexH && viewTex != 0) return
        if (viewTex != 0) GLES30.glDeleteTextures(1, intArrayOf(viewTex), 0)
        if (viewFbo == 0) viewFbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        viewTex = Gl.texture2D(GLES30.GL_RGB10_A2, w, h, linear = true)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, viewFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, viewTex, 0)
        viewTexW = w
        viewTexH = h
    }

    /** Darkens what a cropped frame leaves out and draws thin lines at its edges (as Renderer.drawFrameMask). */
    private fun drawFrameMask(place: Renderer.Placement) {
        if (place.keep >= 0.999f) return
        if (maskProgram == 0) maskProgram = Gl.renderProgram(PipelineShaders.displayVertex, PipelineShaders.solidFragment)
        Renderer.frameMask(maskProgram, place)
    }

    private fun encodeFrame(rec: Recording, captured: Long) {
        if (rec.failed) return
        // Paused (Recorder.pause): this frame isn't recorded, and after a pause frames move back by
        // the time paused, as in gl/Renderer and as the audio does. Without it the picture ran on
        // through a pause while the sound stopped, and the two were apart from there on.
        val shift = rec.recorder.pauses.shift(captured) ?: return
        if (shift != rec.shiftNs) {
            rec.shiftNs = shift
            rec.lastTimestamp = -1L // the frame interval across the pause isn't a loss
        }
        val timestamp = captured - shift
        if (rec.originNs < 0) {
            rec.originNs = timestamp
            rec.recorder.onFirstVideoFrame(timestamp)
        }
        if (rec.commitPending) {
            rec.commitPending = false
            rec.preroll = false
            rec.recorder.commit(timestamp)
            rec.firstTimestamp = timestamp
            rec.lastTimestamp = -1L
        }
        if (!rec.preroll && rec.lastTimestamp >= 0) {
            val lost = ((timestamp - rec.lastTimestamp).toDouble() / rec.frameNs).roundToInt() - 1
            if (lost > 0) {
                rec.dropped += lost
                if (rec.gaps.length < 120) rec.gaps.append(" %.2f s ×%d".format((timestamp - rec.firstTimestamp) / 1e9, lost))
            }
        }
        rec.lastTimestamp = timestamp
        if (!rec.preroll) rec.clipFrames++
        val ok = runCatching { egl.makeCurrent(rec.surface) }.isSuccess
        if (!ok) return encoderFailed(rec, "eglMakeCurrent failed")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glViewport(0, 0, rec.recorder.width, rec.recorder.height)
        // Half turns baked in like the RAW path (a front camera is upside down in landscape);
        // the frame's centre band of the image (open gate: all of it).
        val keep = rec.keep
        useProgram(if (rec.bake) 1 else 0, if (rotation == 2) 2 else 0, mirror, zoomed(floatArrayOf(0f, (1f - keep) / 2f, 1f, keep)))
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        EGLExt.eglPresentationTimeANDROID(egl.display, rec.surface, timestamp - rec.originNs)
        val s0 = SystemClock.elapsedRealtimeNanos()
        val swapped = EGL14.eglSwapBuffers(egl.display, rec.surface)
        if (!rec.preroll) rec.slowestSwapMs = maxOf(rec.slowestSwapMs, (SystemClock.elapsedRealtimeNanos() - s0) / 1e6)
        egl.makeCurrent(windowSurface)
        if (!swapped) encoderFailed(rec, "eglSwapBuffers failed") else rec.recorder.frameGiven()
    }

    private fun encoderFailed(rec: Recording, why: String) {
        rec.failed = true
        runCatching {
            egl.makeCurrent(windowSurface)
            egl.destroySurface(rec.surface)
        }
        EventLog.log("ISP recording stopped: the encoder's surface failed ($why)")
        rec.onFailed(why)
    }

    // ---- Probe captures (what the ISP delivers, pixel for pixel) ----

    /**
     * [count] frames' [crop]×[crop] pixels around ([centreX], [centreY]) of the frame as the sampler returns them (Y'CbCr codes with
     * GL_EXT_YUV_target, else the driver's R'G'B'), each as 16-bit triples (value × 65535), their
     * sensor timestamps, and the first frame whole as the HLG signal at [thumbWidth] px (8-bit).
     */
    class Capture(val count: Int, val crop: Int, val thumbWidth: Int, val centreX: Float = 0.5f, val centreY: Float = 0.5f, val onDone: (Capture) -> Unit) {
        val frames = ArrayList<ShortArray>()
        val timestamps = ArrayList<Long>()
        var thumb: Bitmap? = null
        var y2y = false
        var fullRange = false
        var dataSpace = 0
        var error: String? = null
    }

    private var capture: Capture? = null

    fun capture(c: Capture) = post { capture = c }

    private fun takeCapture(c: Capture, timestamp: Long) {
        try {
            c.y2y = y2y
            c.fullRange = isFullRange()
            c.dataSpace = dataSpace
            if (c.frames.isEmpty()) {
                val tw = c.thumbWidth
                val th = tw * height / width
                val bytes = readTarget(GLES30.GL_RGBA8, tw, th, 2, null, GLES30.GL_UNSIGNED_BYTE, 4 * tw * th)
                c.thumb = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(bytes) }
            }
            val n = c.crop
            // The crop's centre as asked, kept inside the frame; whole pixels so nothing is resampled.
            val x0 = (c.centreX * width - n / 2f).roundToInt().coerceIn(0, width - n)
            val y0 = (c.centreY * height - n / 2f).roundToInt().coerceIn(0, height - n)
            val cropBox = floatArrayOf(x0.toFloat() / width, y0.toFloat() / height, n.toFloat() / width, n.toFloat() / height)
            val floats = readTarget(GLES30.GL_RGBA32F, n, n, 3, cropBox, GLES30.GL_FLOAT, 16 * n * n).asFloatBuffer()
            val out = ShortArray(n * n * 3)
            for (i in 0 until n * n) for (k in 0 until 3) out[i * 3 + k] = (floats.get(i * 4 + k).coerceIn(0f, 1f) * 65535f).roundToInt().toShort()
            c.frames += out
            c.timestamps += timestamp
        } catch (e: Exception) {
            c.error = e.message ?: e.javaClass.simpleName
        }
        if (c.frames.size >= c.count || c.error != null) {
            capture = null
            c.onDone(c)
        }
    }

    /** Draws the current frame ([out]: uOut) into a [w]×[h] texture of [format] and reads it back; row 0 = the image's top. */
    private fun readTarget(format: Int, w: Int, h: Int, out: Int, crop: FloatArray?, type: Int, bytes: Int): ByteBuffer {
        val tex = Gl.texture2D(format, w, h, linear = false)
        val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        try {
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "can't render to format 0x%x".format(format) }
            GLES30.glViewport(0, 0, w, h)
            // Rotation 2 + mirror = upside down: GL's row 0 is the bottom, so the read comes back top first.
            useProgram(out, 2, true, crop)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            val buf = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, type, buf)
            Gl.check("ISP capture")
            return buf
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    private fun uploadLut(lut: CubeLut, old: Int = 0): Int {
        if (old != 0) GLES30.glDeleteTextures(1, intArrayOf(old), 0)
        val n = lut.size
        val rgba = FloatArray(n * n * n * 4)
        for (i in 0 until n * n * n) {
            rgba[i * 4] = lut.rgb[i * 3]
            rgba[i * 4 + 1] = lut.rgb[i * 3 + 1]
            rgba[i * 4 + 2] = lut.rgb[i * 3 + 2]
            rgba[i * 4 + 3] = 1f
        }
        val buf = ByteBuffer.allocateDirect(rgba.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(rgba)
        buf.rewind()
        val tex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glTexStorage3D(GLES30.GL_TEXTURE_3D, 1, GLES30.GL_RGBA16F, n, n, n)
        GLES30.glTexSubImage3D(GLES30.GL_TEXTURE_3D, 0, 0, 0, 0, n, n, n, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
        for (p in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_LINEAR)
        for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_TEXTURE_WRAP_R)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES30.GL_CLAMP_TO_EDGE)
        }
        return tex
    }

    companion object {
        private const val TAG = "AuthRec"
        private val FULL = floatArrayOf(0f, 0f, 1f, 1f)
        /** HLG's 18 % grey (signal 0.38, scene light 0.38² / 3) to the log curves' 0.18. */
        const val NOMINAL_GAIN = 0.18f / (0.38f * 0.38f / 3f)

        fun dataSpaceName(d: Int): String {
            val standard = (d shr 16) and 0x3f
            val transfer = (d shr 22) and 0x1f
            val range = (d shr 27) and 7
            return "standard ${when (standard) { 1 -> "BT709"; 6 -> "BT2020"; 10 -> "P3"; else -> "$standard" }}, " +
                "transfer ${when (transfer) { 2 -> "sRGB"; 3 -> "SMPTE170M"; 7 -> "PQ"; 8 -> "HLG"; else -> "$transfer" }}, " +
                "range ${when (range) { 1 -> "full"; 2 -> "limited"; else -> "$range" }}"
        }
    }
}
