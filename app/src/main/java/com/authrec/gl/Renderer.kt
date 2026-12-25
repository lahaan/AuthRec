package com.authrec.gl

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.media.ImageReader
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLES31
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.authrec.EventLog
import com.authrec.camera.FrameMeta
import com.authrec.camera.RawCamera
import com.authrec.camera.TapHold
import com.authrec.camera.SensorInfo
import com.authrec.color.ColorMath
import com.authrec.color.CubeLut
import com.authrec.color.LogProfile
import com.authrec.color.ViewLut
import com.authrec.color.Primaries
import com.authrec.record.Recorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Owns the GL thread: runs the compute pipeline on each RAW frame at full sensor resolution,
 * draws the LUT view to the preview surface and, while recording, the log (or baked LUT) image
 * into the encoder's input surface.
 *
 * Preview-only: frames that arrive while the GPU is busy are skipped so the preview stays live.
 * Recording: every frame is processed in order; a frame is only lost if the camera itself has
 * to drop it, which shows up as a timestamp gap and is counted.
 */
class Renderer(
    private val sensor: SensorInfo,
    private val reader: ImageReader,
    /** The metadata of the capture with this sensor timestamp (or the latest). */
    private val metaSource: (Long) -> FrameMeta?,
    /** Whether the capture result with this sensor timestamp has arrived (see [pending]). */
    private val metaArrived: (Long) -> Boolean,
    /** Log-average linear brightness of the ISP's rendering (NaN if unknown); drives auto gain. */
    private val ispBrightness: () -> Float,
    /** Recordings will be 10-bit: the main EGL config is made for that (see EglCore). */
    private val tenBitSurfaces: Boolean,
    private val onStats: (Stats) -> Unit,
) {
    /** [gpuMs]: thread time per frame (submission + any blocking on the GPU or encoder). */
    /** [viewFps]: preview frames actually drawn per second (fewer than [fps] when the GL thread is behind). */
    data class Stats(val gpuMs: Double, val fps: Double, val meta: FrameMeta?, val droppedWhileRecording: Int,
                     val viewFps: Double)

    /** Settings read on the GL thread each frame; written from the UI thread. */
    /**
     * Whether the GPU can hand the encoder 10-bit frames; false once known otherwise (the
     * activity then records the 8-bit variant). The Xiaomi 12 (Adreno 730, Android 14) has
     * 10-bit window configs but none recordable: 10-bit recording failed at once with "no 10-bit
     * recordable EGL config", and through a non-recordable one the encoder failed on the first
     * frame (2026-10-11).
     */
    @Volatile var tenBitRecording: Boolean = true

    @Volatile var profile: LogProfile = LogProfile.APPLE_LOG
    /**
     * Gain before the log curve, automatic per lens. Phone ISPs expose RAW very differently per
     * lens (Xiaomi 14: main ~2.2 EV under its own rendering, telephoto/front ~0.6 EV), so the
     * auto part matches our brightness to the ISP's rendering of the same moment (+[AUTO_BIAS_EV],
     * fitted against ISP JPEGs in daylight). The log curves keep the sensor's clip point either way.
     */
    @Volatile var exposureOffsetEv: Float = 0f
        private set
    /**
     * What the activity decides about exposure in one go (applyExposure): [offsetEv] is
     * [exposureOffsetEv], and so on by name. One object, taken at the start of each frame, because
     * the parts only make sense together: an EVO step of the sensor arrives as a grant and the
     * digital gain that cancels it, and a frame that got one without the other (the grant is read
     * when the frame starts, the gain when it's drawn, the UI thread writes in between) came out a
     * sixth of a stop darker or brighter than its neighbours (X14, 2026-11-13).
     */
    class Exposure(val offsetEv: Float = 0f, val sensorCompEv: Float = 0f, val aeCompEv: Float = 0f,
                   val evoGrantedEv: Float = 0f, val evoUserEv: Float = 0f, val evoSensorAllowed: Boolean = false)
    @Volatile var exposure = Exposure()
    private fun takeExposure() {
        val x = exposure
        exposureOffsetEv = x.offsetEv
        sensorCompEv = x.sensorCompEv
        aeCompEv = x.aeCompEv
        evoGrantedEv = x.evoGrantedEv
        evoUserEv = x.evoUserEv
        evoSensorAllowed = x.evoSensorAllowed
    }
    /** Holds the auto gain where it is (manual exposure mode). */
    @Volatile var autoGainFrozen: Boolean = false
    /** Log-average linear brightness of the latest RAW frame (green), and the share of near-clipped samples. */
    @Volatile var rawBrightness: Float = Float.NaN
        private set
    @Volatile var rawClipFraction: Float = 0f
        private set
    /** ISO × exposure ns of the frame [rawBrightness] was measured on. */
    @Volatile var rawExposure: Double = Double.NaN
        private set
    /**
     * AE Priority: the exposure (ISO × ns) the picture should look like, or NaN (off). Each frame
     * eases towards it and is evened out by digital gain against that frame's own exposure, so the
     * loop's shutter/ISO changes never show as brightness steps, only as gradual noise changes
     * (owner: Priority was choppy).
     */
    @Volatile var exposureTarget: Double = Double.NaN
    private var shownExposure = Double.NaN
    private var exposureComp = 1f

    /** Auto exposure by the app, for this lens; null: the phone's own. A tapped spot (x, y, 0..1) counts most in it. */
    @Volatile var meter: AutoExposure? = null
        private set
    fun meterByApp(habit: Float) { meter = AutoExposure(GRID_COLS, GRID_ROWS, habit) }
    @Volatile var meterSpot: FloatArray? = null
    /** The exposure (ISO × ns) at which the picture would have the brightness [meter] aims at, the user's EV not in it (NaN: not known yet). */
    @Volatile var meteredExposure = Double.NaN
        private set
    private var meterTurn = 0
    /** How much light there is, on whatever lens ([AutoExposure.light]; NaN: not known yet). */
    @Volatile var light = Float.NaN
        private set
    private val lightMeter by lazy { AutoExposure(GRID_COLS, GRID_ROWS) }

    private fun updateMeter(meta: FrameMeta?, frameExposure: Double, own: Boolean) {
        // A frame that hasn't its own capture result says nothing about its exposure, but some phones' never match.
        if (!own && levelWaited <= 10 || frameExposure.isNaN()) return
        meterTurn++
        val m = meter
        if (m == null) {
            if (meterTurn % 15 == 1) light = lightMeter.light(gridX, gridShade, exposureEv(meta, frameExposure))
        } else if (meterTurn % 3 == 0) {
            meteredExposure = frameExposure * 2.0.pow(m.missing(gridX, gridShade, ownGain(), exposureEv(meta, frameExposure), meterSpot).toDouble())
            light = m.light
        }
    }

    /** The gain this lens has by itself: no EV of the user's, no EVO, nothing on its way. */
    private fun ownGain() = (if (autoGainEv.isNaN()) DEFAULT_GAIN_EV else autoGainEv) - nightCutHere

    /** log2(ISO × ns ÷ f-number²): the f-number belongs to it, it differs between lenses, and on a few phones from frame to frame. */
    private fun exposureEv(meta: FrameMeta?, frameExposure: Double) = if (frameExposure.isNaN()) Float.NaN else
        log2(frameExposure.toFloat()) - (meta?.aperture?.takeIf { it > 0f }?.let { 2f * log2(it) } ?: 0f)

    /**
     * AE compensation asked of the camera, in EV (AE Auto / Locked; 0 in the modes that don't use
     * it). The camera takes a few frames to get there, and how many is its business: the picture
     * is evened out against each frame's own exposure meanwhile ([compLagEv]), so a step of real
     * exposure (EVO's, in the phone's ⅙ or ⅓ stops) shows as a gradual change of noise, never as
     * a brightness step, and a drag of the EV slider no longer jumps and settles.
     */
    @Volatile var aeCompEv = 0f
        private set
    /** The compensation the frames really have so far (NaN: not started), on its way from [compFrom] to [compTo]. */
    private var compShown = Float.NaN
    private var compFrom = 0f
    private var compTo = 0f
    /** ISO × ns of the last frame before the change, and seconds since it. */
    private var compRef = Double.NaN
    private var compSince = 0f
    private var compProgress = 1f
    private var lastFrameExposure = Double.NaN
    /** EV of digital gain standing in for compensation the sensor hasn't delivered yet. */
    @Volatile private var compLagEv = 0f
    private var frameStepEv = 0f
    /** EVO asked for the change of compensation that's about to arrive (not the user's EV slider). */
    private var evoAsked = false
    /**
     * The real exposure EVO has as the frames show it, in EV: every change of ISO × shutter after
     * a request counts as its doing, until the exposure has stood still for a moment (1.2–3 s).
     * Measured, not assumed, because a camera metering a clipped scene moves further than it's
     * asked (X14: asked −1.2, went −2.0, and the picture came out 0.8 EV darker for it,
     * 2026-11-12). The picture is evened out against this ([evoCorrectionEv]), so a step never
     * shows. With no request left it goes back to nothing in a couple of seconds.
     */
    private var evoDelivered = 0f
    /** Seconds since the user's own EV last changed, and the value it had. */
    private var evoUserQuiet = 10f
    /** This frame is the first after a break of half a second or more (a new session). */
    private var frameBreak = false
    private var evoUserSeen = 0f
    private var evoWindow = 0f
    private var evoSinceAsk = 10f
    private var evoStillFrames = 0
    /** EV of digital gain making up the difference between what EVO asked of the sensor and what it got. */
    @Volatile private var evoCorrectionEv = 0f

    private fun updateCompLag(frameExposure: Double, dt: Float) {
        val asked = aeCompEv
        if (compShown.isNaN()) {
            // A new session starts with the compensation in place.
            compShown = asked
            compTo = asked
        } else if (asked != compTo) {
            compFrom = compShown
            compTo = asked
            compRef = lastFrameExposure
            compSince = 0f
            compProgress = 0f
            // EVO's own steps are evened out by what the sensor is measured to do (updateEvo), not here.
            if (evoAsked) compShown = asked
            evoAsked = false
        }
        if (compShown != compTo) {
            compSince += dt
            val span = compTo - compFrom
            var p = 0f
            if (!frameExposure.isNaN() && !compRef.isNaN() && compRef > 0 && abs(span) > 1e-3f) {
                p = (log2((frameExposure / compRef).toFloat()) / span).coerceIn(0f, 1f)
            }
            // A camera at the end of its range never gets there: then cross over slowly instead.
            val t = ((compSince - 0.6f) / 0.8f).coerceIn(0f, 1f)
            compProgress = maxOf(compProgress, p, t * t * (3f - 2f * t))
            compShown = if (compProgress >= 1f) compTo else compFrom + span * compProgress
        }
        compLagEv = compTo - compShown
        // How far this frame's exposure moved from the one before.
        frameStepEv = if (!frameExposure.isNaN() && !lastFrameExposure.isNaN() && lastFrameExposure > 0)
            log2((frameExposure / lastFrameExposure).toFloat()).coerceIn(-3f, 3f) else 0f
        lastFrameExposure = frameExposure
    }

    // ---- Short excursions of the camera's own exposure ----

    /**
     * EV of digital gain holding the picture where it was while the camera's exposure is briefly
     * somewhere else. Phones' AE makes short trips: the X14 shortens the shutter from 1/100 to
     * 1/120 for 4–10 frames every second or two and raises ISO to match, which shows nothing,
     * until ISO is at its limit (3200) and can't: then those frames are 0.26 EV darker, sharply,
     * and back (the owner's clips at dusk, 2026-11-13: "the exposure just goes wonky for
     * literally no reason"; reproduced against a screen fading down, where the 2.6x sits at ISO
     * 3200 and 1/100 over a stop and a half of light).
     *
     * So a change of ISO × shutter of up to [STEADY_MAX] EV is evened out for its first
     * [STEADY_FRAMES] frames (half a second): if the exposure comes back, nothing was seen. If it
     * stays, it was meant, and the picture goes there gently; a larger change is followed at
     * once, quicker the further off it is. Only in AE Auto and Locked (Priority has its own
     * evening, [exposureTarget]), and not while the user's EV or a step of EVO's is on its way
     * to the sensor: those changes are expected and evened out by their own counts.
     */
    @Volatile private var steadyEv = 0f
    /** log2 of the exposure (ISO × ns) the picture is shown as (NaN: not started). */
    private var steadyRef = Float.NaN
    private var steadyHeld = 0

    private fun updateSteady(frameExposure: Double, own: Boolean) {
        if (frameExposure.isNaN() || !exposureTarget.isNaN() || !evoSensorAllowed) {
            steadyRef = Float.NaN
            steadyEv = 0f
            return
        }
        // Another frame's exposure says nothing about this one: as it was.
        if (!own) return
        val e = log2(frameExposure.toFloat())
        if (steadyRef.isNaN() || frameBreak) steadyRef = e
        val off = e - steadyRef
        val expected = evoWindow > 0f || evoUserQuiet < 1f || (!compShown.isNaN() && compShown != compTo)
        when {
            // The change under way has its own evening, so none of it is taken up here (both at once
            // made a blip of the step's size); what was being held is let go over a few frames.
            expected -> {
                steadyRef = e + steadyEv * 0.7f
                steadyHeld = STEADY_FRAMES
            }
            abs(off) < 0.02f -> {
                steadyRef = e
                steadyHeld = 0
            }
            abs(off) <= STEADY_MAX && steadyHeld < STEADY_FRAMES -> steadyHeld++
            else -> {
                steadyRef += off * (abs(off) * 0.6f).coerceIn(0.12f, 0.7f)
                steadyHeld = STEADY_FRAMES
            }
        }
        steadyEv = steadyRef - e
    }

    // ---- EVO: the Exposure Value Optimizer (see Evo) ----

    /** Following the scene, holding (exposure locked, a photo burst under way) or off. */
    @Volatile var evoMode: Evo.Mode = Evo.Mode.OFF
    /** Photo mode: EVO may move several times as fast (Evo.quick). */
    @Volatile var evoQuick = false
    /** How the view shows each scene brightness (Evo.toneOfLook), and the scene brightness a clip keeps as white (Evo.update). */
    @Volatile var evoTone: Evo.Tone = Evo.Tone(FloatArray(89) { (it / 66f).coerceAtMost(1f) })
    @Volatile var evoRecordedWhite = 2f
    /**
     * What of EVO's real-exposure request is in the AE compensation the camera was asked for, in EV
     * (the activity rounds it to the phone's steps and fits it in the range beside the user's EV).
     */
    @Volatile var evoGrantedEv = 0f
        private set
    /** The user's own EV: taken out of what EVO looks at, so their bias stays on top of its choice. */
    @Volatile var evoUserEv = 0f
        private set
    /** EVO may ask for real exposure (AE Auto, kept in Locked). Priority keeps to the user's limits: the view only. */
    @Volatile var evoSensorAllowed = false
        private set
    /** 0 gentle, 1 balanced, 2 strong (Evo.strength). */
    @Volatile var evoStrength = 1
    /** Called on the GL thread when the real exposure EVO asks for changes (EV, whole AE steps). */
    @Volatile var onEvoSensor: ((Float) -> Unit)? = null
    /** For the screen: EVO's shift of the view and of real exposure (EV, as measured), and the share of the picture blown out with and without it. */
    @Volatile var evoViewEv = 0f
        private set
    @Volatile var evoSensorEv = 0f
        private set
    @Volatile var evoBlown = 0f
        private set
    @Volatile var evoBlownWithout = 0f
        private set
    /** The sensor's usable range at this ISO in stops, clip point over read noise (NaN: no frame yet). */
    @Volatile var sensorRangeStops = Float.NaN
        private set
    /** Debug (adb evodump=true): log EVO's averaged measure once, for the desktop simulation. */
    @Volatile var evoDump = false
    /** Debug (adb evodim=0..1): the weight of EVO's midtone guard (Evo.dimWeight); negative = its default. */
    @Volatile var evoDimWeight = -1f
    /** Debug (adb evoverbose=true): log EVO's state twice a second. */
    @Volatile var evoVerbose = false
    /** Debug (adb explog=frames): log every frame's exposure and each part of the gain for that many frames. */
    @Volatile var expLogFrames = 0
    private var expLogPrev = 0L
    /** Debug (adb evostep=EV, with explog): EVO asks this of the sensor and takes it back, every 75 logged frames. */
    @Volatile var evoTestStep = 0f
    private var evoLogged = 0
    private val evo = Evo()
    private val evoMeasure = Evo.Measure()
    private val gridX = FloatArray(GRID_COLS * GRID_ROWS)
    private val gridShade = FloatArray(GRID_COLS * GRID_ROWS)
    private var gridLine = ShortArray(0)

    private fun updateEvo(meta: FrameMeta?, dt: Float) {
        val mode = evoMode
        val noise = meta?.noise?.getOrNull(1)?.takeIf { it > 0f }?.let { sqrt(it) } ?: 0f
        if (meta != null) sensorRangeStops = Evo.rangeStops(noise)
        if (!evoSensorAllowed && (evo.sensorEv != 0f || evoDelivered != 0f)) {
            evo.dropSensor()
            evoDelivered = 0f
            evoWindow = 0f
        }
        // EVO's real exposure as the frames have it.
        evoSinceAsk += dt
        evoStillFrames = if (abs(frameStepEv) > 0.01f) 0 else evoStillFrames + 1
        val userEv = evoUserEv
        if (userEv != evoUserSeen) {
            evoUserSeen = userEv
            evoUserQuiet = 0f
        }
        // A break in the frames (the camera reopened): its AE finds its feet again, which isn't EVO's doing either.
        if (frameBreak) evoUserQuiet = 0f
        evoUserQuiet += dt
        // While the user's own EV is on its way to the sensor the frames can't say whose change is
        // whose: EVO's share is then taken as asked, and it asks nothing new. (Measured through a
        // drag of the EV slider, the user's stops counted as EVO's and the picture was evened out
        // against them: "it started underexposing", owner 2026-11-12.)
        val userMoving = evoUserQuiet < 1f || (!compShown.isNaN() && compShown != compTo)
        if (userMoving) {
            evoWindow = 0f
            evoDelivered = evoGrantedEv
        } else if (evoWindow > 0f) {
            evoDelivered = (evoDelivered + frameStepEv).coerceIn(-3f, 3f)
            // Open while the camera is still on its way (it overshoots and comes back), 3 s at most.
            if ((evoSinceAsk >= 1.2f && evoStillFrames >= 6) || evoSinceAsk >= 3f) evoWindow = 0f
        } else if (evoGrantedEv == 0f) {
            evoDelivered *= kotlin.math.exp(-dt / 2f)
            if (abs(evoDelivered) < 0.005f) evoDelivered = 0f
        }
        // Whatever else moved the exposure meanwhile (a pan into the light, the user's EV), EVO's
        // share is somewhere between nothing (a camera at the end of its range) and well past what
        // was asked (X14: 1.7× in a clipped scene). Kept in there, a wrong count costs the picture
        // no more than the request itself, and is gone when the request is.
        val granted = evoGrantedEv
        val far = if (granted < 0f) min(granted * 2f, granted - 0.5f) else max(granted * 2f, granted + 0.5f)
        evoDelivered = if (granted == 0f) evoDelivered.coerceIn(-0.5f, 0.5f) else evoDelivered.coerceIn(min(far, 0f), max(far, 0f))
        evoCorrectionEv = granted - evoDelivered
        if (meta == null || (mode == Evo.Mode.OFF && evo.viewEv == 0f && evo.sensorEv == 0f)) {
            evoViewEv = evo.viewEv
            evoSensorEv = evoDelivered
            return
        }
        if (mode == Evo.Mode.RUN) evoMeasure.fill(gridX, gridShade, GRID_COLS, GRID_ROWS)
        // The picture's gain without EVO's shift, the user's EV and what's left of the last lens's brightness
        // (levelEv); value × gain has middle grey at 0.18.
        val gain = currentGain() / 2f.pow(evo.viewEv + evoUserEv + levelEv)
        // What the user's EV leaves of the AE compensation range (their EV past it is digital gain).
        val compLo = sensor.evRange.lower * sensor.evStep
        val compHi = sensor.evRange.upper * sensor.evStep
        val userComp = if (compLo <= compHi) userEv.coerceIn(compLo, compHi) else 0f
        val lo = if (evoSensorAllowed) compLo - userComp else 0f
        val hi = if (evoSensorAllowed) compHi - userComp else 0f
        // Brightening is for scenes with light to spare: a dim room stays as dim as the meter and the night limit left it.
        val push = meta.iso * gain < EVO_PUSH_MAX_ISO
        val actual = evoDelivered
        // The last request has shown its effect (the exposure has stopped moving), or isn't going to.
        val settled = !userMoving && ((evoSinceAsk >= 0.3f && evoStillFrames >= 4) || evoSinceAsk >= 1.2f)
        val asked = evo.sensorEv
        evo.strength = evoStrength
        evo.quick = evoQuick
        evo.dimWeight = if (evoDimWeight >= 0f) evoDimWeight else Evo.DIM_WEIGHT
        val tone = evoTone
        evo.update(evoMeasure, gain, tone, evoRecordedWhite, noise, actual, settled, sensor.evStep, lo, hi, push, mode, dt)
        if (evo.sensorEv != asked) {
            evoAsked = true
            evoWindow = 1.2f
            evoSinceAsk = 0f
            evoStillFrames = 0
            onEvoSensor?.invoke(evo.sensorEv)
        }
        if (evoDump) {
            evoDump = false
            android.util.Log.i("AuthRec", "EVOHIST gain=%.4f white=%.4f %s".format(gain, tone.white, evo.dump()))
        }
        if (evoVerbose && ++evoLogged % 15 == 0) android.util.Log.i("AuthRec",
            "EVO view %+.2f (wants %+.2f) sensor %+.2f (wants %+.2f, granted %+.2f, has %+.2f, evened %+.2f) blown %.1f%% -> %.1f%% surfaces %.1f%% sources %.1f%% gain %.2f white %.1f iso %d".format(
                evo.viewEv, evo.viewWanted, evo.sensorEv, evo.sensorWanted, evoGrantedEv, evoDelivered, evoCorrectionEv, evo.blownWithout * 100, evo.blownNow * 100,
                evoMeasure.surfaces * 100, evoMeasure.sources * 100, gain, tone.white, meta.iso))
        evoViewEv = evo.viewEv
        evoSensorEv = evoDelivered
        evoBlown = evo.blownNow
        evoBlownWithout = evo.blownWithout
    }
    /**
     * Share of the image the view shows blown out although the RAW still holds it (more than
     * ~3.5 stops over middle grey after the gain, sensor not clipped): what eDR brings back.
     */
    @Volatile var recoverableClipFraction: Float = 0f
        private set
    /** Region (0..1 image coords: left, top, right, bottom) whose sharpness is measured, or null. */
    @Volatile var sharpnessRegion: FloatArray? = null
    /** Contrast of [sharpnessRegion] in the latest frame (brightness-normalised gradient energy). */
    @Volatile var sharpness: Float = 0f
        private set
    /**
     * What the middle of the picture (RawCamera.MIDDLE) shows, for the autofocus of a lens opened by
     * itself: its detail in coarse blocks, and what noise alone would make of it. Measured on every
     * [middleEvery]th frame (0: not at all).
     */
    class Middle(val timestamp: Long, val detail: Float, val noise: Float)
    @Volatile var middle: Middle? = null
        private set
    @Volatile var middleEvery = 0
    private var middleTurn = 0
    /**
     * With [spotWanted], what [sharpnessRegion] (a tapped spot) shows by coarser measures too: [sharpness], then
     * the detail in blocks of 8×8 pixels and between every other one, there and over twice as wide an area
     * ([measureSpot]). Read before [sharpnessTimestamp], it may be a frame newer, never older.
     */
    @Volatile var spotDetail = FloatArray(SPOT_MEASURES)
        private set
    @Volatile var spotWanted = false
    /**
     * A tapped spot's scene, a few times a second while [sceneWanted] (see TapHold): what the grid of
     * green samples shows, averaged over [SCENE_FRAMES] frames.
     */
    @Volatile var scene: TapHold.Shot? = null
    @Volatile var sceneWanted = false
    private val sceneSums = FloatArray(TapHold.COLS * TapHold.ROWS)
    private var sceneExposure = 0.0
    private var sceneFrames = 0
    /** Sensor timestamp of the frame [sharpness] was measured on. */
    @Volatile var sharpnessTimestamp: Long = 0L
        private set

    /** Frames processed so far; lets callers wait for frames taken after a lens move. */
    @Volatile var frameCounter: Long = 0L
        private set

    /** When the last RAW frame was processed (elapsedRealtime ms); for stall detection. */
    @Volatile var lastFrameMs: Long = 0L
        private set

    /** Current auto gain in EV, for display. */
    @Volatile var autoGainEv: Float = Float.NaN
        private set

    /** The auto gain was measured at EV 0 in AE Auto (or came from such a measurement): worth remembering. */
    @Volatile var autoGainTrusted = false
        private set
    /** Frames the auto gain has followed the scene since this renderer started (or was seeded). */
    private var gainFrames = 0
    private var gainFramesUnfrozen = 0

    /** Starts the auto gain at this lens's remembered value (NaN: none yet) instead of [DEFAULT_GAIN_EV]. */
    fun seedAutoGain(ev: Float) = post {
        if (ev.isNaN() || !autoGainEv.isNaN()) return@post
        autoGainEv = ev
        gainFrames = FIRST_GAIN_FRAMES
        autoGainTrusted = true
    }

    /**
     * Effective ISO (sensor ISO × auto gain) from which the auto gain gives way; 0 = never. Past
     * it, each further stop of amplification lifts the picture only half a stop, so a dim room
     * looks dim and a black subject stays dark: matching the ISP's night-brightened rendering
     * made black fabric mid-grey at ≈ISO 29000 (owner, 2026-10-15). Off in Manual, where the
     * user's ISO and shutter set the brightness.
     */
    @Volatile var nightKneeIso: Float = NIGHT_KNEE_ISO
    @Volatile var nightLimit: Boolean = true
    /**
     * The user's EV that went into sensor exposure (AE compensation, Priority's target): taken
     * out of the ISO the night limit looks at, or it would take back half of every +EV at night.
     */
    @Volatile var sensorCompEv: Float = 0f
        private set
    /** EV the night limit currently takes off the auto gain (eased, see [updateNightCut]). */
    @Volatile private var nightCut = 0f
    /** What it is on its way to: this frame's. */
    private var nightCutHere = 0f
    private var nightCutStarted = false

    /**
     * The night limit goes by how dark the scene is, which is ISO × shutter, not ISO alone: the
     * ISO the frame would have had at 1/50 s ([NIGHT_REF_NS], where phones sit in a dim room).
     * By ISO alone the picture changed with how the camera's AE splits the same exposure: the
     * X14's 2.6x goes from 1/50 at ISO 900 to 1/100 at ISO 1600 and back around one light level
     * (a sixth of a stop of compensation is enough to tip it), and each time the picture went
     * 0.4 EV darker or brighter over the next second (2026-11-13; the owner: "it just going back
     * and forth not knowing what exposure to use").
     */
    private fun updateNightCut(meta: FrameMeta?) {
        val auto = if (autoGainEv.isNaN()) DEFAULT_GAIN_EV else autoGainEv
        val knee = nightKneeIso
        if (meta == null || meta.iso <= 0) return
        // (As the picture is shown: a short trip of the exposure that's evened out isn't a darker scene.)
        val iso = (if (meta.exposureNs > 0) meta.iso * (meta.exposureNs.toFloat() / NIGHT_REF_NS) else meta.iso.toFloat()) * 2f.pow(steadyEv)
        val target = if (!nightLimit || knee <= 0f) 0f else
            // (Of EVO's part of the compensation, what the sensor really did: a camera at its ISO
            // limit ignores a step, and the night limit mustn't react to one that changed nothing.)
            (log2(iso * 2f.pow(auto - (sensorCompEv - evoCorrectionEv)) / knee) * (1f - NIGHT_SLOPE)).coerceAtLeast(0f)
        nightCutHere = target
        // ~0.4 s to follow, so ISO steps (Priority's, the ISP's) don't show as brightness steps;
        // a new lens starts where it belongs rather than bright and fading down.
        nightCut = if (nightCutStarted) nightCut + (target - nightCut) * 0.08f else target
        nightCutStarted = true
    }

    /** All digital gain before the log curve, in EV (auto gain or its default after the night limit, plus the user's). */
    val totalGainEv: Float get() = (if (autoGainEv.isNaN()) DEFAULT_GAIN_EV else autoGainEv) - nightCut + exposureOffsetEv + compLagEv +
        evoViewEv + evoCorrectionEv + steadyEv + levelEv

    // ---- The picture's brightness over a lens change (see LevelHandover) ----

    /** EV of digital gain that keeps the brightness of the lens before this one, on its way to nothing. */
    @Volatile private var levelEv = 0f
    private var levelling: LevelHandover? = null
    private var onLevelMeasured: ((Float) -> Unit)? = null
    /** The last frame that had its own capture result (where there are any): its exposure and level (all gain added), its user EV and noise. */
    private var leftExposure = Float.NaN
    private var leftLevel = Float.NaN
    private var leftGain = 0f
    /** Frames since the camera's exposure last moved. */
    private var stillFrames = 0
    private var leftUserEv = 0f
    private var leftMs = 0L
    /** One of the last [KEEP_EVERY] frames as the next lens's are compared with it: how bright the picture was ([sampleShown]), at which exposure, how noisy. */
    private val leftShown = FloatArray(GRID_COLS * GRID_ROWS)
    private var leftShownExposure = Float.NaN
    private var leftNoise: FloatArray? = null
    private var keepTurn = 0
    /** The same of the frame at hand, while it's being compared. */
    private val shownHere = FloatArray(GRID_COLS * GRID_ROWS)
    /** Frames in a row without their own capture result, and the time since the last that counted for a hand-over (s). */
    private var levelWaited = 0
    private var levelDt = 0f
    /** When the last frame went through [updateLevel]. */
    private var levelMs = 0L

    /**
     * What this lens showed last, for the next lens's renderer to start from ([startFrom]); null
     * before its first frame. Once [release] has returned: the GL thread is through with it all then.
     */
    fun level(lens: String, equivMm: Float): LevelHandover.Level? {
        if (leftLevel.isNaN()) return null
        return LevelHandover.Level(lens, equivMm, leftLevel, leftExposure, leftUserEv, leftShown, GRID_COLS, GRID_ROWS, leftShownExposure, leftNoise, leftMs)
    }

    /**
     * How many EV above [AutoExposure]'s line the phone's own exposure left the picture on this lens, for the
     * lens the app exposes itself (NaN: it hadn't settled, or wasn't left alone). Once [release] has returned.
     */
    fun exposureHabit(): Float = if (meter != null || autoGainFrozen || !autoGainTrusted || leftLevel.isNaN() || stillFrames < 15) Float.NaN
        else AutoExposure(GRID_COLS, GRID_ROWS).habit(gridX, gridShade, leftGain, leftExposure)

    /**
     * Before this lens's first frame: it takes over from [from] with a picture as bright. [ratio]:
     * its focal length against that lens's; [known]: how much more exposure it needs than that one
     * for the same brightness, if measured before (NaN: not), and [onMeasured] gets that (GL thread).
     * [inClip]: a clip goes on with it.
     */
    fun startFrom(from: LevelHandover.Level, ratio: Float, known: Float, inClip: Boolean, onMeasured: (Float) -> Unit) = post {
        levelling = LevelHandover(from, ratio, known, if (inClip) LevelHandover.EASE_CLIP else LevelHandover.EASE_VIEW)
        levelDt = 0f
        onLevelMeasured = onMeasured
    }

    private fun updateLevel(image: Image, meta: FrameMeta?, frameExposure: Double, own: Boolean, dt: Float) {
        // The app was left and came back: the light it left is no measure any more (and with exposure locked it would stay one).
        val now = SystemClock.elapsedRealtime()
        if (levelMs != 0L && now - levelMs > LevelHandover.TOO_OLD_MS) {
            levelling = null
            levelEv = 0f
        }
        levelMs = now
        val exposure = exposureEv(meta, frameExposure)
        val h = levelling
        // A photo's burst is developed once, at its first frame's exposure: the gain stays what it was at that one.
        val burst = photo?.let { it.taken > 0 && !it.done } == true
        // A result that isn't this frame's would put its brightness off by a step; but some phones' never match.
        levelWaited = if (own) 0 else levelWaited + 1
        val counts = own || levelWaited > 10
        if (!burst) levelDt += dt
        if (h != null && !burst && (counts || h.seconds == 0f)) {
            if (h.seconds == 0f && now - h.leftMs > LevelHandover.TOO_OLD_MS) levelling = null
            else {
                val was = h.phase
                val gain = totalGainEv - levelEv + log2(exposureComp)
                val shown = if (meta != null && h.measuring) shownHere.also { sampleShown(image, meta, it) } else null
                levelEv = h.frame(exposure, gain, evoUserEv, shown, meta?.noise, levelHeld, levelDt)
                if (was == LevelHandover.Phase.HOLD && h.phase == LevelHandover.Phase.EASE) {
                    h.worthRemembering().takeIf { !it.isNaN() }?.let { onLevelMeasured?.invoke(it) }
                    EventLog.log("Brightness from ${h.lens} to $pacingLabel: %+.2f EV of exposure apart (%d frames, ±%.2f), held %.1f s, own level %+.2f EV away"
                        .format(h.difference, h.frames, h.error, h.seconds, h.offAtStart))
                }
                if (h.phase == LevelHandover.Phase.DONE) levelling = null
            }
            levelDt = 0f
        }
        exposureRoom = if (levelling == null) Float.POSITIVE_INFINITY else max(0f, totalGainEv + log2(exposureComp))
        if (counts && !exposure.isNaN()) {
            leftExposure = exposure
            leftLevel = exposure + totalGainEv + log2(exposureComp)
            leftGain = ownGain()
            stillFrames = if (abs(frameStepEv) < 0.03f) stillFrames + 1 else 0
            leftUserEv = evoUserEv
            leftMs = now
            if (meta != null && keepTurn++ % KEEP_EVERY == 0) {
                sampleShown(image, meta, leftShown)
                leftShownExposure = exposure
                leftNoise = meta.noise
            }
        }
    }
    /** Exposure is locked: so is a brightness taken over from another lens. */
    @Volatile var levelHeld = false
    /**
     * By how many EV the camera's exposure can go up without the picture getting brighter than it's meant to be
     * while a brightness is handed over: by the gain there is (which can't go under 0 EV, or what the sensor
     * clipped would turn grey). Else without end.
     */
    @Volatile var exposureRoom = Float.POSITIVE_INFINITY
        private set

    // ---- The colours over a lens's first moments ----

    /** The colour matrix frames are developed with instead of their own until [easeMatrix] is through, and the one it's on its way to: a photo's. */
    private var easedMatrix: DoubleArray? = null
    private var easingTo: DoubleArray? = null
    /** For how long this lens has been delivering, up to [MATRIX_EASED_S]. */
    private var matrixSeconds = 0f

    /**
     * Keeps the phone's colour matrix from jumping while a lens comes up. The X14's telephoto starts with
     * one and has another from its fourth frame on, by both ways to it: in the owner's purple light the
     * picture was pale for 0.1 s after a lens change, then saturated and 0.45 EV darker in one step, in
     * clips too (2026-12-22). Now it goes over within half a second. After that every frame has its own.
     */
    private fun easeMatrix(meta: FrameMeta?, dt: Float) {
        if (frameBreak) {
            easedMatrix = null
            easingTo = null
            matrixSeconds = 0f
        }
        if (matrixSeconds >= MATRIX_EASED_S || !matrixEased) {
            easedMatrix = null
            easingTo = null
            return
        }
        val to = meta?.ccm ?: return
        easingTo = to
        easedMatrix = easedMatrix?.let { from -> DoubleArray(9) { from[it] + (to[it] - from[it]) * (1 - exp(-dt / MATRIX_EASE_S)) } } ?: to
        matrixSeconds += dt
    }
    /** Debug (adb levelmatch=false): every frame has the phone's matrix from the first on, as before. */
    @Volatile var matrixEased = true

    @Volatile var lutStrength: Float = 1f
    /**
     * Tone balance of the view, -1..1 each (see PipelineShaders.finish `balanceTone`): pulls the
     * highlights down / lifts the shadows before the look or LUT. The recorded log never gets it.
     */
    @Volatile var toneHighlights: Float = 0f
    @Volatile var toneShadows: Float = 0f
    /**
     * The user's white balance trim on top of the ISP's (gains for R, G, G, B; see
     * CameraActivity.setWbShift). Part of development like the ISP's own gains, so the log gets it too.
     */
    @Volatile var wbShift: FloatArray = floatArrayOf(1f, 1f, 1f, 1f)
    @Volatile var saturation: Float = 1f
    @Volatile var vibrance: Float = 0f
    /** 2×2 superpixel output at half resolution instead of demosaiced full resolution. */
    @Volatile var superpixel: Boolean = false
    /**
     * Full-resolution processing for the preview too. Off by default: the preview area is ~1600 px
     * wide, so between recordings the cheap superpixel path (about a quarter of the GPU work) looks
     * the same and keeps the phone cooler; recording always runs at the recorded resolution.
     */
    @Volatile var previewFullRes: Boolean = false
    /** 0 off, 1 fix defect pixels, 2 + temporal colour NR, 3 + stronger temporal colour NR. */
    @Volatile var cleanup: Int = 2
    /**
     * Colour NR's Fast variant (PipelineShaders.fastNr: per pixel, ~0.5.0's cost) instead of
     * Quality (the neighbourhood clamp, ~7 ms more per 4K frame on the X14).
     */
    @Volatile var nrFast: Boolean = false

    /**
     * Called (on the GL thread) when colour NR is switched off for the current recording because
     * frames took longer than the frame interval; the argument says why, for the event log.
     */
    @Volatile var onNrShed: ((String) -> Unit)? = null
    /** Called (on the GL thread) when colour NR's Quality turns out too much for this phone ([qualityTooMuch]); why, for the event log. */
    @Volatile var onNrLighter: ((String) -> Unit)? = null

    /**
     * [cleanup] as the pipeline runs it: without colour NR once a recording had to shed it. Photo
     * mode's viewfinder (and a photo's burst) has the pixel fix only, which the burst's merge
     * needs; colour NR runs once on the merged photo (owner: NR after, a lighter viewfinder).
     */
    private fun activeCleanup() = when {
        // A photo's own colour NR comes after its develop pass ([photoNr]); the video one only for comparison.
        photo?.final == true -> if (debugPhotoNrOld) 2 else 1
        photoMode || photo != null -> 1
        comparing -> if (comparingNr) frameCleanup else minOf(frameCleanup, 1)
        recording?.nrShed == true -> minOf(frameCleanup, 1)
        else -> frameCleanup
    }

    /** Colour NR's Fast variant runs now ([nrFast]); a photo always gets Quality. */
    private fun fastNr() = frameFast && photo == null
    /** [cleanup] and [nrFast] as they were when this frame began, or the clip: a frame's passes have to agree on them (each kind of colour NR keeps its own history). */
    private var frameCleanup = 0
    private var frameFast = false
    private fun readNr() {
        frameCleanup = cleanup
        frameFast = nrFast || qualityTooMuch
    }
    /** Colour NR as it runs now: 0 none, 1 Quality, 2 Fast. */
    private fun nrNow() = if (activeCleanup() < 2) 0 else if (fastNr()) 2 else 1

    /** Photo mode (the viewfinder's settings, see [activeCleanup]). */
    @Volatile var photoMode = false
    /**
     * Texture, Clarity and Dehaze, −1..1 (PipelineShaders.photoFinish), part of the view like the
     * look: on the viewfinder, photos and recordings with the look baked in, while [dialsActive]
     * (Pro and Photo; Simple stays plain).
     */
    @Volatile var photoTexture = 0f
    @Volatile var photoClarity = 0f
    @Volatile var photoDehaze = 0f
    @Volatile var dialsActive = false
    private fun finishOn() = dialsActive && (photoTexture != 0f || photoClarity != 0f || photoDehaze != 0f)

    /** Red focus-peaking overlay on the preview (never recorded). */
    @Volatile var peaking: Boolean = false
    /**
     * Share of the image's height a cropped frame keeps (16:9 from 4:3 = 0.75; 1 = open gate): the
     * preview darkens the rest so the framing shows while what's coming in stays visible.
     */
    @Volatile var frameCrop: Float = 1f
    /** The viewfinder fills the screen with the recorded frame instead of fitting the whole image ([place]). */
    @Volatile var viewFill = false
    /**
     * Digital zoom, 1 = the whole frame: the middle 1/zoom of the developed image, shown, recorded
     * and photographed alike (a crop scaled to the output: past the point where the crop has fewer
     * pixels than the output it is an enlargement). [zoomTarget] is what the user asked for;
     * [zoom] follows it over ~0.1 s so a pinch or a jump between steps never shows as a step.
     */
    @Volatile var zoomTarget: Float = 1f
    @Volatile var zoom: Float = 1f
        private set
    /** Sets the zoom at once (a lens that takes over at a matching field of view mustn't ease into it). */
    fun jumpZoom(z: Float) {
        zoomTarget = z
        zoom = z
    }

    private fun easeZoom(dt: Float) {
        val to = zoomTarget.coerceIn(1f, 16f)
        val z = zoom
        if (z == to) return
        val next = z * (to / z).pow(1f - kotlin.math.exp(-dt / 0.09f))
        zoom = if (abs(next / to - 1f) < 0.002f) to else next
    }

    /** [crop] (x, y, width, height; null = all) narrowed to its middle 1/[zoom]. */
    /**
     * adb recshake=px: the recorded frame wanders by up to that many pixels, as a hand-held lens
     * does (a slow sway and a faster tremble), so a phone on a stand gives the encoder the moving
     * picture it gets in the field. The frame is drawn 4 % closer to have the room.
     */
    private fun shaken(crop: FloatArray?, rec: Recording, timestampNs: Long): FloatArray? {
        val px = debugShakePx
        if (px <= 0) return crop
        val c = crop ?: floatArrayOf(0f, 0f, 1f, 1f)
        val t = timestampNs / 1e9
        val amp = minOf(px.toFloat() / rec.outW, 0.02f)
        val dx = amp * (0.7 * Math.sin(2 * Math.PI * 1.3 * t) + 0.3 * Math.sin(2 * Math.PI * 7.1 * t + 1.0)).toFloat()
        val dy = amp * (0.7 * Math.sin(2 * Math.PI * 0.9 * t + 2.0) + 0.3 * Math.sin(2 * Math.PI * 8.3 * t)).toFloat()
        return floatArrayOf(c[0] + c[2] * (0.02f + dx), c[1] + c[3] * (0.02f + dy), c[2] * 0.96f, c[3] * 0.96f)
    }

    private fun zoomed(crop: FloatArray?): FloatArray? {
        val z = zoom
        if (z <= 1.0005f) return crop
        val c = crop ?: FULL_FRAME
        return floatArrayOf(c[0] + c[2] * (1f - 1f / z) / 2f, c[1] + c[3] * (1f - 1f / z) / 2f, c[2] / z, c[3] / z)
    }
    /**
     * Glass controls over the preview: drawn with a blurred copy of it behind them (see
     * [GlassBackdrop]). New shapes are drawn at once, over the frame the screen shows
     * ([redrawGlass]), not with the next camera frame.
     */
    @Volatile var glassRects: List<GlassRect> = emptyList()
        set(value) {
            field = value
            if (glassQueued.compareAndSet(false, true)) post { glassQueued.set(false); redrawGlass() }
        }
    private val glassQueued = AtomicBoolean(false)
    /** The shapes the screen shows now; null: nothing drawn on this surface yet. */
    private var drawnRects: List<GlassRect>? = null
    private var redrawNs = 0L
    private var redraws = 0
    private var redrawAsked = 0

    /**
     * The screen again with the frame it shows and the shapes as they are now. The views (a
     * panel's text, tint and rim) change at the screen's rate, the image at the camera's (30 a
     * second, 12 in the dark): drawn only with the image, a panel's frost arrived a camera frame
     * after its rows, and a control just hidden left its glass behind as long (owner, 2026-12-21:
     * "only when opening, it fixes it quickly by 'itself'"). Nothing is developed again: the
     * frame's textures and the blurred copy are the ones the last draw made. The shapes are
     * handed over at most once a screen frame, and only when they changed, so this runs while a
     * panel opens or closes or a control moves, and not at rest. While recording the encoder
     * comes first: only with no frame waiting, and not more often than the camera's frames.
     */
    private fun redrawGlass() {
        val timed = glassTiming
        if (timed && ++redrawAsked == 20) {
            // Debug (adb glasstiming): of the last 20 times the shapes changed, how many were drawn at once and what one cost.
            android.util.Log.i("AuthRec", "glass redraw between frames: %d of 20 drawn, %.2f ms each".format(redraws, if (redraws > 0) redrawNs / redraws / 1e6 else 0.0))
            redrawAsked = 0
            redraws = 0
            redrawNs = 0
        }
        if (windowSurface == EGL14.EGL_NO_SURFACE || drawnRects == null || glassRects === drawnRects) return
        if (knockNow and 16 != 0 || EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) != windowSurface) return
        if (recording != null && (pending.isNotEmpty() || frameQueued.get() ||
                SystemClock.elapsedRealtimeNanos() - lastViewNs < PREVIEW_FRAME_NS)) return
        val t0 = if (timed) { GLES30.glFinish(); SystemClock.elapsedRealtimeNanos() } else 0L
        drawToScreen(again = true)
        egl.swapWindow()
        if (recording != null) lastViewNs = SystemClock.elapsedRealtimeNanos()
        if (timed) {
            GLES30.glFinish()
            redrawNs += SystemClock.elapsedRealtimeNanos() - t0
            redraws++
        }
    }
    /**
     * Debug (adb pipetiming=true): glFinish after every stage of [processFrame] and log the
     * average time of each, so the GPU's share of each pass shows. Slows everything down a little.
     */
    @Volatile var pipeTiming = false
    /**
     * Debug (adb pipefinish=false, with pipetiming): the stages timed as the GL thread spends
     * them, without the glFinish: where the thread itself waits (an upload, the encoder's
     * hand-over), which the GPU's share per pass doesn't show.
     */
    @Volatile var pipeFinish = true
    /**
     * Debug (adb knock=N): parts of a frame's GPU work left out, to see what each costs at the
     * clock the governor really runs (the picture is garbage, the rest of the load is real).
     * Bits: 1 the RAW upload (the last frame stays), 2 the prep pass, 4 the encoder draw reads
     * a 1×1 texture, 8 the develop pass, 16 the viewfinder's draw, 32 the develop pass's log
     * goes to a 1×1 image (its writes fall away), 64 the viewfinder's picture isn't made from the
     * log (recording log: the screen draws the last one), 128 nothing is drawn for the encoder (a
     * gap in the clip), 256 the encoder's frame is handed over without being drawn; with the dials
     * baked in 512 their pyramid and 1024 their last pass (the long way; the short one draws that into the encoder's
     * surface: 4). 2048 sends a full-size clip's frames the long way (see [QuadPath]), 4096 has the
     * RAW copied for the short one ([takeRaw]): "0,2048,0,2048" compares the two. With [knockCycle] (adb knockcycle=true) a
     * recording walks through [knockOrder] (adb knockorder="0,63,191"), [KNOCK_NS] each, and logs when each began: one
     * clip, one process, one temperature for all of them.
     */
    @Volatile var knock = 0
    @Volatile var knockCycle = false
    @Volatile var knockOrder: IntArray = KNOCK_ORDER
    private var knockStartNs = 0L
    private var knockIndex = -1
    private var knockNow = 0
    private var knockTex = 0

    private fun pickKnock() {
        if (!knockCycle) { knockNow = knock; knockStartNs = 0L; knockIndex = -1; knockFrom = null; return }
        val rec = recording
        if (rec == null || rec.preroll) { knockNow = 0; knockStartNs = 0L; knockIndex = -1; knockFrom = null; return }
        val now = SystemClock.elapsedRealtimeNanos()
        if (knockStartNs == 0L) knockStartNs = now
        val i = ((now - knockStartNs) / KNOCK_NS).toInt()
        val order = knockOrder
        knockNow = order.getOrElse(i) { 0 }
        if (i != knockIndex) {
            // The step that ended, as this thread saw it (all but its first second: the clock settles).
            val was = knockFrom
            if (was != null && rec.clipFrames > was.frames) {
                val n = rec.clipFrames - was.frames
                val ms = DoubleArray(6) { (rec.stageNs[it] - was.stageNs[it]) / 1e6 / n }
                android.util.Log.i("AuthRec", "knocked %d step %d: %d frames, %.1f ms each (sums %.1f, upload %.1f, passes %.1f, encoder %.1f), %d lost, %d waiting, %d the short way".format(
                    was.knock, knockIndex, n, (rec.clipMs - was.ms) / n, ms[0], ms[1], ms[2] + ms[3] + ms[4], ms[5], rec.dropped - was.lost, pending.size, rec.quadFrames - was.quads))
            }
            knockFrom = null
            knockIndex = i
            android.util.Log.i("AuthRec", "knock %d step %d at %.3f s".format(if (i < order.size) knockNow else -1, i, now / 1e9))
        } else if (knockFrom == null && now - knockStartNs - i * KNOCK_NS > 1_000_000_000L) {
            knockFrom = KnockMark(knockNow, rec.clipFrames, rec.clipMs, rec.stageNs.clone(), rec.dropped, rec.quadFrames)
        }
    }

    private class KnockMark(val knock: Int, val frames: Int, val ms: Double, val stageNs: LongArray, val lost: Int, val quads: Int)
    private var knockFrom: KnockMark? = null

    private val stageNs = LongArray(7)
    private var stageFrames = 0
    private var stageMark = 0L

    private fun stage(i: Int) {
        val rec = recording
        if (!pipeTiming && rec == null) return
        if (pipeTiming && pipeFinish) GLES30.glFinish()
        val now = SystemClock.elapsedRealtimeNanos()
        if (i >= 0) {
            if (pipeTiming) stageNs[i] += now - stageMark
            // A clip's own sums for the event log (no glFinish: the thread's time as it was spent).
            if (rec != null && !rec.preroll && !rec.recorder.pauses.paused) rec.stageNs[i] += now - stageMark
        }
        stageMark = now
    }

    private fun logStages() {
        if (!pipeTiming || ++stageFrames < 60) return
        val t = developTarget()
        android.util.Log.i("AuthRec", if (quadFrame || quadSuper) "the short way" else "the long way")
        android.util.Log.i("AuthRec", "pipeline %s%s%s%s: CPU reads %.1f, upload %.1f, prep %.1f, change test %.1f, develop %.1f, encode %.1f (hand-over %.1f of it) ms".format(
            when (t.program) {
                superpixelProgram, fastSuperpixelProgram -> "superpixel"
                halfPrograms[0], halfPrograms[1] -> "superpixel from quads"
                scaledProgram, fastScaledProgram -> "scaled ${t.width}x${t.height}"
                else -> "full size"
            } + if (fastNr()) " (fast NR)" else "",
            if (recording != null) " recording" else "",
            if (activeCleanup() >= 2) " colour NR" else "",
            if (pipeFinish) "" else ", thread time",
            *intArrayOf(0, 1, 2, 4, 3, 5, 6).map { stageNs[it] / 60 / 1e6 }.toTypedArray()))
        stageNs.fill(0)
        stageFrames = 0
    }

    /** Debug: log what the glass backdrop costs (adb glasstiming=true). */
    @Volatile var glassTiming = false
    private var backdrop: GlassBackdrop? = null
    /**
     * The log encoding the current LUT expects, when it isn't ours: the view converts to it before
     * the lookup (the recorded log stays in [profile]). null = apply the LUT to our log as is.
     */
    @Volatile var lutInput: LogProfile? = null
    @Volatile private var pendingLut: CubeLut? = null
    @Volatile private var lutEnabled = false

    // Video priority: the thread uploads, develops and hands every frame to the encoder, and at
    // the default it was scheduled like any background worker (X14: a warm phone's 4K frames took
    // 21–28 ms of it, most of that its own CPU work: the upload and the exposure sums).
    private val thread = HandlerThread("gl", android.os.Process.THREAD_PRIORITY_VIDEO).apply { start() }
    private val handler = Handler(thread.looper)
    private val frameQueued = AtomicBoolean(false)
    /** Show the image left-right mirrored (selfie style); recordings keep what was set at their start. */
    @Volatile var mirror = false
    /**
     * Set on the GL thread by [release]. The camera keeps delivering frames until it's closed after
     * us, and a frame queued behind the teardown crashed on the destroyed context (EGL_BAD_CONTEXT
     * on a 2.6x → 1x switch, which replaces the renderer: another RAW size).
     */
    /** Set on the GL thread as [release] begins there: nothing posted before it runs any more. */
    @Volatile var released = false
        private set

    private lateinit var egl: EglCore
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var viewW = 0
    private var viewH = 0
    private var rotation = 0

    private val w = sensor.size.width
    private val h = sensor.size.height
    private var rawTex = 0
    private var linearTex = 0
    private var viewTex = 0
    private var logTex = 0
    private var spViewTex = 0
    private var spLogTex = 0
    /** A recording's scaled develop target (0 when none), [scW]×[scH]. */
    private var scViewTex = 0
    private var scLogTex = 0
    private var scW = 0
    private var scH = 0
    private var scaledProgram = 0

    /** Where the develop pass writes this frame, and with which program. */
    private class DevelopTarget(val program: Int, val view: Int, val log: Int, val width: Int, val height: Int)

    private fun developTarget(): DevelopTarget {
        val fast = fastNr()
        if (fast) needFast()
        return when {
            photoGreenTex != 0 -> DevelopTarget(photoDevelopProgram, viewTex, logTex, w, h)
            activeSuperpixel() -> DevelopTarget(if (quadHalf) halfNow else if (fast) fastSuperpixelProgram else superpixelProgram, spViewTex, spLogTex, w / 2, h / 2)
            recording?.scaled == true && scViewTex != 0 -> DevelopTarget(if (fast) fastScaledProgram else scaledProgram, scViewTex, scLogTex, scW, scH)
            else -> DevelopTarget(if (fast) fastDevelopProgram else developProgram, viewTex, logTex, w, h)
        }
    }
    private var fastDevelopProgram = 0
    private var fastSuperpixelProgram = 0
    private var fastScaledProgram = 0

    /** Fast's programs, compiled when it's first chosen: three more large shaders at every renderer start for a setting most leave alone would slow lens switches. */
    private fun needFast() {
        if (fastDevelopProgram != 0) return
        fastDevelopProgram = Gl.computeProgram(PipelineShaders.developFast)
        fastSuperpixelProgram = Gl.computeProgram(PipelineShaders.developSuperpixelFast)
        fastScaledProgram = Gl.computeProgram(PipelineShaders.developScaledFast)
    }

    private fun releaseScaled() {
        if (scViewTex == 0) return
        GLES30.glDeleteTextures(2, intArrayOf(scViewTex, scLogTex), 0)
        scViewTex = 0
        scLogTex = 0
    }
    private var shadingTex = 0
    private var lutTex = 0
    private var lutSize = 0
    private var shadingDims = 0 to 0
    private var prepProgram = 0
    private var prepFixProgram = 0
    private var developProgram = 0
    private var coarseProgram = 0
    private var changeProgram = 0
    private var superpixelProgram = 0
    private var displayProgram = 0

    private var recording: Recording? = null

    internal class Recording(
        val recorder: Recorder,
        val bakeLut: Boolean,
        val superpixel: Boolean,
        val quarterTurns: Int,
        /** Encoder frame size and the part of the image (texture x, y, width, height) it shows. */
        val outW: Int,
        val outH: Int,
        val crop: FloatArray,
        val context: EGLContext,
        val surface: EGLSurface,
        val frameNs: Long,
        val mirror: Boolean,
        /** The develop pass writes at the encoder's size (see PipelineShaders.scaledMain). */
        val scaled: Boolean,
        /** On the GL thread when the encoder's surface stops taking frames. */
        val onFailed: (String) -> Unit,
        /** [context] is a second context made for this recording (else it's the main one). */
        val ownContext: Boolean,
    ) {
        /** The encoder surface failed: nothing more is drawn into it (and it's already destroyed). */
        var failed = false
        /** Frames go to the encoder but don't count yet (see Recorder.commit). */
        @Volatile var preroll = true
        var commitPending = false
        var prerollSlowestMs = 0.0
        /** Sensor time of the first frame given to the encoder (its pts 0, also the audio's origin). */
        var originNs = -1L
        /** Sensor time of the clip's first frame (the commit); lost frames and timing count from it. */
        var firstTimestamp = -1L
        var lastTimestamp = -1L
        var dropped = 0
        // Where time went, for the drops some clips start with (see timingSummary).
        var slowestFrameMs = 0.0
        var slowestFrameAt = 0.0
        var slowestSwapMs = 0.0
        val gaps = StringBuilder()
        /** Colour NR switched off for the rest of this clip: the GPU couldn't keep up with it. */
        @Volatile var nrShed = false
        /** The last [BUDGET_WINDOW] frames' times (ms), to tell lasting slowness from a hiccup. */
        val recentMs = DoubleArray(BUDGET_WINDOW)
        var timedFrames = 0
        /** Frames lost during the pre-roll once past its first BUDGET_SKIP frames (GPU clocking up). */
        var prerollLost = 0
        var prerollFrames = 0
        var prerollLastTs = -1L
        /** Frames lost after the clip's first second (its start can stall whatever runs). */
        var droppedSettled = 0
        /** Time paused before the frames now being recorded (see Recorder.pauses). */
        var shiftNs = 0L
        /**
         * The last frame recorded: its time in the clip, and when it went to the encoder
         * (elapsedRealtimeNanos). Unlike [lastTimestamp] these last through pauses and lens changes.
         */
        var lastInClip = -1L
        var lastWallNs = 0L
        /** Taken off another lens then (elapsedRealtimeNanos), and no frame of this one's seen yet ([setClock]). */
        var takenOverNs = 0L
        /** Taken off another lens, and no frame of this one's recorded yet. */
        var carriesOn = false
        /** Another lens began this clip. */
        var lensChanged = false
        /** This lens's sensor clock minus the clip's first lens's (0 when both run on the phone's boot time). */
        var clockOffsetNs = 0L
        /** The clip's frames, how many preview frames were drawn meanwhile (a choppy viewfinder shows here), and their total time on this thread. */
        var clipFrames = 0
        /** Those that went the short way ([QuadPath]). */
        var quadFrames = 0
        var viewFrames = 0
        var clipMs = 0.0
        /** Where [clipMs] went, by [stage]; and how much of it the GL thread itself was computing. */
        val stageNs = LongArray(6)
        var clipCpuNs = 0L
        /** Frames this thread let go undeveloped to keep the camera supplied (see fillPending). */
        var skipped = 0

        // What the exposure did, for clips whose brightness jumps (see exposureSummary).
        var isoLow = 0
        var isoHigh = 0
        var nsLow = 0L
        var nsHigh = 0L
        var foreignMeta = 0
        var exposureSteps = 0
        val exposureStepsAt = StringBuilder()
        var jumps = 0
        val jumpsAt = StringBuilder()
        private var lastShown = Float.NaN

        /**
         * One frame of the clip: its ISO and shutter ([own]: from its own capture result), how far
         * its exposure moved from the frame before ([stepEv]) and how bright it comes out
         * ([shownEv]: log2 of the RAW's average after all gain).
         */
        fun noteExposure(timestamp: Long, iso: Int, ns: Long, own: Boolean, stepEv: Float, shownEv: Float) {
            val at = (timestamp - firstTimestamp) / 1e9
            if (!own) foreignMeta++
            if (iso > 0 && ns > 0) {
                isoLow = if (isoLow == 0) iso else minOf(isoLow, iso)
                isoHigh = maxOf(isoHigh, iso)
                nsLow = if (nsLow == 0L) ns else minOf(nsLow, ns)
                nsHigh = maxOf(nsHigh, ns)
            }
            if (abs(stepEv) >= 0.08f) {
                exposureSteps++
                if (exposureStepsAt.length < 110) exposureStepsAt.append(" %.2f s %+.2f".format(at, stepEv))
            }
            if (!shownEv.isNaN() && !lastShown.isNaN() && abs(shownEv - lastShown) >= 0.2f) {
                jumps++
                if (jumpsAt.length < 110) jumpsAt.append(" %.2f s %+.2f".format(at, shownEv - lastShown))
            }
            lastShown = shownEv
        }

        /**
         * For the event log: the camera's ISO and shutter over the clip, the frame-to-frame steps
         * of its exposure, and the frames that came out brighter or darker than the one before by
         * a fifth of a stop or more (a pan does that too; a still scene shouldn't).
         */
        private fun exposureSummary() = if (isoHigh == 0) "" else
            ", ISO " + (if (isoLow == isoHigh) "$isoLow" else "$isoLow–$isoHigh") + " at 1/%.0f".format(1e9 / nsHigh) +
            (if (nsLow != nsHigh) "–1/%.0f".format(1e9 / nsLow) else "") +
            (if (exposureSteps > 0) ", $exposureSteps exposure steps (EV:$exposureStepsAt)" else "") +
            (if (jumps > 0) ", $jumps brightness jumps (EV:$jumpsAt)" else "") +
            (if (foreignMeta > 0) ", $foreignMeta frames without their own capture result" else "")

        /** The clip so far, from the lens that recorded it up to here ([resumeRecording]): its clock and its counts. */
        fun carryOn(from: Recording) {
            preroll = false
            carriesOn = true
            lensChanged = true
            originNs = from.originNs
            firstTimestamp = from.firstTimestamp
            shiftNs = from.shiftNs
            lastInClip = from.lastInClip; lastWallNs = from.lastWallNs; clockOffsetNs = from.clockOffsetNs
            clipFrames = from.clipFrames; viewFrames = from.viewFrames; quadFrames = from.quadFrames
            dropped = from.dropped; droppedSettled = from.droppedSettled; skipped = from.skipped
            gaps.append(from.gaps)
            clipMs = from.clipMs; clipCpuNs = from.clipCpuNs
            from.stageNs.copyInto(stageNs)
            slowestFrameMs = from.slowestFrameMs; slowestFrameAt = from.slowestFrameAt; slowestSwapMs = from.slowestSwapMs
            prerollSlowestMs = from.prerollSlowestMs; prerollLost = from.prerollLost
            lensChanges = from.lensChanges + 1
        }
        /** Lens changes inside this clip so far. */
        var lensChanges = 0

        /** One line for the event log: when frames were lost and what the GL thread was doing. */
        fun timingSummary() = "Recording timing: $dropped frames lost" +
            (if (gaps.isNotEmpty()) " (at$gaps)" else "") +
            (if (skipped > 0) ", $skipped skipped here to keep the camera supplied" else "") +
            ", average frame %.1f ms, slowest frame %.0f ms at %.2f s, slowest encoder hand-over %.0f ms, slowest pre-roll frame %.0f ms (%d lost), preview showed %d of %d frames"
                .format(if (clipFrames > 0) clipMs / clipFrames else 0.0, slowestFrameMs, slowestFrameAt, slowestSwapMs, prerollSlowestMs, prerollLost, viewFrames, clipFrames) +
            stageSummary() + exposureSummary() +
            (if (lensChanges > 0) " (exposure: since the last of $lensChanges lens changes)" else "")

        /**
         * Where the average frame's time went on the GL thread, and the share of it the thread was
         * computing (the rest it waited: for the driver, the GPU, the encoder). A 4K frame's time is
         * mostly this thread's own work (reading the RAW for the exposure sums, the upload), and
         * clips in the field ran 3× slower than the same settings on a desk (X14 2.6x, 2026-12).
         */
        private fun stageSummary(): String {
            if (clipFrames == 0 || clipMs <= 0.0) return ""
            val ms = { i: Int -> stageNs[i] / 1e6 / clipFrames }
            val other = clipMs / clipFrames - stageNs.sum() / 1e6 / clipFrames
            return " (sums %.1f, upload %.1f, prep %.1f, develop %.1f, encoder %.1f, other %.1f ms; %d %% of it computing%s)"
                .format(ms(0), ms(1), ms(2), ms(3) + ms(4), ms(5), other, Math.round(clipCpuNs / 1e4 / clipMs),
                    when (quadFrames) { 0 -> ""; clipFrames -> "; the short way"; else -> "; $quadFrames frames the short way" })
        }
    }

    private var frameCount = 0
    private var viewCount = 0
    private var fpsWindowStart = 0L
    private var gpuMsAvg = 0.0

    /** Runs [block] on the GL thread unless [release] got there first. */
    private fun post(block: () -> Unit) = handler.post { if (!released) block() }

    fun attachSurface(surface: Surface, width: Int, height: Int, rotationQuarterTurns: Int) = post {
        releaseWindowSurface()
        drawnRects = null
        viewW = width
        viewH = height
        rotation = rotationQuarterTurns
        screen = surface
        showOn(surface, 0)
    }

    /** What the viewfinder is to be shown on; null: nothing. */
    private var screen: Surface? = null

    /** The renderer before this one still has [surface] if its thread was busy for longer than [release] waits: asked for again until it lets go. */
    private fun showOn(surface: Surface, tries: Int) {
        if (released || screen !== surface || windowSurface != EGL14.EGL_NO_SURFACE) return
        windowSurface = runCatching { egl.createWindowSurface(surface) }.getOrElse {
            if (tries == 0 || tries == 50) EventLog.log("The screen isn't free yet for the new renderer${if (tries > 0) ", after 5 s" else ""}", it)
            handler.postDelayed({ showOn(surface, tries + 1) }, 100)
            return
        }
        // A viewfinder swap needn't wait for the display: with a full queue the newest frame
        // replaces the waiting one instead of blocking the thread that also feeds the encoder.
        egl.makeCurrent(windowSurface)
        EGL14.eglSwapInterval(egl.display, 0)
    }

    fun detachSurface() = post {
        screen = null
        releaseWindowSurface()
    }

    /** Called whenever a RAW frame lands (RawCamera.frameThread), and on every capture result (the camera thread). */
    fun onFrameAvailable() {
        synchronized(arrived) {
            if (released) return
            while (true) arrived.addLast(acquireNext() ?: break)
            if (arrived.isNotEmpty()) frameLanded = true
        }
        if (frameQueued.compareAndSet(false, true)) post { renderFrames() }
    }

    /** The camera has delivered: a RAW frame has come out of the reader, drawn or not ([frameCounter]). */
    @Volatile var frameLanded = false
        private set

    /**
     * Frames out of the reader but not yet with [fillPending]: taken out as they land, not when the GL thread gets
     * to them. The camera service lets only the newest frame wait in a reader the GPU reads from too (camera.RawMark
     * makes ours one; "Forcing asynchronous mode for stream"), and whatever held this thread up for 60 ms cost a
     * clip a frame, 210 ms cost it five; taken out at once none (X14, 2026-12-22).
     */
    private val arrived = ArrayDeque<Image>()

    /** null shows the plain log image. */
    fun setLut(lut: CubeLut?) {
        sourceLut = lut
        pendingLut = lut
        lutEnabled = lut != null
        hardCells = null
    }

    /**
     * The view LUT's cells with a hard step in them (LutSoften.hardCells of the baked view, so
     * with the look's strength and eDR as shown), or null: the look has none, or isn't baked yet.
     */
    @Volatile private var hardCells: Pair<Int, BooleanArray>? = null

    /** Whether the look in use has hard steps at all (see [measureHardSteps]). */
    val lookHasHardSteps get() = hardCells != null

    /**
     * The share of the picture that sits in the look's hard steps right now, to [onResult] on the
     * GL thread: one frame's log image, read back small. Nothing happens for a look without them.
     */
    fun measureHardSteps(onResult: (Float) -> Unit) {
        val (size, cells) = hardCells ?: return
        captureLogFrame(96) { bmp ->
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            bmp.recycle()
            onResult(com.authrec.color.LutSoften.hardShare(cells, size, pixels))
        }
    }

    // ---- The view LUT with eDR, the LUT's input conversion and strength folded in (ViewLut) ----

    /** What a baked view LUT was made from; it's used only while all of this still holds. */
    private data class ViewKey(val source: CubeLut, val profile: LogProfile, val lutInput: LogProfile?,
                               val hi: Float, val lo: Float, val strength: Float)

    @Volatile private var sourceLut: CubeLut? = null
    /** Debug (adb bakedview=false): always compute the view per pixel, to compare. */
    @Volatile var bakeViewLut = true
    private val bakeThread = HandlerThread("view-lut").apply { start() }
    private val bakeHandler = Handler(bakeThread.looper)
    @Volatile private var bakeWanted: ViewKey? = null
    @Volatile private var pendingBaked: Pair<ViewKey, CubeLut>? = null
    private var bakedKey: ViewKey? = null
    private var bakedTex = 0
    private var bakedSize = 0

    private fun currentViewKey(): ViewKey? = sourceLut?.let {
        ViewKey(it, profile, lutInput, toneHighlights, toneShadows, lutStrength)
    }

    /** Bakes [key] on the bake thread (only the newest request is worked on). */
    private fun requestBake(key: ViewKey) {
        if (bakeWanted == key) return
        bakeWanted = key
        bakeHandler.post {
            if (bakeWanted != key) return@post // a newer request follows
            val lut = runCatching { ViewLut.bake(key.source, key.profile, key.lutInput, key.hi, key.lo, key.strength) }.getOrNull()
                ?: return@post
            hardCells = runCatching { com.authrec.color.LutSoften.hardCells(lut) }.getOrNull()?.let { lut.size to it }
            pendingBaked = key to lut
        }
    }

    /**
     * Starts feeding [recorder] with frames of [outW]×[outH], the image's centre band of [cropHeight]
     * (share of its height; 1 = open gate), as pre-roll until [commitRecording]. [onFailed] runs on
     * the GL thread if the encoder surface can't be set up.
     */
    fun startRecording(recorder: Recorder, fps: Int, bakeLut: Boolean, outW: Int, outH: Int, cropHeight: Float,
                       onFailed: (String) -> Unit) = handler.post {
        if (released) return@post onFailed("camera closed")
        trials.end() // of the camera's buffers, perhaps: it goes on after the clip
        try {
            recording = openRecording(recorder, fps, bakeLut, outW, outH, floatArrayOf(0f, (1f - cropHeight) / 2f, 1f, cropHeight), onFailed)
        } catch (e: Exception) {
            onFailed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** The encoder's surface made ours and a [Recording] around it (GL thread; throws when the surface can't be had). */
    private fun openRecording(recorder: Recorder, fps: Int, bakeLut: Boolean, outW: Int, outH: Int, crop: FloatArray,
                              onFailed: (String) -> Unit, from: Handover? = null): Recording {
        readNr() // no frame yet, if it comes from another lens
        val tenBit = recorder.config.codec.tenBit
        // The main context draws into the encoder too when its config fits (the usual case,
        // see EglCore); a second, shared context only after a bit-depth change it doesn't fit.
        val direct = egl.recordableBits == (if (tenBit) 10 else 8)
        // Recordable only: a 10-bit window without the flag got past EGL on the Xiaomi 12, and
        // its encoder failed on the first frame.
        val config = if (direct) egl.mainConfig else egl.chooseConfig(tenBit = tenBit, recordable = true)
        if (config == null) {
            if (tenBit) tenBitRecording = false
            error("no ${if (tenBit) "10" else "8"}-bit recordable EGL config")
        }
        val ctx = if (direct) egl.mainContext else egl.createContext(config, egl.mainContext)
        val moved = from?.let { h ->
            if (!direct) h.drop()
            h.surface?.take(egl).also { egl.makeCurrent(windowSurface) }
        }
        val surface = moved ?: runCatching { egl.createWindowSurface(recorder.inputSurface, config) }
            .onFailure { if (!direct) egl.destroyContext(ctx) }.getOrThrow()
        if (moved == null) recorder.makeBuffers()
        if (!direct) EventLog.log("Recording through a second GL context (${if (tenBit) 10 else 8}-bit recording, " +
            "${egl.recordableBits}-bit main config)")
        // Narrower than the image (an encoder that takes less): the long way develops at that size instead. The
        // short way does the whole image and has it drawn smaller, as a zoomed clip's is: the finer picture, and
        // in a fraction of the time (Xiaomi 12, 2880×2160 from 4096×3072: 36 ms a frame the long way).
        val scaled = !superpixel && outW < w * 0.95f && !(scaledShort && quadsServe(bakeLut))
        releaseScaled()
        if (scaled) {
            scW = outW
            scH = (h.toLong() * outW / w).toInt()
            scViewTex = Gl.texture2D(GLES30.GL_RGBA16F, scW, scH, linear = true)
            scLogTex = Gl.texture2D(GLES30.GL_RGBA16F, scW, scH, linear = true)
        }
        // Half turns can be baked in at the same frame size (front camera is upside down in landscape).
        val rec = Recording(recorder, bakeLut, superpixel, if (rotation == 2) 2 else 0, outW, outH,
            crop, ctx, surface, 1_000_000_000L / fps, mirror, scaled, onFailed, ownContext = !direct)
        recording = rec
        // Colour NR's history at the recorded size now, rather than inside the pre-roll's frames.
        if (frameCleanup >= 2) developTarget().let { ensureHistory(it.width, it.height) }
        return rec
    }

    /**
     * A recording taken off one lens's renderer mid-clip for the next lens's to carry on: the
     * encoder and the file stay as they are, only the frames' source changes. Frames keep their
     * place in time (the lens change shows as the last frame held for as long as the camera took).
     * [drop] it if no renderer gets to.
     */
    class Handover internal constructor(
        internal val from: Recording,
        /** When it was taken off (elapsedRealtimeNanos). */
        internal val atNs: Long,
        /** The encoder's surface with its buffers, unless that was a second context's. */
        internal val surface: EglCore.Moving?,
    ) {
        fun drop() { surface?.drop() }
    }

    /**
     * Stops feeding the encoder without ending the clip and hands the recording over (null when
     * none is running, or it's still in its pre-roll or has failed). One this lens took over and has
     * no frame of yet goes on to the next all the same (another lens change in the same pause).
     * Blocks until the GL thread has let go of the encoder's surface.
     */
    fun detachRecording(): Handover? {
        var handover: Handover? = null
        var gaveUp = false
        val lock = Any()
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            // Under the lock with the caller's giving up: either the recording is handed over, or
            // it stays here untouched; never taken off after the caller stopped waiting for it.
            synchronized(lock) {
                val rec = recording
                if (!gaveUp && !released && rec != null && !rec.failed && !rec.preroll && rec.lastInClip >= 0) {
                    egl.makeCurrent(EGL14.EGL_NO_SURFACE)
                    val moving = if (rec.ownContext) null else egl.Moving(rec.surface)
                    if (moving == null) {
                        egl.destroySurface(rec.surface)
                        egl.destroyContext(rec.context)
                    }
                    handover = Handover(rec, SystemClock.elapsedRealtimeNanos(), moving)
                    recording = null
                    releaseScaled()
                    recFinish?.release()
                    recFinish = null
                    egl.makeCurrent(windowSurface)
                }
            }
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return synchronized(lock) {
            gaveUp = true
            handover
        }
    }

    /**
     * Carries [h] on with this lens's frames: no pre-roll, the clip's clock runs on. The frame
     * keeps the encoder's shape: this lens's image is cropped to it about its centre (the X14's
     * 2.6x is 4080 wide to the 1x's 4096: twelve rows go) and scaled to its size.
     */
    fun resumeRecording(h: Handover, onFailed: (String) -> Unit) = handler.post {
        if (released) {
            h.drop()
            return@post onFailed("camera closed")
        }
        try {
            val from = h.from
            val want = from.outW.toFloat() / from.outH
            val have = w.toFloat() / this@Renderer.h
            val crop = if (have > want) (want / have).let { floatArrayOf((1f - it) / 2f, 0f, it, 1f) }
                else (have / want).let { floatArrayOf(0f, (1f - it) / 2f, 1f, it) }
            val rec = openRecording(from.recorder, (1_000_000_000L / from.frameNs).toInt(), from.bakeLut, from.outW, from.outH, crop, onFailed, h).apply {
                carryOn(from)
                takenOverNs = h.atNs
            }
            compileQuads(rec)
        } catch (e: Exception) {
            h.drop()
            onFailed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** What a clip lacks: frames the [camera] never sent, frames left out here to catch up ([late]); and those it has ([kept]). */
    class Gaps(val camera: Int, val late: Int, val kept: Int)
    /** Of the clip that ended last, if one lens made all of it; for [stopRecording]'s answer. */
    @Volatile var gaps: Gaps? = null
        private set

    /** Ends the pre-roll: the next frame is where the clip starts (its key frame follows soon after). */
    fun commitRecording() = post { recording?.commitPending = true }

    /**
     * Stops feeding the encoder; [onStopped] runs on the GL thread once no more frames will be drawn,
     * with a line about the recording's frame timing (see [Recording.timingSummary]).
     */
    fun stopRecording(onStopped: (String?) -> Unit) = handler.post {
        gaps = null
        if (released) return@post onStopped(null)
        val summary = recording?.let {
            if (!it.failed) {
                egl.makeCurrent(EGL14.EGL_NO_SURFACE)
                egl.destroySurface(it.surface)
                if (it.ownContext) egl.destroyContext(it.context)
            }
            gaps = if (it.failed || it.clipFrames == 0 || it.lensChanged) null else Gaps(it.dropped - it.skipped, it.skipped, it.clipFrames)
            it.timingSummary()
        }
        recording = null
        releaseScaled()
        recFinish?.release()
        recFinish = null
        onStopped(summary)
    }

    /** [release] waits: whatever takes long on the GL thread stops ([tryQuads] can be seconds on a slow GPU). */
    @Volatile private var releasing = false

    /** Blocks (briefly) until GL is torn down, so a new renderer can take over the same Surface. */
    fun release() {
        val done = java.util.concurrent.CountDownLatch(1)
        releasing = true
        handler.post {
            released = true
            if (trialsOnce.isInitialized()) trials.end()
            pending.forEach { it.close() }
            pending.clear()
            synchronized(arrived) {
                arrived.forEach { it.close() }
                arrived.clear()
            }
            recording?.takeIf { !it.failed }?.let {
                egl.destroySurface(it.surface)
                if (it.ownContext) egl.destroyContext(it.context)
            }
            recording = null
            photo?.let { if (!it.done) it.onDone(null) }
            photo = null
            pendingSnap?.onDone?.invoke(null)
            pendingSnap = null
            releasePhotoTextures()
            photoFinish?.release()
            photoFinish = null
            viewFinish?.release()
            viewFinish = null
            recFinish?.release()
            recFinish = null
            releaseScaled()
            backdrop?.release()
            backdrop = null
            releaseHistory()
            rawBuffers?.release()
            rawBuffers = null
            releaseWindowSurface()
            egl.release()
            thread.quitSafely()
            bakeThread.quitSafely()
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun setupGl() {
        egl = EglCore(preferTenBit = tenBitSurfaces)
        if (egl.chooseConfig(tenBit = true, recordable = true) == null) {
            tenBitRecording = false
            if (!tenBitLogged) {
                tenBitLogged = true
                EventLog.log("No recordable 10-bit EGL config; 10-bit configs: ${egl.tenBitConfigs()}")
            }
        }
        prepProgram = Gl.computeProgram(PipelineShaders.prep)
        prepFixProgram = Gl.computeProgram(PipelineShaders.prepFixDefects)
        developProgram = Gl.computeProgram(PipelineShaders.develop)
        coarseProgram = Gl.computeProgram(PipelineShaders.coarseColour)
        changeProgram = Gl.computeProgram(PipelineShaders.colourChange)
        motionBuffer = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, motionBuffer)
        GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 16, zeroInts(4), GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, motionBuffer)
        superpixelProgram = Gl.computeProgram(PipelineShaders.developSuperpixel)
        scaledProgram = Gl.computeProgram(PipelineShaders.developScaled)
        // Here rather than at REC, so a clip's start never waits for a shader compile.
        viewLogProgram = Gl.computeProgram(PipelineShaders.viewFromLog)
        displayProgram = Gl.renderProgram(PipelineShaders.displayVertex, PipelineShaders.displayFragment)

        rawTex = Gl.texture2D(GLES30.GL_R16UI, w, h, linear = false)
        linearTex = Gl.texture2D(GLES30.GL_R32F, w, h, linear = false)
        viewTex = Gl.texture2D(GLES30.GL_RGBA16F, w, h, linear = true)
        logTex = Gl.texture2D(GLES30.GL_RGBA16F, w, h, linear = true)
        noHistory = Gl.texture2D(GLES30.GL_RGBA16F, 1, 1, linear = false)
        spViewTex = Gl.texture2D(GLES30.GL_RGBA16F, w / 2, h / 2, linear = true)
        spLogTex = Gl.texture2D(GLES30.GL_RGBA16F, w / 2, h / 2, linear = true)
        uploadShading(floatArrayOf(1f, 1f, 1f, 1f), 1, 1)
        uploadLut(CubeLut("identity", 2, floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)))
        Gl.check("setup")
    }

    private fun renderFrames() {
        frameQueued.set(false)
        // Once [release] has given up waiting for this thread, the camera closes the reader and every image from it.
        if (releasing) return
        val t0 = SystemClock.elapsedRealtimeNanos()
        var meta: FrameMeta? = null
        var processed = 0
        var behind = false
        val rec = recording
        fillPending(rec)
        if (rec != null) {
            // Every frame goes to the encoder, oldest first, but for at most PASS_BUDGET_NS per pass:
            // an encoder that can't keep up (Xiaomi 12 choking on 4096×3072: ~250 ms a frame) kept
            // this loop going for as long as the camera delivered, and the stop posted behind it
            // never ran. (A cap of 3 frames instead cost the X14 frames at the start of 4K clips.)
            while (!releasing) {
                if (SystemClock.elapsedRealtimeNanos() - t0 > PASS_BUDGET_NS) {
                    behind = pending.isNotEmpty()
                    break
                }
                val image = pending.firstOrNull() ?: break
                if (!readyToDevelop(image, rec.frameNs, WAIT_RECORDING)) break // its capture result wakes us
                pending.removeFirst()
                val f0 = SystemClock.elapsedRealtimeNanos()
                val cpu0 = android.os.Debug.threadCpuTimeNanos()
                val ts = image.timestamp
                meta = processFrame(image)
                if (releasing) return
                if (debugSlowFrameMs > 0) SystemClock.sleep(debugSlowFrameMs.toLong())
                processed++
                val ms = (SystemClock.elapsedRealtimeNanos() - f0) / 1e6
                watchBudget(rec, ms)
                if (rec.preroll) {
                    rec.prerollSlowestMs = maxOf(rec.prerollSlowestMs, ms)
                } else if (!rec.recorder.pauses.paused) {
                    rec.clipMs += ms
                    rec.clipCpuNs += android.os.Debug.threadCpuTimeNanos() - cpu0
                    if (ms > rec.slowestFrameMs) {
                        rec.slowestFrameMs = ms
                        rec.slowestFrameAt = (ts - rec.firstTimestamp) / 1e9
                    }
                }
                // The viewfinder: once caught up, and at least every VIEW_INTERVAL_NS whatever waits.
                // Only when caught up, a warm X14 at 4K (frames ~33 ms) drew 6 of 439 frames, "view
                // 0 fps" (owner: "choppy as hell"); drawing it costs a hot phone the odd frame, and
                // losing frames sheds colour NR (watchBudget), which gives the time back.
                fillPending(rec)
                val caughtUp = pending.firstOrNull()?.let { !readyToDevelop(it, rec.frameNs, WAIT_RECORDING) } ?: true
                if (caughtUp || SystemClock.elapsedRealtimeNanos() - lastViewNs >= VIEW_INTERVAL_NS) drawView(rec)
            }
        } else {
            // The preview needn't show every frame: the newest one whose result is in, else the
            // newest once the oldest can't wait any longer.
            val ready = pending.indexOfLast { metaArrived(it.timestamp) }
            val pick = if (ready >= 0) ready else pending.lastIndex.takeIf { it >= 0 && readyToDevelop(pending.first(), PREVIEW_FRAME_NS, MAX_PENDING) }
            if (pick != null) {
                repeat(pick) { pending.removeFirst().close() }
                val shown = pending.removeFirst()
                val ts = shown.timestamp
                meta = processFrame(shown)
                if (releasing) return
                processed++
                drawView(null)
                notePacing(ts, pick)
                watchFinder(ts, pick, (SystemClock.elapsedRealtimeNanos() - t0) / 1e6)
            }
        }
        if (processed == 0) return
        // More are waiting: come back after whatever else was posted meanwhile.
        if (behind && frameQueued.compareAndSet(false, true)) post { renderFrames() }
        updateStats((SystemClock.elapsedRealtimeNanos() - t0) / 1e6 / processed, meta, processed)
    }

    /**
     * The viewfinder's first ten seconds on a lens, for the event log: how many of the camera's
     * frames it showed and how evenly (owner, 2026-12-19: the 2.6x "can seem choppy" for a while
     * after switching to it, handheld; propped on a desk every lens paced alike, so the log has
     * to catch it where it happens). Two spans, the first 3 s and the 7 s after: frames shown,
     * camera frames passed over, the longest time between shown frames by the sensor's clock and
     * between draws, and how many draws came a quarter frame sooner or later than the frames were taken.
     */
    private class Pacing {
        var shown = 0
        var skipped = 0
        var longestCaptureMs = 0.0
        var longestDrawMs = 0.0
        var uneven = 0
        override fun toString() = "$shown shown, $skipped passed over, longest gap %.0f ms (drawn %.0f ms), $uneven draws off pace"
            .format(longestCaptureMs, longestDrawMs)
    }

    /** What the lens is called in the pacing line; set before the first frame. */
    @Volatile var pacingLabel: String? = null
    private val pacing = arrayOf(Pacing(), Pacing())
    private var pacingFirstTs = 0L
    private var pacingLastTs = 0L
    private var pacingLastDrawNs = 0L
    private var pacingLogged = false

    private fun notePacing(timestamp: Long, skipped: Int) {
        if (pacingLogged) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (pacingFirstTs == 0L) pacingFirstTs = timestamp
        val since = timestamp - pacingFirstTs
        if (since >= PACING_SPAN_NS[1]) {
            pacingLogged = true
            EventLog.log("Viewfinder ${pacingLabel ?: "?"}: first 3 s ${pacing[0]}; next 7 s ${pacing[1]}")
            return
        }
        val p = pacing[if (since < PACING_SPAN_NS[0]) 0 else 1]
        p.shown++
        p.skipped += skipped
        if (pacingLastTs != 0L) {
            val drawMs = (now - pacingLastDrawNs) / 1e6
            val captureMs = (timestamp - pacingLastTs) / 1e6
            p.longestCaptureMs = maxOf(p.longestCaptureMs, captureMs)
            p.longestDrawMs = maxOf(p.longestDrawMs, drawMs)
            // Off pace: drawn a quarter frame sooner or later than the frames were taken apart.
            if (abs(drawMs - captureMs) > PREVIEW_FRAME_NS / 4e6) p.uneven++
        }
        pacingLastTs = timestamp
        pacingLastDrawNs = now
    }

    /** The viewfinder's last frames between clips, for [watchFinder]: since when, the last, how many, and the camera's passed over. */
    private var finderSince = 0L
    private var finderLast = 0L
    private var finderShown = 0
    private var finderSkipped = 0
    private var finderMs = 0.0
    private var finderSlow = 0

    /**
     * Between clips, with colour NR's Quality: whether the viewfinder keeps up with the camera. The frame of [timestamp] was
     * just shown after [ms] of work, [skipped] before it passed over. Behind for two spans of three
     * seconds in a row, and Fast takes over ([qualityTooMuch]).
     */
    private fun watchFinder(timestamp: Long, skipped: Int, ms: Double) {
        val apart = timestamp - finderLast > 500_000_000L // the first of all, after a clip, after a trial
        if (apart || nrNow() != 1) finderSlow = 0
        if (apart || finderShown == 0 || nrNow() != 1) {
            finderSince = timestamp
            finderLast = timestamp
            finderShown = 1
            finderSkipped = 0
            finderMs = 0.0
            return
        }
        finderLast = timestamp
        finderShown++
        finderSkipped += skipped
        finderMs += ms
        val all = finderShown + finderSkipped
        if (all < FINDER_SPAN) return
        val interval = (timestamp - finderSince) / 1e6 / (all - 1)
        val mean = finderMs / (finderShown - 1)
        finderSlow = if (finderSkipped > all * 0.06 || mean > 0.9 * interval) finderSlow + 1 else 0
        if (finderSlow == 2) {
            finderSlow = 0
            qualityTooMuch = true
            onNrLighter?.invoke("the viewfinder showed $finderShown of $all frames, %.0f ms each".format(mean))
        }
        finderShown = 0
    }

    /** Draws the preview of the frame just developed (if there's a screen to draw on). */
    private fun drawView(rec: Recording?) {
        if (windowSurface == EGL14.EGL_NO_SURFACE) return
        if (knockNow and 16 == 0) {
            drawToScreen()
            egl.swapWindow()
        }
        lastViewNs = SystemClock.elapsedRealtimeNanos()
        viewCount++
        rec?.let { if (!it.preroll && !it.recorder.pauses.paused) it.viewFrames++ }
    }

    private var lastViewNs = 0L
    private var lastGlassNs = 0L

    /**
     * Frames taken from the reader, oldest first, waiting for their capture results: the HAL
     * delivers a RAW buffer before its result, so a frame developed at once got the previous
     * frame's exposure, colour and noise (the event log: "0 of 90 frames matched" in preview),
     * which undid the per-frame exposure evening (Priority's steps showed) and mismatched the auto
     * gain's measurements. [onFrameAvailable] also runs on every result.
     */
    private val pending = ArrayDeque<Image>()

    /**
     * Takes what the reader has, leaving room in it for the camera. While recording ([rec]) a
     * backlog beyond [MAX_PENDING_RECORDING] frames lets the oldest go: left waiting in the reader, they
     * used up the camera's buffers when a hot phone fell behind (X14 at 45 °C: 4K frames took
     * 43–58 ms), so the camera failed captures instead, and the 0.6x's HAL stopped delivering
     * altogether ("no frames for 2.5 s" ended the clip; feedback item 83). Those frames were lost
     * either way; this way the camera keeps running. Recordings take frames oldest first, so the
     * preview (which shows the newest) never builds a backlog. The limit is 8, not 4: at 4, a
     * 4K clip with Quality NR at 40 °C (21 ms a frame on average) lost single frames after
     * each 80 ms hiccup, which the waiting room absorbed before.
     */
    private fun fillPending(rec: Recording? = null) {
        val limit = if (rec != null) MAX_PENDING_RECORDING else MAX_PENDING
        while (true) {
            if (pending.size < limit) {
                pending.addLast(nextArrived() ?: return)
                continue
            }
            if (rec == null) return
            val next = nextArrived() ?: return
            pending.removeFirst().close()
            if (!rec.preroll) rec.skipped++
            pending.addLast(next)
        }
    }

    /**
     * Whether [image] may be developed now: its result is in, or isn't coming (a later frame's is
     * in: results arrive in order), or it can't wait longer: [room] frames are waiting, or it is
     * older than [room] and a half frame intervals ([frameNs]). Waiting only until the next
     * frame wasn't enough on the Xiaomi 15 Ultra, whose results come more than a frame late
     * (0–14 of 90 matched, 2026-10-19); nor was waiting for two: the X14's 2.6x delivers a result
     * about when the second frame after it arrives, so the limit let the frame go just before
     * (118 of 322 matched on a warm phone, and the preview, which then takes the newest frame,
     * the one furthest from its result, drew every other frame). A frame with another's result
     * gets the wrong exposure, and a step of real exposure is then evened out a frame or two
     * late: a dip or flash of the step's size (2026-11-13).
     */
    private fun readyToDevelop(image: Image, frameNs: Long, room: Int): Boolean {
        val ts = image.timestamp
        if (metaArrived(ts) || pending.size >= room) return true
        if (pending.any { it.timestamp > ts && metaArrived(it.timestamp) }) return true
        return sensor.timestampsAreBoottime && SystemClock.elapsedRealtimeNanos() - ts > frameNs * (2 * room + 1) / 2
    }

    private fun nextArrived(): Image? = synchronized(arrived) { arrived.removeFirstOrNull() }

    /** acquireNextImage throws instead of returning null when all buffers are held; treat both as "none". */
    private fun acquireNext(): Image? = try {
        reader.acquireNextImage()
    } catch (e: IllegalStateException) {
        null
    }

    private fun processFrame(image: Image): FrameMeta? {
        egl.makeCurrent(windowSurface)
        // The photo the last frame's draw showed is done with (see finishPhoto).
        if (photo?.done == true) {
            photo = null
            photoFinish?.release()
            photoFinish = null
        }
        stage(-1)
        readNr()
        val timestamp = image.timestamp
        lastFrameMs = SystemClock.elapsedRealtime()
        val meta = metaSource(timestamp)
        takeExposure()
        photo?.takeIf { it.taken == 0 }?.let {
            it.refTimestamp = timestamp
            it.refMeta = meta
            it.onReference(timestamp)
        }
        updateNightCut(meta)
        val frameExposure = meta?.let { it.iso.toDouble() * it.exposureNs }?.takeIf { it > 0 } ?: Double.NaN
        rawLogAverage(image, meta)?.let { raw ->
            rawExposure = frameExposure
            updateAutoGain(raw, frameExposure, meta?.isOf(timestamp) == true)
            if (sceneWanted) lookAtScene(frameExposure) else sceneFrames = 0
        }
        updateExposureComp(frameExposure)
        val dt = if (lastTimestamp != 0L) ((timestamp - lastTimestamp) / 1e9f).coerceIn(0.001f, 0.2f) else 1f / 30
        frameBreak = lastTimestamp == 0L || timestamp - lastTimestamp > 500_000_000L || timestamp < lastTimestamp
        lastTimestamp = timestamp
        easeZoom(dt)
        easeMatrix(meta, dt)
        updateCompLag(frameExposure, dt)
        updateEvo(meta, dt)
        updateSteady(frameExposure, meta?.isOf(timestamp) == true)
        updateLevel(image, meta, frameExposure, meta?.isOf(timestamp) == true, dt)
        updateMeter(meta, frameExposure, meta?.isOf(timestamp) == true)
        recording?.takeIf { !it.preroll && it.firstTimestamp >= 0 }?.noteExposure(timestamp, meta?.iso ?: 0, meta?.exposureNs ?: 0L,
            meta?.isOf(timestamp) == true, frameStepEv, if (rawBrightness > 0f) log2(rawBrightness) + totalGainEv else Float.NaN)
        if (expLogFrames > 0) {
            expLogFrames--
            evo.debugSensor = if (evoTestStep == 0f || expLogFrames == 0) Float.NaN else if ((expLogFrames / 75) % 2 == 0) evoTestStep else 0f
            android.util.Log.i("AuthRec", "EXP %d iso %d ns %d %s off %.1f prev %s raw %.5f isp %.5f auto %.3f night %.3f lag %.3f view %.3f corr %.3f deliv %.3f grant %.3f comp %.3f steady %.3f level %.3f total %.3f quick %d light %.2f shows %.3f habit %+.2f metered %+.2f".format(
                timestamp / 1_000_000, meta?.iso ?: 0, meta?.exposureNs ?: 0L, if (meta?.isOf(timestamp) == true) "own" else "other", ((meta?.timestamp ?: timestamp) - timestamp) / 1e6,
                if (expLogPrev != 0L && metaArrived(expLogPrev)) "in" else "missing",
                rawBrightness, ispBrightness(), autoGainEv, nightCut, compLagEv, evoViewEv, evoCorrectionEv, evoDelivered, evoGrantedEv, exposureComp, steadyEv, levelEv, totalGainEv, quickFrames,
                *AutoExposure(GRID_COLS, GRID_ROWS).let { val h = it.habit(gridX, gridShade, ownGain(), exposureEv(meta, frameExposure)); arrayOf(it.light, it.shownMean, h) }, log2((meteredExposure / frameExposure).toFloat())))
        }
        expLogPrev = timestamp
        sharpnessRegion?.let {
            sharpness = measureSharpness(image, it)
            if (spotWanted) spotDetail = measureSpot(image, it, sharpness)
            sharpnessTimestamp = timestamp
        }
        if (middleEvery > 0 && ++middleTurn % middleEvery == 0) middle = measureMiddle(image, meta, timestamp)
        if (recording == null) tryQuads(meta)
        if (releasing) { // that can have taken long: see renderFrames
            image.close()
            return null
        }
        frameCounter++
        pickKnock()
        stage(0)
        quadFrame = quadsFor(recording)
        quadSuper = !quadFrame && quadsForSuperpixel(recording)
        quadHalf = !quadFrame && !quadSuper && quadsForHalf(recording)
        takeRaw(image)
        pendingLut?.let {
            uploadLut(it)
            pendingLut = null
        }
        stage(1)
        runPipeline(meta)
        if (quadCheck && meta != null) checkQuads(meta)
        recording?.let {
            if (!quadFrame && !quadSuper) finishForRecording(it) else if (!knockCycle) {
                recFinish?.release() // 180 MB at 4K, from before the clip changed over
                recFinish = null
            }
            encodeFrame(it, timestamp)
        }
        pendingSnap?.let { snap ->
            pendingSnap = null
            snap.onDone(runCatching { takeSnapNow(snap, timestamp, meta) }.onFailure { EventLog.log("Snap failed", it) }.getOrNull())
        }
        photo?.takeIf { !it.done }?.let { if (++it.taken >= it.frames) finishPhoto(it) }
        stage(5)
        logStages()
        pendingLogCapture?.let { (width, onFrame) ->
            pendingLogCapture = null
            deliverLogCapture(width, onFrame)
        }
        return meta
    }

    /**
     * Colour NR off for the rest of the clip once frames get lost: 3 in the clip past its first
     * second (the X14 lost 3 in a 4K clip's first half second, the start hiccup that happens with
     * or without it, then none), or frames taking clearly too long on average. The Xiaomi 12 at
     * 4K (2880×2160 from the full RAW) lost 21 of 160 frames with it, none of 310 without. The
     * time a frame takes on this thread is only a hint (GL work overlaps; the X14 averaged 34 ms
     * in a 4K pre-roll and lost nothing), so it counts only when clearly hopeless, and not under
     * pipetiming, whose glFinish calls inflate it.
     *
     * The pre-roll doesn't count: its stalls are the GPU clocking up and, where a phone doesn't
     * make them ahead (Recorder.makeBuffers), the encoder's input buffers coming one by one inside
     * the first draws (ten of 50 MB at 4K), which is what it's there to absorb. (Priming the
     * encoder with a burst of frames at REC allocated only 6 of them and held this thread
     * 200–500 ms, which starved the camera: 2026-10-18/19.) Counting 2 lost frames there switched NR
     * off in nearly every X14 4K clip (2026-10-18), where it otherwise runs without losses.
     */
    /** What a recorded frame has taken lately (ms), eased over about ten frames. */
    private var recordedMs = 0.0

    private fun watchBudget(rec: Recording, ms: Double) {
        recordedMs += (ms - recordedMs) * 0.1
        if (rec.nrShed || activeCleanup() < 2 || rec.preroll) return
        rec.recentMs[rec.timedFrames % BUDGET_WINDOW] = ms
        rec.timedFrames++
        if (rec.timedFrames < BUDGET_SKIP + BUDGET_WINDOW) return
        val mean = rec.recentMs.average()
        val why = when {
            rec.droppedSettled >= 3 -> "${rec.droppedSettled} frames lost after the first second"
            !pipeTiming && mean > 1.25 * rec.frameNs / 1e6 -> "frames took %.0f ms on average (%.0f ms between frames)".format(mean, rec.frameNs / 1e6)
            else -> return
        }
        if (nrNow() == 1) qualityTooMuch = true // the next clip, and the viewfinder, with Fast
        rec.nrShed = true
        onNrShed?.invoke(why)
    }

    /**
     * The first frame of a lens that took the clip over, [captured] on that lens's clock: is it the
     * clip's (its first lens's, which its pauses and its sound go by too)? It would read [expected]
     * for a frame as old now as the last recorded one was. This one can be older by what the lens
     * change took, and younger by what that one had waited here; anything else is another clock,
     * set against the clip's by that. Asked while paused as well, and pauses have no part in
     * it: the time paused was once taken for a difference between clocks, and the rest of the clip
     * came that much after its sound (owner's clip of 2026-12-21, 20.9 s).
     */
    private fun setClock(rec: Recording, captured: Long) {
        val now = SystemClock.elapsedRealtimeNanos()
        val expected = rec.lastInClip + rec.shiftNs + now - rec.lastWallNs
        val since = now - rec.takenOverNs
        rec.takenOverNs = 0L
        rec.clockOffsetNs = longArrayOf(0L, rec.clockOffsetNs).firstOrNull { captured - it - expected in -since..5_000_000_000L } ?: run {
            EventLog.log("Recording: $pacingLabel has a clock of its own, %.0f ms from the clip's".format((captured - expected) / 1e6))
            captured - expected
        }
    }

    private fun encodeFrame(rec: Recording, captured: Long) {
        if (rec.failed) return
        if (rec.takenOverNs != 0L) setClock(rec, captured)
        val here = captured - rec.clockOffsetNs
        // Paused (Recorder.pause): this frame isn't recorded; after a pause, frames move back by
        // the time paused so the clip runs on without a gap.
        val shift = rec.recorder.pauses.shift(here) ?: return
        if (shift != rec.shiftNs) {
            rec.shiftNs = shift
            rec.lastTimestamp = -1L // the frame interval across the pause isn't a loss
        }
        val timestamp = here - shift
        if (rec.carriesOn) { // the frames the lens change took aren't lost ones: lastTimestamp is still unset
            rec.carriesOn = false
            EventLog.log("Recording carries on with $pacingLabel after %.0f ms without frames".format((timestamp - rec.lastInClip) / 1e6))
        }
        if (rec.originNs < 0) {
            rec.originNs = timestamp
            rec.recorder.onFirstVideoFrame(timestamp)
        }
        if (rec.preroll) {
            if (++rec.prerollFrames > BUDGET_SKIP && rec.prerollLastTs >= 0) {
                rec.prerollLost += maxOf(0, ((timestamp - rec.prerollLastTs).toDouble() / rec.frameNs).roundToInt() - 1)
            }
            rec.prerollLastTs = timestamp
        }
        if (rec.commitPending) {
            // The clip starts here: timing and lost frames count from this frame on.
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
                if (timestamp - rec.firstTimestamp > 1_000_000_000L) rec.droppedSettled += lost
                if (rec.gaps.length < 120) rec.gaps.append(" %.2f s ×%d".format((timestamp - rec.firstTimestamp) / 1e9, lost))
            }
        }
        rec.lastTimestamp = timestamp
        rec.lastInClip = timestamp
        rec.lastWallNs = SystemClock.elapsedRealtimeNanos()
        if (!rec.preroll) {
            rec.clipFrames++
            if (quadFrame || quadSuper) rec.quadFrames++
        }
        if (knockNow and 128 != 0) return

        // The short way draws the frame straight into the encoder's surface; where that isn't one to
        // one (zoomed, another lens's size), into the long way's image, which is drawn as before. A 2K
        // clip's has its image already.
        val quad = quadPath?.takeIf { quadFrame || quadSuper }
        val quadMap = if (quad != null) quadMap(rec) else null
        if (quad != null && quadMap == null) {
            if (quadFrame) quad.drawInto(if (rec.bakeLut) viewTex else logTex, quadColour!!, rec.bakeLut, quadDials)
            if (quadsRefused(rec)) return
        }
        quadWhole = quadFrame && quadMap == null

        // A second context shares our textures: it waits on the GPU (not the CPU) for the compute
        // passes. The main context's own commands are in order anyway.
        val fence = if (rec.ownContext) GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0).also { GLES30.glFlush() } else null
        // An abandoned encoder surface fails here (an uncaught exception on this thread before).
        runCatching { egl.makeCurrent(rec.surface, rec.context) }.onFailure {
            fence?.let { f -> GLES30.glDeleteSync(f) }
            return encoderSurfaceFailed(rec, it.message ?: "eglMakeCurrent failed")
        }
        fence?.let {
            GLES30.glWaitSync(it, 0, GLES30.GL_TIMEOUT_IGNORED)
            GLES30.glDeleteSync(it)
        }

        val target = developTarget()
        // The main context comes from the glass and the frame mask: draw into the surface itself, plainly.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glViewport(0, 0, rec.outW, rec.outH)
        if (knockNow and 4 != 0 && knockTex == 0) knockTex = Gl.texture2D(GLES30.GL_RGBA16F, 1, 1, linear = true)
        if (knockNow and 256 != 0) Unit
        else if (quad != null && quadMap != null && knockNow and 4 == 0) {
            if (quadSuper) quad.drawWhole(quadMap, shareColour) else quad.draw(quadColour!!, rec.bakeLut, quadDials, quadMap, shareColour)
            if (quadsRefused(rec)) return egl.makeCurrent(windowSurface)
        } else drawTexture(
            if (knockNow and 4 != 0) knockTex else if (quad != null && quadSuper) quad.whole
            else recFinish?.out?.takeIf { quad == null } ?: if (rec.bakeLut) target.view else target.log,
            rotationQuarterTurns = rec.quarterTurns,
            crop = shaken(zoomed(rec.crop), rec, timestamp),
            // A lens whose frame isn't the encoder's size (a clip carried over from another lens):
            // nearly 1:1, where plain bilinear makes the noise beat.
            smooth = zoom <= 1.0005f && beatsWithNoise(target.width * rec.crop[2] / rec.outW),
            mirror = rec.mirror,
            share = shareColour,
        )
        if (Recorder.debugBars) drawTestBars(rec.outW, rec.outH)
        // A second context: the next frame's develop pass rewrites the texture this draw reads, so
        // the main context waits (on the GPU) for the draw; and the texture is unbound again, so
        // the next frame's bind is a real one (bound for good, the driver kept state it had for it).
        val drawn = if (rec.ownContext) {
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, 0)
            GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0).also { GLES30.glFlush() }
        } else {
            null
        }
        EGLExt.eglPresentationTimeANDROID(egl.display, rec.surface, timestamp - rec.originNs)
        val s0 = SystemClock.elapsedRealtimeNanos()
        // Blocks when the encoder hasn't taken the previous frames yet.
        val swapped = EGL14.eglSwapBuffers(egl.display, rec.surface)
        val swapError = if (swapped) EGL14.EGL_SUCCESS else EGL14.eglGetError()
        val swapMs = (SystemClock.elapsedRealtimeNanos() - s0) / 1e6
        if (pipeTiming) stageNs[6] += (swapMs * 1e6).toLong()
        if (!rec.preroll) rec.slowestSwapMs = maxOf(rec.slowestSwapMs, swapMs)
        egl.makeCurrent(windowSurface)
        drawn?.let {
            GLES30.glWaitSync(it, 0, GLES30.GL_TIMEOUT_IGNORED)
            GLES30.glDeleteSync(it)
        }
        if (!swapped) encoderSurfaceFailed(rec, "eglSwapBuffers failed: 0x%x".format(swapError)) else rec.recorder.frameGiven()
    }

    /**
     * The encoder's surface stopped taking frames (abandoned, or the encoder broke): stop drawing
     * into it at once and let the activity end the recording. Drawing on into a broken surface
     * is the kind of thing that ends in a crash inside the GPU driver.
     */
    private fun encoderSurfaceFailed(rec: Recording, why: String) {
        if (rec.failed) return
        rec.failed = true
        egl.makeCurrent(windowSurface)
        egl.destroySurface(rec.surface)
        if (rec.ownContext) egl.destroyContext(rec.context)
        android.util.Log.e("AuthRec", "recording surface: $why")
        EventLog.log("Recording stopped: the encoder's surface failed ($why)")
        rec.onFailed(why)
    }

    /**
     * Log-average of normalised green RAW samples on a grid (green: same CFA colour everywhere).
     * The samples and the lens shading gain at each stay in [gridX] / [gridShade] for EVO.
     */
    private fun rawLogAverage(image: Image, meta: FrameMeta?): Float? {
        meta ?: return null
        val plane = image.planes[0]
        // Each grid row copied out whole: sample by sample through the ByteBuffer this took 2 ms a
        // frame on the X14's debug build (2961 samples), a fifth of a 4K frame's time on this thread.
        val pixels = plane.buffer.asShortBuffer() // keeps the buffer's (native) byte order
        val strideShorts = plane.rowStride / 2
        if (gridLine.size < w) gridLine = ShortArray(w)
        val (rx, ry) = sensor.redOffset
        val black = meta.blackLevel[0]
        val range = meta.whiteLevel - black
        var sum = 0.0
        var n = 0
        var clipped = 0
        var recoverable = 0
        val gain = currentGain()
        val shading = meta.shading?.takeIf { meta.shadingCols > 0 && meta.shadingRows > 0 && it.size >= meta.shadingCols * meta.shadingRows * 4 }
        // Plain locals and no calls inside the loop: a debug build inlines nothing, and with the
        // getters and coerceAtLeast in it the 2961 samples took 0.9 ms a frame.
        val line = gridLine
        val grid = gridX
        val shade = gridShade
        val shadingCols = meta.shadingCols
        val shadingRows = meta.shadingRows
        val width = w
        for (gy in 1..GRID_ROWS) {
            val y = ((h * gy / (GRID_ROWS + 1)) and 1.inv()) + ry
            pixels.position(y * strideShorts)
            pixels.get(line, 0, width)
            val shadeRow = (gy * shadingRows / (GRID_ROWS + 1)) * shadingCols
            for (gx in 1..GRID_COLS) {
                // Green on a red row: red's row, the other column parity.
                val x = ((width * gx / (GRID_COLS + 1)) and 1.inv()) + (1 - rx)
                val v = ((line[x].toInt() and 0xFFFF) - black) / range
                sum += Math.log((if (v < 0f) 0f else v) + 1e-4)
                if (v > 0.9f) clipped++ else if (v * gain > 2f) recoverable++
                grid[n] = v
                shade[n] = if (shading == null) 1f else {
                    val g = shading[(shadeRow + gx * shadingCols / (GRID_COLS + 1)) * 4 + 1]
                    if (g < 1f) 1f else g
                }
                n++
            }
        }
        rawClipFraction = clipped.toFloat() / n
        recoverableClipFraction = recoverable.toFloat() / n
        return Math.exp(sum / n).toFloat().also { rawBrightness = it }
    }

    /**
     * How bright the picture is at each point of the grid: the mean of its red, green and blue, white-balanced,
     * lens shading taken out, before any gain (NaN: one of them clipped). Green alone ([gridX]) does for one
     * lens, but not from one to another: coloured light shows differently in the green of each sensor (X14 in a
     * room lit purple: as bright on 1x and 2.6x by the green, but 0.45 EV apart in the picture, 2026-12-22).
     */
    private fun sampleShown(image: Image, meta: FrameMeta, out: FloatArray) {
        val plane = image.planes[0]
        val pixels = plane.buffer.asShortBuffer()
        val strideShorts = plane.rowStride / 2
        val width = w
        if (gridLine.size < width) gridLine = ShortArray(width)
        if (blueLine.size < width) blueLine = ShortArray(width)
        val redRow = gridLine // red and one green
        val blueRow = blueLine
        val (rx, ry) = sensor.redOffset
        val black = meta.blackLevel[0]
        val range = meta.whiteLevel - black
        val redGain = meta.wbGains[0] * wbShift[0]
        val greenGain = (meta.wbGains[1] * wbShift[1] + meta.wbGains[2] * wbShift[2]) / 2f
        val blueGain = meta.wbGains[3] * wbShift[3]
        val cols = meta.shadingCols
        val shading = meta.shading?.takeIf { cols > 0 && meta.shadingRows > 0 && it.size >= cols * meta.shadingRows * 4 }
        var n = 0
        for (gy in 1..GRID_ROWS) {
            val y = (h * gy / (GRID_ROWS + 1)) and 1.inv()
            pixels.position((y + ry) * strideShorts)
            pixels.get(redRow, 0, width)
            pixels.position((y + 1 - ry) * strideShorts)
            pixels.get(blueRow, 0, width)
            val shadeRow = (gy * meta.shadingRows / (GRID_ROWS + 1)) * cols
            for (gx in 1..GRID_COLS) {
                val x = (width * gx / (GRID_COLS + 1)) and 1.inv()
                val r = ((redRow[x + rx].toInt() and 0xFFFF) - black) / range
                val g = ((redRow[x + 1 - rx].toInt() and 0xFFFF) - black) / range
                val b = ((blueRow[x + 1 - rx].toInt() and 0xFFFF) - black) / range
                val s = (shadeRow + gx * cols / (GRID_COLS + 1)) * 4
                out[n++] = if (r > 0.9f || g > 0.9f || b > 0.9f) Float.NaN
                else if (shading == null) (r * redGain + g * greenGain + b * blueGain) / 3f
                else (r * redGain * shading[s] + g * greenGain * shading[s + 1] + b * blueGain * shading[s + 3]) / 3f
            }
        }
    }
    private var blueLine = ShortArray(0)

    /**
     * Focus measure for contrast AF: squared gradients (Tenengrad) of the green channel inside
     * [region], on 2×2-block averages of both greens to halve sensor noise, divided by the
     * mean, which cancels small exposure changes without amplifying noise in dark areas the way
     * dividing by the squared mean does. At most ~200×200 blocks.
     *
     * Weighted towards the region's centre (Gaussian, the edges count ~15 %): a tapped subject sits
     * in the middle, and with every block counted equally a smooth subject (a berry, a face) lost
     * to busy, out-of-focus background around it, which has far more texture once it's sharp.
     *
     * Runs on the GL thread for every frame while AF or a tapped spot is being watched, so the
     * rows are copied out in bulk: reading pixel by pixel through the ByteBuffer cost ~20 ms a frame.
     */
    private fun measureSharpness(image: Image, region: FloatArray): Float {
        val plane = image.planes[0]
        val pixels = plane.buffer.asShortBuffer() // keeps the buffer's (native) byte order
        val strideShorts = plane.rowStride / 2
        val (rx, ry) = sensor.redOffset
        val bx0 = ((region[0] * w).toInt() / 2).coerceIn(0, w / 2 - 3)
        val bx1 = ((region[2] * w).toInt() / 2).coerceIn(bx0 + 2, w / 2 - 2)
        val by0 = ((region[1] * h).toInt() / 2).coerceIn(0, h / 2 - 3)
        val by1 = ((region[3] * h).toInt() / 2).coerceIn(by0 + 2, h / 2 - 2)
        val step = ((bx1 - bx0) / 200).coerceAtLeast(1)
        // Sensor rows 2·by .. 2·by+3 (this block row and the next), columns 2·bx0 .. 2·(bx1+1)+1.
        val x0 = bx0 * 2
        val len = (bx1 - bx0 + 2) * 2
        if (rows.size != 4 || rows[0].size < len) rows = Array(4) { ShortArray(len) }
        // Separable Gaussian weights, sigma = 0.55 of the half-size on each axis.
        val cols = (bx1 - bx0 + step - 1) / step
        if (colWeights.size < cols) colWeights = FloatArray(cols)
        val halfX = (bx1 - bx0) / 2f
        for (k in 0 until cols) {
            val t = (k * step - halfX) / (0.55f * halfX)
            colWeights[k] = kotlin.math.exp(-0.5f * t * t)
        }
        val halfY = (by1 - by0) / 2f
        var energy = 0.0
        var level = 0.0
        var n = 0.0
        var by = by0
        while (by < by1) {
            val ty = (by - by0 - halfY) / (0.55f * halfY)
            val wy = kotlin.math.exp(-0.5f * ty * ty)
            for (k in 0 until 4) {
                pixels.position((by * 2 + k) * strideShorts + x0)
                pixels.get(rows[k], 0, len)
            }
            // Mean of the two greens of block column i (relative to bx0) in block row j (0 or 1).
            fun g(i: Int, j: Int): Float {
                val ge = rows[j * 2 + ry][i * 2 + 1 - rx].toInt() and 0xFFFF
                val go = rows[j * 2 + 1 - ry][i * 2 + rx].toInt() and 0xFFFF
                return (ge + go) * 0.5f
            }
            var i = 0
            var k = 0
            while (i < bx1 - bx0) {
                val c = g(i, 0)
                val dx = g(i + 1, 0) - c
                val dy = g(i, 1) - c
                val wgt = wy * colWeights[k]
                energy += wgt * (dx * dx + dy * dy)
                level += wgt * c
                n += wgt
                i += step
                k++
            }
            by += step
        }
        val mean = level / n
        return if (mean > 0) (energy / n / mean).toFloat() else 0f
    }

    private var rows = arrayOf<ShortArray>()
    private var colWeights = FloatArray(0)

    /**
     * The middle's detail: [measureSharpness] on blocks of 8×8 pixels (16 greens of each), all counted
     * alike. An eighth of the noise, and still plain to see when the lens is well out of focus: what
     * little a dark room shows is lost in the noise of single pixels (X14's telephoto, in focus and 5
     * diopters off: 15 and 1.5 against 1.02 and 0.94). About 3 ms.
     */
    private fun measureMiddle(image: Image, meta: FrameMeta?, timestamp: Long): Middle {
        val plane = image.planes[0]
        val pixels = plane.buffer.asShortBuffer()
        val strideShorts = plane.rowStride / 2
        val (rx, ry) = sensor.redOffset
        val x0 = (RawCamera.MIDDLE[0] * w).toInt() / 8 * 8
        val y0 = (RawCamera.MIDDLE[1] * h).toInt() / 8 * 8
        val cols = ((RawCamera.MIDDLE[2] * w).toInt() - x0) / 8
        val rowsOfBlocks = ((RawCamera.MIDDLE[3] * h).toInt() - y0) / 8
        if (middleRow.size < cols * 8) middleRow = ShortArray(cols * 8)
        val row = middleRow
        var above = FloatArray(cols)
        var here = FloatArray(cols)
        var energy = 0.0
        var level = 0.0
        for (j in 0 until rowsOfBlocks) {
            here.fill(0f)
            for (k in MIDDLE_ROWS) {
                pixels.position((y0 + j * 8 + k) * strideShorts + x0)
                pixels.get(row, 0, cols * 8)
                val green = if (k % 2 == ry) 1 - rx else rx
                for (i in 0 until cols) {
                    val o = i * 8 + green
                    here[i] += ((row[o].toInt() and 0xFFFF) + (row[o + 2].toInt() and 0xFFFF) + (row[o + 4].toInt() and 0xFFFF) + (row[o + 6].toInt() and 0xFFFF)) / 16f
                }
            }
            for (i in 0 until cols) {
                level += here[i]
                if (i > 0) energy += (here[i] - here[i - 1]).let { it * it }
                if (j > 0) energy += (here[i] - above[i]).let { it * it }
            }
            above = here.also { here = above }
        }
        val mean = (level / (cols * rowsOfBlocks)).toFloat()
        if (mean <= 0f) return Middle(timestamp, 0f, 0f)
        // Noise by the sensor's own word (0: it doesn't say): two gradients of two blocks of 16 samples each. The
        // word is on the safe side, twice what's there at the X14 telephoto's highest ISO.
        val noise = meta?.noise?.let { n ->
            val range = meta.whiteLevel - meta.blackLevel[0]
            4f / 16 * (n[0] * ((mean - meta.blackLevel[0]) / range).coerceIn(0f, 1f) + n[1]) * range * range / mean
        } ?: 0f
        return Middle(timestamp, (energy / level).toFloat(), noise)
    }
    private var middleRow = ShortArray(0)

    /** Adds this frame's grid to [sceneSums]; every [SCENE_FRAMES] frames that's a [scene]. */
    private fun lookAtScene(exposure: Double) {
        if (exposure.isNaN()) return
        val sums = sceneSums
        if (sceneFrames == 0) {
            sums.fill(0f)
            sceneExposure = 0.0
        }
        val grid = gridX
        val shade = gridShade
        val side = TapHold.SIDE
        for (y in 0 until TapHold.ROWS * side) {
            val row = y / side * TapHold.COLS
            var i = y * GRID_COLS
            for (x in 0 until TapHold.COLS) {
                var sum = 0f
                for (k in 0 until side) {
                    sum += grid[i] * shade[i]
                    i++
                }
                sums[row + x] += sum
            }
        }
        sceneExposure += exposure
        if (++sceneFrames < SCENE_FRAMES) return
        scene = TapHold.shot(sums, sceneFrames, sceneExposure / sceneFrames)
        sceneFrames = 0
    }

    /**
     * What a tapped spot shows, for a search that has to do with little light: [fine] ([measureSharpness] of
     * [region]), then the squared differences between neighbouring blocks of 8×8 pixels and between every other
     * one, an eighth of the noise and less, weighted to the spot's middle; then both over twice as wide an area.
     * About 0.5 ms (X14).
     */
    private fun measureSpot(image: Image, region: FloatArray, fine: Float): FloatArray {
        val plane = image.planes[0]
        val pixels = plane.buffer.asShortBuffer()
        val strideShorts = plane.rowStride / 2
        val (rx, ry) = sensor.redOffset
        val u = (region[0] + region[2]) / 2
        val v = (region[1] + region[3]) / 2
        val halfX = region[2] - region[0] // twice as wide
        val halfY = region[3] - region[1]
        val x0 = ((u - halfX).coerceIn(0f, 1f) * w).toInt() / 8 * 8
        val y0 = ((v - halfY).coerceIn(0f, 1f) * h).toInt() / 8 * 8
        val cols = ((u + halfX).coerceIn(0f, 1f) * w).toInt() / 8 - x0 / 8
        val rowsOfBlocks = ((v + halfY).coerceIn(0f, 1f) * h).toInt() / 8 - y0 / 8
        val out = FloatArray(SPOT_MEASURES)
        out[0] = fine
        if (cols < 8 || rowsOfBlocks < 8) return out
        if (middleRow.size < cols * 8) middleRow = ShortArray(cols * 8)
        val row = middleRow
        val blocks = FloatArray(cols * rowsOfBlocks)
        for (j in 0 until rowsOfBlocks) for (k in MIDDLE_ROWS) {
            pixels.position((y0 + j * 8 + k) * strideShorts + x0)
            pixels.get(row, 0, cols * 8)
            var o = if (k % 2 == ry) 1 - rx else rx
            var at = j * cols
            for (i in 0 until cols) {
                blocks[at++] += ((row[o].toInt() and 0xFFFF) + (row[o + 2].toInt() and 0xFFFF) + (row[o + 4].toInt() and 0xFFFF) + (row[o + 6].toInt() and 0xFFFF)) / 16f
                o += 8
            }
        }
        // (The small area's Gaussian is measureSharpness's; the wide one's twice that.)
        fun weights(n: Int, from: Int, size: Int, middle: Float, half: Float) = FloatArray(n) {
            val t = ((from + it * 8 + 4f) / size - middle) / (0.55f * half)
            kotlin.math.exp(-0.5f * t * t)
        }
        val nearX = weights(cols, x0, w, u, halfX / 2)
        val nearY = weights(rowsOfBlocks, y0, h, v, halfY / 2)
        val wideX = weights(cols, x0, w, u, halfX)
        val wideY = weights(rowsOfBlocks, y0, h, v, halfY)
        var near1 = 0f
        var near2 = 0f
        var near = 0f
        var wide1 = 0f
        var wide2 = 0f
        var wide = 0f
        for (j in 0 until rowsOfBlocks - 2) {
            var at = j * cols
            for (i in 0 until cols - 2) {
                val c = blocks[at]
                val x1 = blocks[at + 1] - c
                val y1 = blocks[at + cols] - c
                val x2 = blocks[at + 2] - c
                val y2 = blocks[at + 2 * cols] - c
                val e1 = x1 * x1 + y1 * y1
                val e2 = x2 * x2 + y2 * y2
                val a = nearX[i] * nearY[j]
                val b = wideX[i] * wideY[j]
                near1 += a * e1
                near2 += a * e2
                near += a * c
                wide1 += b * e1
                wide2 += b * e2
                wide += b * c
                at++
            }
        }
        if (near > 0f && wide > 0f) {
            out[1] = near1 / near
            out[2] = near2 / near
            out[3] = wide1 / wide
            out[4] = wide2 / wide
        }
        return out
    }

    /**
     * The scene's brightness as the sensor has it (log2 of the RAW average over ISO × shutter, so
     * the camera's own exposure changes cancel out), lightly smoothed and over about a second:
     * apart by [SCENE_MOVED_EV], the scene has changed (see [updateAutoGain]).
     */
    private var sceneNow = Float.NaN
    private var sceneBefore = Float.NaN
    /** Frames left of following the ISP quickly: after the scene last changed, and when a camera starts. */
    private var quickFrames = FIRST_GAIN_FRAMES

    private fun updateAutoGain(raw: Float, frameExposure: Double, own: Boolean) {
        if (own && !frameExposure.isNaN() && raw > 0f) {
            val scene = log2(raw) - log2(frameExposure.toFloat())
            if (sceneNow.isNaN()) {
                sceneNow = scene
                sceneBefore = scene
            }
            sceneNow += (scene - sceneNow) * 0.3f
            sceneBefore += (scene - sceneBefore) * 0.03f
            if (abs(sceneNow - sceneBefore) > SCENE_MOVED_EV) quickFrames = SCENE_FOLLOW_FRAMES
        }
        // Frozen (EV moved, Priority, Manual: the ISP's tone mapping partly undoes EV, and a gain
        // chasing it would cancel the user's) only once this lens has an estimate. One it knows
        // nothing about learns its first ~1.5 s anyway, slightly off by what the ISP undoes, rather
        // than run on DEFAULT_GAIN_EV: the X14 main camera's 2 EV, ~1.4 EV too bright on its
        // telephoto and front (owner, 2026-10-11, testing a Xiaomi 12 with EV moved).
        if (autoGainFrozen && gainFrames >= FIRST_GAIN_FRAMES) return
        val isp = ispBrightness()
        if (isp.isNaN() || raw <= 0f) return
        val target = (log2(isp / raw) + AUTO_BIAS_EV).coerceIn(0f, 5f)
        // ~1 s to settle at 30 fps, so exposure follows the scene without visible pumping: a pan
        // into backlight has the phone expose the RAW two stops darker and lift it in its
        // rendering, and ours has to as well. But the ISP also changes its rendering in one go
        // while the scene only drifts (the X14's went a stop darker in 0.4 s at one light level
        // of a slow fade, the RAW unchanged, and the picture with it within a second: 2026-11-13).
        // So unless the scene itself has just jumped (or the camera has just started), the gain
        // moves no faster than [AUTO_SLEW]: a gradual change is followed as before (a window
        // brightening 4 stops in 20 s moves the ISP's rendering 0.07 EV a second), and a sudden
        // one of the ISP's becomes a drift over a few seconds. (Following slowly instead, at 4 s
        // to settle, left the gain 0.4 EV behind through that window's fade.)
        val quick = gainFrames < FIRST_GAIN_FRAMES || quickFrames > 0
        if (quickFrames > 0) quickFrames--
        val step = (target - autoGainEv) * 0.08f
        autoGainEv = if (autoGainEv.isNaN()) target else autoGainEv + (if (quick) step else step.coerceIn(-AUTO_SLEW, AUTO_SLEW))
        gainFrames++
        if (!autoGainFrozen && ++gainFramesUnfrozen >= FIRST_GAIN_FRAMES) autoGainTrusted = true
    }

    private fun currentGain(): Float = if (trying) 1f else 2f.pow(totalGainEv) * exposureComp

    /** Sensor timestamp of the frame before (0: none yet), for the time between frames. */
    private var lastTimestamp = 0L

    private fun updateExposureComp(frameExposure: Double) {
        val target = exposureTarget
        if (target.isNaN() || frameExposure.isNaN()) {
            shownExposure = Double.NaN
            exposureComp = 1f
            return
        }
        // ~0.3 s to settle at 30 fps; it starts from where the sensor is.
        shownExposure = if (shownExposure.isNaN()) frameExposure else shownExposure * (target / shownExposure).pow(0.12)
        exposureComp = (shownExposure / frameExposure).coerceIn(0.25, 4.0).toFloat()
    }

    /** Debug (adb sharecolour=false): frames go to the encoder with every pixel's own colour, as before 2026-12-23 ([PipelineShaders.SHARE]). */
    @Volatile var shareColour = true

    /** Debug (adb rawcopy=true): every frame's RAW is copied into rawTex, as before 2026-12-22, to compare. */
    @Volatile var rawCopy = false
    private var rawBuffers: RawBuffers? = null
    /** What this frame's RAW is read from: rawTex, or [rawBuffers]' texture over the camera's own buffer. */
    private var rawSource = 0
    /** Whether the GPU reads the camera's buffers right and sooner than a copy, once known on this phone, and the frames looked at so far. */
    private var rawVerdict: Boolean? = null
    private var rawTried = 0
    /** When this frame's RAW came to hand, and the least a frame took from there to its first pass drawn, ns: with a copy, without. */
    private var rawCame = 0L
    private val rawTook = longArrayOf(Long.MAX_VALUE, Long.MAX_VALUE)

    /**
     * The frame's RAW for the GPU; [image] is closed here, or by [rawBuffers] when the GPU is done with it.
     * The short way's first pass reads the camera's buffer as it is; everything else gets a copy: the long
     * way's read it more than once, and the GPU is what they're short of.
     */
    private fun takeRaw(image: Image) {
        rawCame = System.nanoTime()
        rawSource = rawTex
        if ((quadFrame || quadSuper || quadHalf) && !rawCopy && !quadCheck && knockNow and (1 or KNOCK_RAW_COPY) == 0 && readsCameraBuffers(image) && !copiedInClip()) {
            val tex = rawBuffers?.take(image) ?: 0
            if (tex != 0) {
                rawSource = tex
                return
            }
            EventLog.log("The camera's buffer isn't a texture any more: RAW copied from now on")
            rawVerdict = false
        }
        rawBuffers?.idle()
        image.use {
            if (knockNow and 1 == 0) uploadRaw(it) // glTexSubImage2D copies the data before returning
            photo?.takeIf { p -> p.taken == 0 && p.keepRaw }?.let { p ->
                p.raw = runCatching { copyRaw(it) }.onFailure { e -> EventLog.log("Photo: RAW not kept", e) }.getOrNull()
            }
            if ((quadFrame || quadHalf) && recording == null && !rawCopy && rawVerdict == null) tryCameraBuffer(it)
        }
    }

    private fun readsCameraBuffers(image: Image): Boolean {
        if (rawKey == "") {
            rawKey = "camera RAW ${w}x$h, use ${image.hardwareBuffer?.use { it.usage }}"
            rawVerdict = trials.verdict(rawKey)
        }
        if (rawVerdict == false) return false
        if (rawBuffers == null) rawBuffers = RawBuffers.of(w, h) ?: return false.also { rawVerdict = false }
        return rawVerdict ?: (recording == null && rawTried >= RAW_TRIES * 2)
    }

    /** The lens's RAW size and what its buffers are made for, in [trials]. */
    private var rawKey = ""

    /**
     * Between clips on a phone (driver) that hasn't used the camera's buffers yet, for a RAW of this size: [RAW_TRIES]
     * frames copied and timed, as many (the reader goes round its buffers more than once) where the
     * buffer has to hold what the copy just made of it does, as many not copied and timed ([rawHanded]).
     */
    private fun tryCameraBuffer(image: Image) {
        if (rawKey == "" || rawTried < RAW_TRIES || rawTried >= RAW_TRIES * 2 || releasing) return
        if (!trials.begin(rawKey, alone = true)) rawVerdict = false
        else if (runCatching { rawBuffers?.same(image, rawTex) == true }.getOrElse { false }) rawTried++ else rawDecided(false, "not here (frame ${rawTried - RAW_TRIES + 1})")
        rawCame = 0L
    }

    /** This frame's first pass is drawn: what came before it counts to the way its RAW was handed over. */
    private fun rawHanded() {
        if (rawVerdict != null || recording != null || rawBuffers == null || rawCame == 0L) return
        val way = if (rawSource == rawTex) 0 else 1
        if (way == 0 && rawTried >= RAW_TRIES) return // rawcopy, quadcheck, a knock
        val error = GLES30.glGetError() // a draw the driver refuses is the quickest of all
        if (way == 1 && error != GLES30.GL_NO_ERROR) return rawDecided(false, "not here (GL error 0x${error.toString(16)})")
        rawTook[way] = min(rawTook[way], System.nanoTime() - rawCame)
        if (++rawTried < RAW_TRIES * 3) return
        // On a par it still pays: a copy keeps other threads busy too.
        rawDecided(rawTook[1] < rawTook[0] * 1.25, "the same RAW, %.1f ms a frame, copied %.1f".format(rawTook[1] / 1e6, rawTook[0] / 1e6))
    }

    /** As [rawVerdict], while a clip is made; null: not known on this phone yet. */
    private var rawInClip: Boolean? = null
    private var rawTurns = 0
    private val rawClipTook = List(2) { ArrayList<Long>() }

    /**
     * Whether this frame of a clip is copied all the same. Clips have a verdict of their own: between clips, at
     * idle clocks, the Xiaomi 12 took 23 ms to copy its 0.7x's RAW and 7 to hand over the buffer; in
     * a clip it copied in 4, and the buffer took 17, the driver putting its rows (4208 px, no multiple of 64
     * bytes) in order at the first draw: 22 ms a frame instead of 7, and a viewfinder that skipped. So the
     * first clip takes turns, [RAW_TURN] frames each, and the quicker way stays.
     */
    private fun copiedInClip(): Boolean {
        if (recording == null) return false
        if (rawInClip == null) rawInClip = trials.verdict("$rawKey, in a clip")
        return rawInClip?.not() ?: (rawTurns++ / RAW_TURN % 2 == 0)
    }

    /** All that reads this frame's RAW has been handed to the GPU: what came before counts to the way it took. */
    private fun rawRead() {
        if (recording == null || rawInClip != null || rawVerdict != true || rawCopy || rawCame == 0L) return
        // (The first of a turn sets things up for the others; the clip's first frames have the encoder to wait for.)
        if (rawTurns <= RAW_TURN || rawTurns % RAW_TURN == 1) return
        rawClipTook[if (rawSource == rawTex) 0 else 1] += System.nanoTime() - rawCame
        if (rawClipTook.any { it.size < RAW_TURN * 2 }) return
        val (copied, handed) = rawClipTook.map { it.sorted()[it.size / 2] / 1e6 }
        val used = handed < copied * 1.25
        rawInClip = used
        trials.decided("$rawKey, in a clip", used)
        EventLog.log("The camera's buffers as textures (${w}x$h) in a clip: %.1f ms a frame, copied %.1f: ".format(handed, copied) + if (used) "no copies" else "RAW is copied there")
    }

    private fun rawDecided(used: Boolean, why: String) {
        rawVerdict = used
        trials.decided(rawKey, used)
        EventLog.log("The camera's buffers as textures (${w}x$h): $why: " + if (used) "no copies from now on" else "RAW is copied")
    }

    private var strideLogged = false
    private fun uploadRaw(image: Image) {
        val plane = image.planes[0]
        if (!strideLogged) {
            strideLogged = true
            EventLog.log("RAW rows of $pacingLabel: $w px in a stride of ${plane.rowStride / plane.pixelStride} px")
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        // Camera rows can be padded; tell GL the real row length so no copy is needed.
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, plane.rowStride / plane.pixelStride)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, plane.buffer)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
    }

    private fun runPipeline(meta: FrameMeta?) {
        if (meta?.shading != null && (meta.shadingCols to meta.shadingRows) != shadingDims) {
            uploadShading(meta.shading, meta.shadingCols, meta.shadingRows)
        } else if (meta?.shading != null) {
            updateShading(meta.shading)
        }

        val shift = wbShift
        val wb = meta?.wbGains ?: floatArrayOf(1f, 1f, 1f, 1f)
        val prepWb = FloatArray(4) { wb[it] * shift[it] }

        if (quadFrame && runQuads(meta, prepWb, recording)) return
        if (quadSuper && runSuperpixel(meta, prepWb, recording!!)) return
        quadHalf = quadHalf && prepHalf(meta, prepWb)
        if (!quadHalf) {
            rawBuffers?.last?.takeIf { rawSource != rawTex }?.let { // the short way failed with the RAW not copied
                uploadRaw(it)
                rawSource = rawTex
            }
            if (recording == null) quadPath?.release()
            prepRaw(meta, prepWb)
        }
        stage(2)
        photo?.let { burstFrame(it, meta, prepWb) }
        if (activeCleanup() >= 2) updateColourChange(prepWb, meta, if (quadHalf) quadPath else null)
        stage(4)
        develop(meta)
        if (quadHalf) GLES30.glGetError().let {
            if (it != GLES30.GL_NO_ERROR) quadsFailed(IllegalStateException("GL error 0x${it.toString(16)} developing"), QuadPart.HALF)
        }
    }

    /**
     * Pass 1: normalise RAW: with the pixel fix one thread per 2×2 quad, without one per pixel
     * (see PipelineShaders.prepFixDefects).
     */
    private fun prepRaw(meta: FrameMeta?, prepWb: FloatArray) {
        val fix = activeCleanup() >= 1
        val prep = if (fix) prepFixProgram else prepProgram
        GLES30.glUseProgram(prep)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, rawTex)
        Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, shadingTex)
        GLES31.glBindImageTexture(0, linearTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES30.glUniform4fv(Gl.uniform(prep, "uBlack"), 1, meta?.blackLevel ?: floatArrayOf(0f, 0f, 0f, 0f), 0)
        GLES30.glUniform1f(Gl.uniform(prep, "uWhite"), meta?.whiteLevel ?: 1023f)
        GLES30.glUniform4fv(Gl.uniform(prep, "uWb"), 1, prepWb, 0)
        GLES30.glUniform2i(Gl.uniform(prep, "uRedOffset"), sensor.redOffset.first, sensor.redOffset.second)
        if (knockNow and 2 != 0) Unit
        else if (fix) GLES31.glDispatchCompute((w / 2 + 15) / 16, (h / 2 + 15) / 16, 1)
        else GLES31.glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** White-balanced camera RGB → the linear light of log profile [p]'s gamut. */
    private fun colourMatrix(meta: FrameMeta?, p: LogProfile) = ColorMath.multiply(ColorMath.convert(Primaries.REC709, p.primaries),
        (if (photo?.let { it.final && !it.done } == true) easingTo else easedMatrix) ?: meta?.ccm ?: doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

    /** Pass 2: demosaic, colour noise reduction, colour, log, the view (and the clean log). */
    private fun develop(meta: FrameMeta?, target: DevelopTarget = developTarget()) {
        val p = profile
        val camToTarget = colourMatrix(meta, p)
        val prog = target.program
        val outW = target.width
        val outH = target.height
        GLES30.glUseProgram(prog)
        if (prog in halfPrograms) quadPath!!.give(prog) else Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex)
        if (prog == photoDevelopProgram) {
            Gl.bindTexture(PipelineShaders.PHOTO_GREEN_UNIT, GLES30.GL_TEXTURE_2D, photoGreenTex)
            GLES30.glUniform1i(Gl.uniform(prog, "uPlainDifference"), if (debugPhotoColour) 0 else 1)
        }
        GLES31.glBindImageTexture(0, target.view, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        if (knockNow and 32 != 0) {
            if (knockTex == 0) knockTex = Gl.texture2D(GLES30.GL_RGBA16F, 1, 1, linear = true)
            GLES31.glBindImageTexture(1, knockTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        } else GLES31.glBindImageTexture(1, target.log, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        if (prog == scaledProgram || prog == fastScaledProgram) GLES30.glUniform2f(Gl.uniform(prog, "uRawPerOut"), w.toFloat() / outW, h.toFloat() / outH)
        setViewUniforms(prog, p)
        setColourNr(prog, meta, outW, outH, p)
        GLES30.glUniform2i(Gl.uniform(prog, "uRedOffset"), sensor.redOffset.first, sensor.redOffset.second)
        GLES30.glUniformMatrix3fv(Gl.uniform(prog, "uCamToTarget"), 1, false, ColorMath.toGlColumnMajor(camToTarget), 0)
        GLES30.glUniform1f(Gl.uniform(prog, "uExposure"), currentGain())
        GLES30.glUniform1i(Gl.uniform(prog, "uCurve"), p.shaderId)
        val g = PipelineShaders.DEVELOP_GROUP
        if (knockNow and 8 == 0) GLES31.glDispatchCompute((outW + g - 1) / g, (outH + g - 1) / g, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
        stage(3)
        if (activeCleanup() >= 2) logColourNrMotion()
    }

    // ---- The short way: a full-size clip, and without colour NR a 2K one ([quadSuper]) and the viewfinder between
    // clips (see QuadPath); its first pass alone: with colour NR, 2K clips and the viewfinder ([quadHalf]) ----

    /** Debug (adb quads=false): such clips take the passes they had before 2026-12-22, to compare. */
    @Volatile var quadsOn = true
    /** Debug (adb quadsidle=false): only clips go the short way, not the viewfinder between them. */
    @Volatile var quadsIdle = true
    /** Debug (adb quadsnr=false): clips with colour NR take the passes they had before. */
    @Volatile var quadsNr = true
    /** Debug (adb quadshalf=false): what's developed at half size starts with the passes it had before. */
    @Volatile var quadsHalf = true
    /** Debug (adb quads2k=false): 2K clips without colour NR go the way they go with it ([quadHalf]). */
    @Volatile var quads2k = true
    /** Debug (adb quadcheck=true): the next viewfinder frame developed both ways at full size; the event log says what they differ by. */
    @Volatile var quadCheck = false
    private var quadPath: QuadPath? = null
    /** What can fail on its own: all of the short way, or only what colour NR has there, or [quadHalf], or [quadSuper]. */
    private enum class QuadPart(val said: String) { ALL(""), NR(" with colour NR"), HALF(" at half size"), SUPERPIXEL(" in 2K") }
    /** What this GPU can't, or had no memory for: not looked at again by this renderer. */
    private val quadsOut = java.util.EnumSet.noneOf(QuadPart::class.java)
    private fun quadsWithNr() = quadsNr && QuadPart.NR !in quadsOut
    /** This frame goes the short way, with these colours and dials ([quadSuper] has them too). */
    private var quadFrame = false
    private var quadColour: QuadPath.Colour? = null
    private var quadDials: QuadPath.Dials? = null
    private var quadNr: QuadPath.ColourNr? = null
    /** Its whole image is in viewTex / logTex as well (it couldn't be drawn straight into the encoder's surface). */
    private var quadWhole = false
    /** The screen shows its viewfinder image (else that whole one: zoomed in on a baked clip; a baked 2K clip's, always). */
    private var quadShows = false
    /** [compareWays] at work: the long way runs at full size, and writes the log and the view; [comparingNr] with colour NR, [comparingLog] of a clip that records log. */
    private var comparing = false
    private var comparingNr = false
    private var comparingLog = false
    /** On a made-up RAW ([tryQuads]): not at the gain the scene in front of the camera has. */
    private var trying = false

    /** What the short way is tried for: the viewfinder, a clip's log, look, and look with dials, [quadHalf], and a 2K clip's three. */
    private enum class QuadKind(val log: Boolean = false, val dials: Boolean = false, val superpixel: Boolean = false) {
        FINDER(dials = true), LOG(log = true), VIEW, DIALS(dials = true), HALF,
        SP_LOG(log = true, superpixel = true), SP_VIEW(superpixel = true), SP_DIALS(dials = true, superpixel = true)
    }
    /** The look on it: none, in its one baked table, or worked out per pixel, as while that's being baked ([bakedNow]). */
    private enum class QuadLook(val said: String) { NONE(""), BAKED(", look"), UNBAKED(", look unbaked") }
    /** [tryQuads] tries the look unbaked. */
    private var tryingUnbaked = false
    private var quadCompileNs = 0L
    /** What its programs are compiled for ([tryQuads]). */
    private val quadsCompiled = HashSet<String>()
    /** Per [quadCase], once asked: see [quadVerdict]. */
    private val quadOk = HashMap<Int, Boolean>()
    /** What was found out about this GPU, across starts of the app. */
    private val trialsOnce = lazy {
        GpuTrials(quadStore, "${GLES30.glGetString(GLES30.GL_RENDERER)} ${GLES30.glGetString(GLES30.GL_VERSION)} %08x ".format(QuadShaders.revision))
    }
    private val trials by trialsOnce

    /**
     * Whether this frame can go the short way: tried on this phone before ([tryQuads]), and between
     * clips ([rec] null) only for the viewfinder without colour NR, in a clip at full size. Asked for
     * every frame, so a clip can change over (colour NR shed when hot).
     */
    private fun quadsFor(rec: Recording?): Boolean {
        if (!quadsOn || QuadPart.ALL in quadsOut || photo != null || knockNow and KNOCK_LONG_WAY != 0 || quadVerdict(QuadKind.FINDER) != true) return false
        val nr = nrNow()
        if (rec == null) {
            if (!quadsIdle || !activeSuperpixel() || pendingLogCapture != null || nr != 0 && !quadsForBuffers(nr)) return false
        } else if (rec.failed || rec.superpixel || rec.scaled || nr != 0 && !quadsWithNr() ||
            quadVerdict(if (!rec.bakeLut) QuadKind.LOG else if (finishOn()) QuadKind.DIALS else QuadKind.VIEW, nr = nr) != true) return false
        // Usually compiled between clips; not for a clip whose log profile changes: one program a
        // frame then (~1 ms each from the driver's cache), the frame going the long way.
        return try {
            !(quadPath ?: QuadPath(w, h, sensor.redOffset).also { quadPath = it }).compileNext(profile.shaderId, nrVariant(nr))
        } catch (e: Exception) {
            quadsFailed(e, quadPart(nr != 0))
        }
    }

    /** Whether a full-size clip begun now has its frames go the short way: tried on this phone, with these settings, and found the same. */
    private fun quadsServe(bakeLut: Boolean): Boolean {
        val nr = nrNow()
        return quadsOn && QuadPart.ALL !in quadsOut && quadVerdict(QuadKind.FINDER) == true && (nr == 0 || quadsWithNr()) &&
            quadVerdict(if (!bakeLut) QuadKind.LOG else if (finishOn()) QuadKind.DIALS else QuadKind.VIEW, nr = nr) == true
    }
    /** Debug (adb scaledshort=false): clips smaller than the image go the long way, as before 2026-12-25. */
    @Volatile var scaledShort = true

    /**
     * The viewfinder with colour NR is [quadsForHalf]'s. Where that isn't to be, it goes the short way without colour NR for the
     * seconds it takes to try the camera's own buffers ([tryCameraBuffer]): full-size clips read those too.
     */
    private fun quadsForBuffers(nr: Int) = rawVerdict == null && !rawCopy && quadsWithNr() &&
        (!quadsHalf || QuadPart.HALF in quadsOut || quadVerdict(QuadKind.HALF, nr = nr) == false)

    /**
     * This frame of a 2K clip goes the short way: developed by one draw from the camera's own buffer into the image
     * that both the encoder and the screen take ([QuadPath.superpixel]), and with dials four small passes and
     * one more draw between.
     */
    private var quadSuper = false

    /** Whether [rec]'s frames can be [quadSuper]s, their programs apart: as [quadsFor], tried on this phone before. */
    private fun superpixelOn(rec: Recording) = nrNow() == 0 && superpixelWithoutNr(rec)
    private fun superpixelWithoutNr(rec: Recording) = rec.superpixel && !rec.failed && quadsOn && quads2k && QuadPart.ALL !in quadsOut && QuadPart.SUPERPIXEL !in quadsOut &&
        quadVerdict(if (!rec.bakeLut) QuadKind.SP_LOG else if (finishOn()) QuadKind.SP_DIALS else QuadKind.SP_VIEW) == true

    /** Whether this frame can be one. A still from the clip or a look's preview wants images that way doesn't make: the frame it's of goes [quadHalf]'s. */
    private fun quadsForSuperpixel(rec: Recording?): Boolean {
        if (rec == null || photo != null || pendingSnap != null || pendingLogCapture != null || knockNow and KNOCK_LONG_WAY != 0 || !superpixelOn(rec)) return false
        return try {
            !(quadPath ?: QuadPath(w, h, sensor.redOffset).also { quadPath = it }).compileNextSuperpixel()
        } catch (e: Exception) {
            quadsFailed(e, QuadPart.SUPERPIXEL)
        }
    }

    /** A [quadSuper]'s passes; false: they failed, and the frame goes the way it did before. */
    private fun runSuperpixel(meta: FrameMeta?, prepWb: FloatArray, rec: Recording): Boolean = try {
        val q = quadPath!!
        Gl.clearErrors() // see quadsRefused
        val colour = quadColours(meta)
        val dials = if (rec.bakeLut && finishOn()) currentDials() else null
        quadColour = colour
        quadDials = dials
        superpixel(q, meta, prepWb, colour, rec.bakeLut, dials, spViewTex, fine = !rec.recorder.config.codec.tenBit || quadMap(rec) == null) {
            if (rawSource != rawTex) rawBuffers?.given() // nothing after this reads it
            rawRead()
            stage(2)
        }
        stage(3)
        true
    } catch (e: Exception) {
        quadsFailed(e, QuadPart.SUPERPIXEL)
    }

    /** The frame into [QuadPath.whole] ([fine]: see there), with [dials] by way of [half], an image of half floats; [read]: the RAW has been. */
    private fun superpixel(q: QuadPath, meta: FrameMeta?, prepWb: FloatArray, colour: QuadPath.Colour, view: Boolean, dials: QuadPath.Dials?, half: Int, fine: Boolean, read: () -> Unit = {}) {
        q.superpixel(rawSource, shadingTex, quadBlack(meta), meta?.whiteLevel ?: 1023f, prepWb, fix = activeCleanup() >= 1, colour, view, half = if (dials != null) half else 0, fine)
        read()
        if (dials != null) q.superpixelDials(half, dials)
    }

    /**
     * This frame is developed at half size from the short way's image of quads: with colour NR a 2K clip and the
     * viewfinder. One pass draws the image, from the camera's own buffer; the mosaic takes a copy of the
     * RAW and a pass at 32 bits a pixel. The passes after develop are the long way's.
     */
    private var quadHalf = false
    /** The develop pass from it: Quality colour NR; Fast, or none (Quality's waits between threads are for nothing then). */
    private val halfPrograms = IntArray(2)
    private fun halfProgram(i: Int = if (nrNow() == 1) 0 else 1): Int {
        if (halfPrograms[i] == 0) halfPrograms[i] = Gl.computeProgram(PipelineShaders.developQuads(fast = i == 1))
        return halfPrograms[i]
    }
    /** This frame's. */
    private var halfNow = 0

    /** Whether this frame can be a [quadHalf]: as [quadsFor], tried on this phone before. */
    private fun quadsForHalf(rec: Recording?): Boolean {
        if (!quadsOn || !quadsHalf || QuadPart.ALL in quadsOut || QuadPart.HALF in quadsOut || photo != null || !activeSuperpixel() ||
            rec == null && !quadsIdle || knockNow and KNOCK_LONG_WAY != 0 || quadVerdict(QuadKind.HALF, nr = nrNow()) != true) return false
        if (quadPath == null) quadPath = QuadPath(w, h, sensor.redOffset)
        return true
    }

    /** A [quadHalf]'s first pass; false: it failed, and the frame goes the long way. */
    private fun prepHalf(meta: FrameMeta?, prepWb: FloatArray): Boolean = try {
        val q = quadPath!!
        halfNow = halfProgram()
        q.compileFirst(nr = nrNow() != 0) // usually there already; if not, in here, where it may fail
        q.releaseRest()
        Gl.clearErrors()
        if (knockNow and 2 == 0) quadPrep(q, meta, prepWb)
        Gl.check("the short way's first pass")
        if (rawSource != rawTex) rawBuffers?.given()
        rawHanded()
        rawRead()
        true
    } catch (e: Exception) {
        if (rawSource != rawTex && rawVerdict == null) { // while the camera's buffers are being tried: give up those, not this
            rawDecided(false, "not here ($e)")
            false
        } else quadsFailed(e, QuadPart.HALF)
    }

    /** [nrNow] for [QuadPath.compileNext]. */
    private fun nrVariant(nr: Int) = if (nr == 0 || !quadsWithNr()) null else nr == 2

    /** All of the short way's programs [rec] may need at once: it comes from another lens, whose camera is still opening. */
    private fun compileQuads(rec: Recording) {
        // A 2K clip may need both: a still from it goes by half, and so does colour NR until it switches itself off.
        val half = quadsForHalf(rec)
        val superpixel = superpixelWithoutNr(rec)
        if (!half && !superpixel && (!quadsOn || QuadPart.ALL in quadsOut || rec.superpixel || quadVerdict(QuadKind.FINDER) != true)) return
        val nr = nrNow()
        val variant = nrVariant(nr)
        var part = quadPart(variant != null)
        try {
            val q = quadPath ?: QuadPath(w, h, sensor.redOffset).also { quadPath = it }
            if (half) {
                part = QuadPart.HALF
                if (nr == 1) halfProgram(0)
                halfProgram(1) // Quality's clip takes it once colour NR switches itself off
                q.compileFirst(nr != 0)
            }
            if (superpixel) {
                part = QuadPart.SUPERPIXEL
                while (!releasing && q.compileNextSuperpixel()) Unit
            }
            if (!half && !superpixel) while (!releasing && q.compileNext(profile.shaderId, variant)) Unit
        } catch (e: Exception) {
            quadsFailed(e, part)
        }
    }

    private fun quadPart(nr: Boolean) = if (nr) QuadPart.NR else QuadPart.ALL

    /** While at [part]: that is given up from now on. */
    private fun quadsFailed(e: Exception, part: QuadPart): Boolean {
        EventLog.log("The short way through the GPU doesn't work here${part.said}: the long one from now on", e)
        quadsOut += part
        quadFrame = false
        quadSuper = false
        quadPath?.release()
        return false
    }

    /** The driver refused one of this frame's draws the short way: the frame is lost rather than recorded as whatever its buffer held. */
    private fun quadsRefused(rec: Recording): Boolean {
        val error = GLES30.glGetError()
        if (error == GLES30.GL_NO_ERROR) return false
        quadsFailed(IllegalStateException("GL error 0x${error.toString(16)} in a clip"), if (quadSuper) QuadPart.SUPERPIXEL else quadPart(quadNr != null))
        if (!rec.preroll) rec.dropped++
        return true
    }

    /** The passes of the short way up to the draws into the encoder's surface and the viewfinder's image; false (and never again) when they fail here. */
    private fun runQuads(meta: FrameMeta?, prepWb: FloatArray, rec: Recording?): Boolean = try {
        val q = quadPath!!
        Gl.clearErrors() // see quadsRefused
        val colour = quadColours(meta)
        // Recording log: none on the viewfinder either.
        val dials = if (rec?.bakeLut != false && finishOn()) currentDials() else null
        val nr = if (rec != null && activeCleanup() >= 2) quadColourNr(meta, onLog = !rec.bakeLut) else null
        if (rec == null) {
            q.releaseView()
            if (activeCleanup() < 2) releaseHistory()
        }
        quadColour = colour
        quadDials = dials
        quadNr = nr
        quadWhole = false
        if (knockNow and 2 == 0) quadPrep(q, meta, prepWb)
        if (rawSource != rawTex) rawBuffers?.given() // nothing after this reads it
        rawHanded()
        rawRead()
        stage(2)
        if (nr != null) {
            updateColourChange(prepWb, meta, q)
            stage(4)
        }
        if (knockNow and 8 == 0) when {
            nr != null -> q.developNr(colour, dials, nr)
            dials == null -> Unit // the draws develop
            rec == null -> q.measure(colour, dials)
            else -> q.developForDials(colour, dials)
        }
        if (dials != null && knockNow and KNOCK_PYRAMID == 0) q.pyramid(dials)
        stage(3)
        if (nr != null) logColourNrMotion()
        true
    } catch (e: Exception) {
        quadsFailed(e, quadPart(rec != null && activeCleanup() >= 2))
    }

    private fun currentDials() = QuadPath.Dials(photoTexture, photoClarity, photoDehaze)

    private fun quadColours(meta: FrameMeta?): QuadPath.Colour {
        val p = profile
        val baked = bakedNow() // one answer for the whole frame: a program can have it written in
        return QuadPath.Colour(colourMatrix(meta, p), currentGain(), p.shaderId, oneTable = baked && lutEnabled) { setViewUniforms(it, p, baked) }
    }

    /** This frame's colour NR the short way: the history and the numbers the long way's has, so a clip can change from one to the other. */
    private fun quadColourNr(meta: FrameMeta?, onLog: Boolean) =
        QuadPath.ColourNr(fastNr(), onLog, set = { setColourNr(it, meta, w, h, profile) }, colours = { history[historyRead] })

    private fun quadPrep(q: QuadPath, meta: FrameMeta?, prepWb: FloatArray) =
        q.prep(rawSource, shadingTex, quadBlack(meta), meta?.whiteLevel ?: 1023f, prepWb, shadingMost, fix = activeCleanup() >= 1)

    /** The black level from 2×2 positions to R, G_even, G_odd, B. */
    private fun quadBlack(meta: FrameMeta?): FloatArray {
        val (rx, ry) = sensor.redOffset
        val b = meta?.blackLevel ?: FloatArray(4)
        return FloatArray(4) { b[((ry + (it shr 1)) and 1) * 2 + ((rx + it) and 1)] }
    }

    /**
     * The encoder's frame as pixels of the image (QuadPath.draw's map), or null where it isn't one
     * to one: zoomed, shaken, another lens's size, or drawn in a second context.
     */
    private fun quadMap(rec: Recording): IntArray? {
        if (rec.ownContext || zoom > 1.0005f || debugShakePx > 0 || rec.quarterTurns % 2 != 0) return null
        val (cx, cy, cw, ch) = rec.crop
        val w = if (rec.superpixel) w / 2 else w
        val h = if (rec.superpixel) h / 2 else h
        val x = (cx * w).roundToInt()
        val y = (cy * h).roundToInt()
        if (abs(cx * w - x) > 0.01f || abs(cy * h - y) > 0.01f || abs(cw * w - rec.outW) > 0.01f || abs(ch * h - rec.outH) > 0.01f) return null
        // The surface's row 0 is the picture's bottom; the front camera's half turn turns both axes.
        val turned = rec.quarterTurns == 2
        val back = rec.mirror != turned
        return intArrayOf(if (back) x + rec.outW - 1 else x, if (turned) y else y + rec.outH - 1, if (back) -1 else 1, if (turned) 1 else -1)
    }

    /** What trying the short way for [kind], with the settings there are now, gave on this phone: whether the pictures were the same; null: not tried. */
    private fun quadVerdict(kind: QuadKind, look: QuadLook = quadLook(kind), nr: Int = 0) =
        quadOk[quadCase(kind, look, nr)] ?: trials.verdict(quadName(kind, look, nr))?.also { quadOk[quadCase(kind, look, nr)] = it }
    private fun quadLook(kind: QuadKind) =
        if (kind.log || kind == QuadKind.HALF || !lutEnabled) QuadLook.NONE else if (bakedNow()) QuadLook.BAKED else QuadLook.UNBAKED
    /** [kind] and the settings that take other turns in its shaders, or other shaders: each tried when it's first used. */
    private fun quadCase(kind: QuadKind, look: QuadLook, nr: Int) =
        (((profile.shaderId * 2 + (if (activeCleanup() >= 1) 1 else 0)) * QuadLook.entries.size + look.ordinal) * QuadKind.entries.size + kind.ordinal) * 3 + nr
    private fun quadName(kind: QuadKind, look: QuadLook, nr: Int) = "$kind of ${profile.name}" + (if (activeCleanup() >= 1) ", pixel fix" else "") +
        look.said + arrayOf("", ", colour NR", ", fast colour NR")[nr] + ", red at ${sensor.redOffset.first}${sensor.redOffset.second}"
    /** What there's no verdict for with the settings there are now, if anything. */
    private fun quadUntried(): Triple<QuadKind, QuadLook, Int>? {
        for (nr in setOf(0, nrNow())) for (look in QuadLook.entries) for (kind in QuadKind.entries) {
            val half = kind == QuadKind.HALF
            val asked = if (half) quadsHalf && QuadPart.HALF !in quadsOut else if (kind.superpixel) nr == 0 && superpixelAsked()
            else nr == 0 || quadsWithNr() && kind != QuadKind.FINDER
            val has = if (kind.log || half) look == QuadLook.NONE else (look != QuadLook.NONE) == lutEnabled
            if (asked && has && quadVerdict(kind, look, nr) == null) return Triple(kind, look, nr)
        }
        return null
    }
    /** Clips are set to 2K: only then is its short way tried and compiled. */
    private fun superpixelAsked() = superpixel && quads2k && QuadPart.SUPERPIXEL !in quadsOut
    /** All that a trial's two ways ask for on their own: if it changed in between, they needn't agree. */
    private fun lookNow() = listOf(currentViewKey(), lutEnabled, profile, saturation, vibrance, activeCleanup() >= 1, nrNow())

    /**
     * Between clips, a step at a time so the viewfinder hardly notices: the short way's programs
     * compiled, one a frame, and on a phone (driver, version of the shaders) it hasn't run on, the
     * way tried: a made-up RAW with something of everything in it developed both ways, and used
     * only where the pictures are the same ([quadVerdict]). Other GPUs can't all be tested on a desk, and a
     * shader some driver gets wrong would otherwise show up as someone's ruined clip. Before the
     * frame's own upload: it uses the same images.
     */
    private fun tryQuads(meta: FrameMeta?) {
        if (meta == null || QuadPart.ALL in quadsOut || photo != null || releasing) return
        var doing = ""
        var part = QuadPart.ALL
        val t0 = SystemClock.elapsedRealtimeNanos()
        try {
            val q = quadPath ?: if (QuadPath.possible(w, h)) QuadPath(w, h, sensor.redOffset).also { quadPath = it } else {
                EventLog.log("Everything goes the long way through the GPU: it has no 16-bit fixed-point images")
                quadsOut += QuadPart.ALL
                return
            }
            val variant = nrVariant(nrNow())
            for ((wanted, needs) in listOfNotNull("" to QuadPart.ALL, variant?.let { (if (it) " with fast colour NR" else " with colour NR") to QuadPart.NR },
                if (superpixelAsked()) " in 2K" to QuadPart.SUPERPIXEL else null)) {
                val shaders = "shaders for ${profile.name}$wanted"
                if (shaders in quadsCompiled) continue
                part = needs
                val before = trials.verdict(shaders)
                if (before == false || before == null && !trials.begin(shaders)) {
                    quadsOut += if (trials.down) QuadPart.ALL else part
                    return
                }
                if (before == null) doing = shaders
                if (if (part == QuadPart.SUPERPIXEL) q.compileNextSuperpixel() else q.compileNext(profile.shaderId, variant.takeIf { part == QuadPart.NR })) {
                    quadCompileNs += SystemClock.elapsedRealtimeNanos() - t0
                    return
                }
                if (before == null) trials.decided(shaders, true)
                doing = ""
                quadsCompiled += shaders
            }
            if (quadsHalf && QuadPart.HALF !in quadsOut) {
                part = QuadPart.HALF
                // Both now, rather than one in a clip whose colour NR switches itself off.
                val i = if (halfPrograms[1] == 0 && quadVerdict(QuadKind.HALF) == true) 1
                else if (halfPrograms[0] == 0 && nrNow() == 1 && quadVerdict(QuadKind.HALF, nr = 1) == true) 0 else -1
                if (i >= 0) {
                    halfProgram(i)
                    quadCompileNs += SystemClock.elapsedRealtimeNanos() - t0
                    return
                }
            }
            if (quadCompileNs > 0) {
                android.util.Log.i("AuthRec", "short way: programs compiled in %.0f ms".format(quadCompileNs / 1e6))
                quadCompileNs = 0
            }
            val (kind, onLook, nr) = quadUntried() ?: return
            finderLast = 0L // a trial holds this thread: no time to judge the viewfinder by
            if (onLook == QuadLook.BAKED && !bakedNow()) return // on its way
            val name = quadName(kind, onLook, nr)
            if (!trials.begin(name)) {
                if (trials.down) quadsOut += QuadPart.ALL // what was found to work, too
                return
            }
            doing = name
            part = if (kind == QuadKind.HALF) QuadPart.HALF else if (kind.superpixel) QuadPart.SUPERPIXEL else quadPart(nr != 0)
            trying = true
            tryingUnbaked = onLook != QuadLook.BAKED // else a bake that comes in between would tell the two ways apart
            val look = lookNow()
            val wb = floatArrayOf(2f, 1f, 1f, 1.8f)
            // Dehaze below 0 is a bloom, other maths than above.
            val tried = (if (kind.dials) listOf(-0.66f, 0.5f) else listOf(0f)).map {
                if (releasing) return
                compareWays(kind, meta, wb, QuadPath.Dials(0.3f, 0.2f, it), 768, 768, if (nr == 0) 0 else 2) { i -> q.drawPattern(rawTex, meta.blackLevel, meta.whiteLevel, i) }
            }
            if (lookNow() != look) return // again with the next frame
            val same = tried.all { it.same(kind == QuadKind.FINDER) }
            EventLog.log("Short way through the GPU, tried for $name: ${tried.joinToString("; ")}: ${if (same) "used" else "NOT used"} (${(SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000} ms)")
            trials.decided(name, same)
        } catch (e: Exception) {
            trials.failed(doing)
            quadsFailed(e, part)
        } finally {
            if (trying) quadPath?.release()
            trying = false
            tryingUnbaked = false
        }
    }

    /**
     * [quadCheck]: the viewfinder's frame, just developed, developed both ways at full size and compared
     * but for the outermost two pixels, where the long way's demosaic takes the wrong colours' neighbours.
     */
    private fun checkQuads(meta: FrameMeta) {
        val nr = nrNow()
        if (recording != null || photo != null || quadPath?.compileNext(profile.shaderId, nrVariant(nr)) != false) return
        quadCheck = false
        for (withNr in if (nr == 0 || !quadsWithNr()) listOf(false) else listOf(false, true)) for (kind in QuadKind.entries) {
            if (withNr && (kind == QuadKind.FINDER || kind.superpixel)) continue
            val found = runCatching { compareWays(kind, meta, FloatArray(4) { meta.wbGains[it] * wbShift[it] }, currentDials(), w, h, if (withNr) 4 else 0) }
            EventLog.log("Short way against long way, this frame at gain ${"%.2f".format(currentGain())}, $kind${if (withNr) arrayOf("", " with colour NR", " with fast colour NR")[nr] else ""}: ${found.getOrElse { "failed: $it" }}")
        }
        quadPath?.release()
    }

    /**
     * The RAW in rawTex with [meta] and white balance [prepWb], developed both ways as [kind] would
     * be; compared over the [cw]×[ch] pixels in the middle, but for the image's outermost two.
     * With [nrFrames] each way gets that many frames with colour NR, its history starting anew, and the last is compared
     * (an even number: Fast reads its history at alternating corners); [raw] draws frame n of them.
     */
    private fun compareWays(kind: QuadKind, meta: FrameMeta, prepWb: FloatArray, dials: QuadPath.Dials, cw: Int, ch: Int, nrFrames: Int, raw: (Int) -> Unit = {}): QuadPath.Difference {
        val q = quadPath!!
        val nr = nrFrames > 0
        var finished: FinishTarget? = null
        /** [QuadKind.HALF]'s view and log from the quads, beside the long way's in spViewTex and spLogTex; the first also a 2K clip's view before its dials. */
        val halfOut = IntArray(2)
        rawSource = rawTex
        comparing = true
        comparingNr = nr
        comparingLog = kind == QuadKind.LOG
        /** [frame] for each frame of one way. */
        fun frames(frame: () -> Unit) {
            if (nr) {
                historyFresh = true
                changeFresh = true
            }
            for (i in 0 until maxOf(nrFrames, 1)) {
                raw(i)
                frame()
            }
        }
        try {
            val finder = kind == QuadKind.FINDER
            val half = finder || kind == QuadKind.HALF || kind.superpixel
            if (fastNr()) needFast()
            val target = if (half) DevelopTarget(if (fastNr()) fastSuperpixelProgram else superpixelProgram, spViewTex, spLogTex, w / 2, h / 2)
            else DevelopTarget(if (fastNr()) fastDevelopProgram else developProgram, viewTex, logTex, w, h)
            frames {
                prepRaw(meta, prepWb)
                if (nr) updateColourChange(prepWb, meta)
                develop(meta, target)
            }
            if (kind.dials) finished = FinishTarget(target.width, target.height).also { applyFinish(target.view, it, viewOctave = if (half) 1 else 0, dials) }
            Gl.clearErrors()
            val colour = quadColours(meta)
            val withDials = if (finished != null) dials else null
            if (kind == QuadKind.HALF || kind == QuadKind.SP_DIALS) for (i in 0..1) halfOut[i] = Gl.texture2D(GLES30.GL_RGBA16F, w / 2, h / 2, linear = false)
            if (kind.superpixel) {
                superpixel(q, meta, prepWb, colour, view = !kind.log, withDials, halfOut[0], fine = false)
                if (kind.log) q.superpixelLook(colour, w / 2, h / 2) // the viewfinder's, only to have been drawn
            } else frames {
                quadPrep(q, meta, prepWb)
                if (nr) updateColourChange(prepWb, meta, q)
                if (kind == QuadKind.HALF) develop(meta, DevelopTarget(halfProgram(), halfOut[0], halfOut[1], w / 2, h / 2))
                else if (nr) q.developNr(colour, withDials, quadColourNr(meta, comparingLog))
            }
            if (withDials != null && !kind.superpixel) {
                if (finder) q.measure(colour, dials) else if (!nr) q.developForDials(colour, dials)
                q.pyramid(dials)
            }
            if (finder) q.viewfinder(colour, dials, null, w / 2, h / 2)
            Gl.check("the short way")
            val difference = QuadPath.Difference()
            val image = finished?.out ?: if (kind.log) target.log else target.view
            val width = minOf(cw, target.width - 4)
            val height = minOf(ch, target.height - 4)
            // The long way's image, the short way's (0: drawn), and whether that's a view. With colour NR on the log its view too, what
            // a still from such a clip shows. (The viewfinder's image in a clip with colour NR is the one thing never compared: the
            // long way's is made another way.)
            val pairs = when {
                kind == QuadKind.HALF -> listOf(Triple(target.view, halfOut[0], true), Triple(target.log, halfOut[1], false))
                nr && comparingLog -> listOf(Triple(target.log, 0, false), Triple(target.view, 0, true))
                else -> listOf(Triple(image, if (finder) q.small else if (kind.superpixel) q.whole else 0, !kind.log))
            }
            for ((long, short, view) in pairs) for (y in 0 until height step COMPARE_ROWS) {
                q.compare(difference, long, short, colour, view, withDials,
                    (target.width - width) / 2, (target.height - height) / 2 + y, width, minOf(COMPARE_ROWS, height - y))
            }
            // What a zoomed clip does, and in 2K one of 8 bits: into half floats, which not every GPU draws into.
            if (kind.superpixel) {
                superpixel(q, meta, prepWb, colour, view = !kind.log, withDials, halfOut[0], fine = true)
                Gl.check("a 2K frame in half floats")
            } else if (!half) q.tryDrawInto(image, colour, kind != QuadKind.LOG, withDials)
            return difference
        } finally {
            comparing = false
            comparingNr = false
            comparingLog = false
            if (nr) { // the viewfinder's own colour NR starts over
                historyFresh = true
                changeFresh = true
            }
            finished?.release()
            GLES30.glDeleteTextures(2, halfOut, 0) // 0s are ignored
        }
    }

    /**
     * The size of the short way's viewfinder image: the whole image as large as the screen shows it
     * (one resampling, and no pixels made that aren't shown), at most a colour per quad; that
     * also where the two are so close that noise would beat ([beatsWithNoise]).
     */
    private fun quadViewSize(place: Placement, quarter: Boolean): Pair<Int, Int> {
        val shown = if (quarter) place.h / place.showY else place.w / place.showX
        // Peaking looks at the image's own pixels: the size it's used to. Between clips too: made at the
        // shown size its noise is averaged before the look rather than after, with a steep one 5-10 % more grain.
        if (recording == null || zoom > 1.0005f || peaking || shown >= w / 2 || beatsWithNoise(w / 2 / shown)) return w / 2 to h / 2
        return shown.roundToInt() to (shown * h / w).roundToInt()
    }

    // ---- Temporal colour noise reduction (see PipelineShaders.developBase) ----

    /**
     * Two history images (read one, write the other, swap) at half the develop output's size
     * (one colour per 2×2 quad, see PipelineShaders.developB); [historyW]×[historyH] is the output size.
     */
    private val history = IntArray(2)
    private var historyW = 0
    private var historyH = 0
    private var historyRead = 0
    private var historyFresh = true
    private var historyProfile: LogProfile? = null
    private var historyOnLog = false
    /** 1×1 stand-in bound while colour NR is off, so the shader never sees an empty unit. */
    private var noHistory = 0
    // Colour NR's change test (PipelineShaders.coarseColour, colourChange): this frame's 4×4 block
    // colours, and the running colour of each 8×8 / 16×16 window (read one, write the other).
    private var blocksTex = 0
    private var keepTex = 0
    private val model8 = IntArray(2)
    private val model16 = IntArray(2)
    private var modelWrite = 0
    private var changeFresh = true
    /** Per frame (alternating slots): the windows' summed z² for the develop pass, and their noise scales (debug). */
    private var motionBuffer = 0
    private var motionSlot = 0
    /** Debug (adb nrdebug=true): log the frame-wide motion measure now and then. */
    @Volatile var nrDebug = false
    private var nrDebugFrames = 0

    /** Colour NR's change test on the prepared RAW: linearTex, or the short way's [quads]. */
    private fun updateColourChange(prepWb: FloatArray, meta: FrameMeta?, quads: QuadPath? = null) {
        val bw = w / 4
        val bh = h / 4
        if (blocksTex == 0) {
            blocksTex = Gl.texture2D(GLES30.GL_RGBA16F, bw, bh, linear = false)
            keepTex = Gl.texture2D(GLES30.GL_RGBA16F, bw, bh, linear = true)
            for (i in 0..1) {
                model8[i] = Gl.texture2D(GLES30.GL_RGBA16F, bw, bh, linear = false)
                model16[i] = Gl.texture2D(GLES30.GL_RGBA16F, bw, bh, linear = false)
            }
            changeFresh = true
        }
        val groups = intArrayOf((bw + 15) / 16, (bh + 15) / 16)
        if (quads != null) quads.blocks(blocksTex) else {
            GLES30.glUseProgram(coarseProgram)
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex)
            GLES31.glBindImageTexture(0, blocksTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES30.glUniform2i(Gl.uniform(coarseProgram, "uRedOffset"), sensor.redOffset.first, sensor.redOffset.second)
            GLES31.glDispatchCompute(groups[0], groups[1], 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        }

        modelWrite = 1 - modelWrite
        motionSlot = 1 - motionSlot
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, motionBuffer)
        GLES30.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, motionSlot * 4, 4, zeroInts(1))
        GLES30.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, (2 + motionSlot) * 4, 4, zeroInts(1))
        GLES30.glUseProgram(changeProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, blocksTex)
        Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, shadingTex)
        Gl.bindTexture(2, GLES30.GL_TEXTURE_2D, model8[1 - modelWrite])
        Gl.bindTexture(3, GLES30.GL_TEXTURE_2D, model16[1 - modelWrite])
        GLES31.glBindImageTexture(0, model8[modelWrite], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glBindImageTexture(1, model16[modelWrite], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glBindImageTexture(2, keepTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES30.glUniform4fv(Gl.uniform(changeProgram, "uWb"), 1, prepWb, 0)
        val (ns, no) = rawNoise(meta)
        GLES30.glUniform2f(Gl.uniform(changeProgram, "uNoiseRaw"), ns, no)
        GLES30.glUniform1i(Gl.uniform(changeProgram, "uFresh"), if (changeFresh) 1 else 0)
        GLES30.glUniform1i(Gl.uniform(changeProgram, "uSlot"), motionSlot)
        GLES30.glUniform2i(Gl.uniform(changeProgram, "uRawSize"), w, h)
        GLES31.glDispatchCompute(groups[0], groups[1], 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        changeFresh = false
    }

    /** Debug: the frame-wide motion measure of the frame just developed (stalls the GPU; adb only). */
    private fun logColourNrMotion() {
        if (!nrDebug || blocksTex == 0 || ++nrDebugFrames % 30 != 0) return
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, motionBuffer)
        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 16, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            ?: return
        mapped.order(ByteOrder.nativeOrder())
        val sum = mapped.getInt(motionSlot * 4).toLong() and 0xffffffffL
        val scales = mapped.getInt((2 + motionSlot) * 4).toLong() and 0xffffffffL
        GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        val windows = 16.0 * (w / 4) * (h / 4)
        val excess = sum / windows - 2.0
        android.util.Log.i("AuthRec", "colour NR: motion excess %.2f (0 still, 1-3 moving), strength %.2f, noise vs profile ×%.2f".format(
            excess, 1 - 0.7 * smoothstep(1.0, 3.0, excess), scales / windows))
    }

    private fun smoothstep(a: Double, b: Double, x: Double): Double {
        val t = ((x - a) / (b - a)).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    /** Noise of normalised RAW at brightness x: x · S + O (SENSOR_NOISE_PROFILE, else an estimate). */
    private fun rawNoise(meta: FrameMeta?): Pair<Float, Float> =
        meta?.noise?.let { it[0] to it[1] } ?: fallbackNoise(meta?.iso ?: 400)

    private fun zeroInts(n: Int): ByteBuffer = ByteBuffer.allocateDirect(4 * n).order(ByteOrder.nativeOrder())

    private fun setColourNr(prog: Int, meta: FrameMeta?, outW: Int, outH: Int, p: LogProfile) {
        if (activeCleanup() < 2) {
            // Shed mid-clip: keep the textures until the recording ends. Freeing ~70 MB under a
            // GPU that is already behind is no help, and they're needed again right after.
            if (recording == null) releaseHistory()
            for (unit in 2..3) Gl.bindTexture(unit, GLES30.GL_TEXTURE_2D, noHistory)
            GLES31.glBindImageTexture(2, noHistory, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES30.glUniform1i(Gl.uniform(prog, "uTnr"), 0)
            GLES30.glUniform1i(Gl.uniform(prog, "uTnrOnLog"), 0)
            return
        }
        ensureHistory(outW, outH)
        // The history holds the colour of what's recorded: the clean log when recording log,
        // else the view (preview, baked recordings). Another target or profile: start over.
        val onLog = recording?.bakeLut == false || comparingLog
        if (historyProfile != p || historyOnLog != onLog) {
            historyProfile = p
            historyOnLog = onLog
            historyFresh = true
        }
        GLES30.glUniform1i(Gl.uniform(prog, "uTnrOnLog"), if (onLog) 1 else 0)
        Gl.bindTexture(2, GLES30.GL_TEXTURE_2D, history[historyRead])
        // A photo's passes don't read the change test (uStill), which hasn't run for them.
        Gl.bindTexture(3, GLES30.GL_TEXTURE_2D, if (keepTex != 0) keepTex else noHistory)
        GLES30.glUniform1i(Gl.uniform(prog, "uSlot"), motionSlot)
        GLES30.glUniform1f(Gl.uniform(prog, "uWindows"), ((w / 4) * (h / 4)).toFloat())
        GLES31.glBindImageTexture(2, history[1 - historyRead], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES30.glUniform1i(Gl.uniform(prog, "uTnr"), if (historyFresh) 2 else 1)
        historyFresh = false
        historyRead = 1 - historyRead
        val still = photo?.final == true
        GLES30.glUniform1i(Gl.uniform(prog, "uStill"), if (still) 1 else 0)
        GLES30.glUniform1f(Gl.uniform(prog, "uTnrAlpha"), if (still) PHOTO_NR_ALPHA else if (activeCleanup() >= 3) TNR_STRONG else TNR_NORMAL)
        // Sensor noise for normalised RAW (S·x + O), carried through the prep pass's white
        // balance and shading gains (~1.8 on average: variance scales by gain × S and gain² × O).
        val (ns, no) = rawNoise(meta)
        GLES30.glUniform2f(Gl.uniform(prog, "uNoise"), ns * NR_GAIN, no * NR_GAIN * NR_GAIN)
    }

    /** History images for a develop output of [outW]×[outH] (new ones start over). */
    private fun ensureHistory(outW: Int, outH: Int) {
        val fast = fastNr()
        if (historyW == outW && historyH == outH && historyFast == fast) return
        if (historyW != 0) {
            GLES30.glDeleteTextures(2, history, 0)
            historyW = 0
        }
        // Quality: one colour per 2×2 quad, sampled bilinearly (the colour between quads comes out
        // smooth, like a 4:2:0 decode). Fast: one per pixel, its own layout, read as 2×2 means
        // (see PipelineShaders.fastNr).
        val (hw, hh) = if (fast) outW to outH else (outW + 1) / 2 to (outH + 1) / 2
        for (i in 0..1) history[i] = Gl.texture2D(GLES30.GL_RGBA16F, hw, hh, linear = true)
        historyW = outW
        historyH = outH
        historyFast = fast
        historyFresh = true
    }
    private var historyFast = false

    /**
     * For a lens that doesn't report SENSOR_NOISE_PROFILE: by ISO, roughly what the Xiaomi 12's main camera and 0.7x
     * report (1.8–2.0e-6, 6.8–7.8e-12). It was the X14 main camera's, a third of that; but it's small
     * extra sensors that report none: the 12's macro measured over four times that one (2026-12-25).
     */
    private fun fallbackNoise(iso: Int): Pair<Float, Float> = (iso * 1.9e-6f) to (iso * iso * 7.3e-12f)

    private fun releaseHistory() {
        if (blocksTex != 0) {
            GLES30.glDeleteTextures(2, intArrayOf(blocksTex, keepTex), 0)
            GLES30.glDeleteTextures(2, model8, 0)
            GLES30.glDeleteTextures(2, model16, 0)
            blocksTex = 0
        }
        if (historyW == 0) return
        GLES30.glDeleteTextures(2, history, 0)
        historyW = 0
        historyH = 0
    }

    /**
     * Binds the LUT (texture unit 1) and sets the view half's uniforms (PipelineShaders.viewCommon)
     * for [prog], with our log profile [p]: the baked view LUT when one matches the settings, else
     * the source LUT with eDR / conversion / strength done per pixel (while a bake catches up).
     */
    private fun setViewUniforms(prog: Int, p: LogProfile, baked: Boolean = bakedNow()) {
        Gl.bindTexture(1, GLES30.GL_TEXTURE_3D, if (baked) bakedTex else lutTex)
        // Writing the full-size log image costs ~100 MB of memory traffic a frame; skip it unless used.
        GLES30.glUniform1i(Gl.uniform(prog, "uWriteLog"), if (recording?.bakeLut == false || pendingLogCapture != null || photoNrPending || comparing) 1 else 0)
        GLES30.glUniform1i(Gl.uniform(prog, "uWriteView"), if (viewFromLog() || photoNrPending) 0 else 1)
        GLES30.glUniform1i(Gl.uniform(prog, "uUseLut"), if (lutEnabled) 1 else 0)
        if (baked) {
            GLES30.glUniform1i(Gl.uniform(prog, "uLutConvert"), 0)
            GLES30.glUniform1i(Gl.uniform(prog, "uTone"), 0)
            GLES30.glUniform1f(Gl.uniform(prog, "uLutSize"), bakedSize.toFloat())
            GLES30.glUniform1f(Gl.uniform(prog, "uLutStrength"), 1f)
            GLES30.glUniform1f(Gl.uniform(prog, "uSaturation"), saturation)
            GLES30.glUniform1f(Gl.uniform(prog, "uVibrance"), vibrance)
            return
        }
        val lutIn = lutInput?.takeIf { it != p }
        GLES30.glUniform1i(Gl.uniform(prog, "uLutConvert"), if (lutIn != null) 1 else 0)
        if (lutIn != null) {
            GLES30.glUniform1i(Gl.uniform(prog, "uLutCurve"), lutIn.shaderId)
            GLES30.glUniformMatrix3fv(Gl.uniform(prog, "uLutGamut"), 1, false,
                ColorMath.toGlColumnMajor(ColorMath.convert(p.primaries, lutIn.primaries)), 0)
        }
        val toneOn = abs(toneHighlights) > 0.001f || abs(toneShadows) > 0.001f
        GLES30.glUniform1i(Gl.uniform(prog, "uTone"), if (toneOn) 1 else 0)
        if (toneOn) {
            GLES30.glUniform1f(Gl.uniform(prog, "uToneHi"), toneHighlights)
            GLES30.glUniform1f(Gl.uniform(prog, "uToneLo"), toneShadows)
            val toXyz = ColorMath.rgbToXyz(p.primaries)
            GLES30.glUniform3f(Gl.uniform(prog, "uLumaW"), toXyz[3].toFloat(), toXyz[4].toFloat(), toXyz[5].toFloat())
        }
        GLES30.glUniform1f(Gl.uniform(prog, "uLutSize"), lutSize.toFloat())
        GLES30.glUniform1f(Gl.uniform(prog, "uLutStrength"), lutStrength)
        GLES30.glUniform1f(Gl.uniform(prog, "uSaturation"), saturation)
        GLES30.glUniform1f(Gl.uniform(prog, "uVibrance"), vibrance)
    }

    /** Whether the look as it's set now is in the one baked table ([ViewLut]); one that isn't yet is asked for. */
    private fun bakedNow(): Boolean {
        pendingBaked?.let { (key, lut) ->
            pendingBaked = null
            bakedTex = uploadLutTexture(lut, bakedTex)
            bakedSize = lut.size
            bakedKey = key
        }
        val key = currentViewKey()?.takeIf { bakeViewLut && !tryingUnbaked } ?: return false
        if (key == bakedKey) return true
        requestBake(key)
        return false
    }

    /** [again]: the frame the screen shows, drawn once more for new glass shapes ([redrawGlass]): nothing of it is made anew. */
    private fun drawToScreen(again: Boolean = false) {
        // The (possibly rotated) image letterboxed into the view, or its recorded frame filling it.
        val quarter = rotation % 2 == 1
        val imgAspect = if (quarter) h.toFloat() / w else w.toFloat() / h
        val place = place(imgAspect, frameCrop, bandAcross = !quarter, viewW, viewH, viewFill)
        val crop = place.crop(quarter, zoom)
        val target = developTarget()
        // The short way's own image of the frame; zoomed with the look baked in, the clip's (sharper).
        if (quadFrame && !again) {
            quadShows = !(quadWhole && recording?.bakeLut == true)
            if (quadShows && knockNow and 64 == 0) quadViewSize(place, quarter).let { (sw, sh) -> quadPath!!.viewfinder(quadColour!!, quadDials, quadNr, sw, sh) }
        }
        // A 2K clip's frame as it's recorded; its look made for the screen when it records log.
        if (quadSuper && !again) {
            quadShows = recording?.bakeLut == false
            if (quadShows) quadViewSize(place, quarter).let { (sw, sh) -> quadPath!!.superpixelLook(quadColour!!, sw, sh) }
        }
        val quad = quadPath?.takeIf { (quadFrame || quadSuper) && quadShows }
        val fromLog = !quadFrame && viewFromLog()
        if (fromLog && knockNow and 64 == 0 && !again) makeViewFromLog(target)
        val texW = quad?.smallW ?: if (fromLog) w / 2 else target.width
        val texH = quad?.smallH ?: if (fromLog) h / 2 else target.height
        // The dials on the viewfinder (the photo just taken: its own finished image, once; a
        // recording with the look baked in: the frame it records; recording log: none, its GPU
        // time goes to the clip).
        val finished = photoFinish?.takeIf { photo?.done == true } ?: recFinish?.takeIf { !quadFrame && !quadSuper } ?: if (again) viewFinish else if (finishOn() && recording == null && !fromLog && !quadFrame) {
            viewFinish?.takeIf { it.width != texW || it.height != texH }?.let { it.release(); viewFinish = null }
            val octave = kotlin.math.log2(w.toFloat() / texW).roundToInt().coerceIn(0, 2)
            (viewFinish ?: FinishTarget(texW, texH).also { viewFinish = it }).also { applyFinish(target.view, it, viewOctave = octave) }
        } else {
            viewFinish?.release()
            viewFinish = null
            null
        }
        val scene = sceneTexture()
        val tex = if (scene != 0) scene else finished?.out ?: quad?.small ?: if (quadSuper) quadPath!!.whole else if (fromLog) spViewTex else target.view
        val letterbox = place.rect
        val rects = glassRects
        drawnRects = rects
        val glass = if (rects.isNotEmpty()) (backdrop ?: GlassBackdrop().also { backdrop = it }) else null
        val timingStart = if (glassTiming && glass == null && !again) { GLES30.glFinish(); SystemClock.elapsedRealtimeNanos() } else 0L
        // The glass's offscreen passes go first so the window's render pass stays in one piece.
        glass?.let {
            it.timing = glassTiming && !again
            // Clear glass (the buttons) shows the image itself; the blur serves the darkening over
            // bright scenes and the rim's light, which needn't be fresh every frame: every other
            // frame between recordings (half of its ~1 ms), twice a second while recording, where
            // every millisecond of a viewfinder frame comes out of the encoder's budget. A frosted
            // panel shows the blur itself, though, and at half rate its background visibly stuttered
            // beside the image (owner, 2026-12-21): every frame while one is open. In a clip only
            // while frames take under half their time: on a hot phone with a look baked at 4K
            // nothing is left over for it, and a frame lost there is worse than a slow blur.
            val now = SystemClock.elapsedRealtimeNanos()
            val spare = recording?.let { rec -> recordedMs < 0.5 * rec.frameNs / 1e6 } ?: true
            val refresh = !again && (spare && rects.any { r -> GlassBackdrop.frosted(r, viewH) } ||
                now - lastGlassNs >= if (recording == null) GLASS_REFRESH_IDLE_NS else GLASS_REFRESH_RECORDING_NS)
            if (refresh) lastGlassNs = now
            it.prepare(tex, texW, texH, rotation, mirror, letterbox, viewW, viewH, place.keep, refresh = refresh, crop = crop)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glViewport(place.x, place.y, place.w, place.h)
        // Source pixels per screen pixel: the shown share of the texture across the screen's width.
        val across = (if (quarter) texH else texW) * (crop?.let { if (quarter) it[3] else it[2] } ?: 1f)
        drawTexture(tex, rotation, peakingTexel = if (peaking) w.toFloat() / texW else 0f, crop = crop,
            smooth = beatsWithNoise(across / place.w), mirror = mirror)
        drawFrameMask(place)
        glass?.drawShapes(rects, viewW, viewH, density)
        if (timingStart > 0) {
            GLES30.glFinish()
            screenNs += SystemClock.elapsedRealtimeNanos() - timingStart
            if (++screenFrames == 90) {
                android.util.Log.i("AuthRec", "screen draw without glass: %.2f ms a frame".format(screenNs / 90 / 1e6))
                screenFrames = 0
                screenNs = 0
            }
        }
    }

    private var sceneTex = 0
    private var sceneOf: String? = null

    /**
     * Debug (adb `scene`): the picture [scenePath] names, shown in the camera image's place (turned
     * and letterboxed as the sensor's image is), so the controls can be looked at over any scene,
     * also where there is nothing to point the camera at (owner, 2026-12-19: "put like a purple
     * etc diff scenes / pictures in the middle as a simulated scene"). 0 = none.
     */
    private fun sceneTexture(): Int {
        val path = scenePath
        if (path == sceneOf) return sceneTex
        sceneOf = path
        if (sceneTex != 0) GLES30.glDeleteTextures(1, intArrayOf(sceneTex), 0)
        sceneTex = 0
        val bitmap = path?.let { android.graphics.BitmapFactory.decodeFile(it) }
        if (bitmap == null) {
            if (path != null) android.util.Log.w("AuthRec", "scene: can't read $path")
            return 0
        }
        sceneTex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, sceneTex)
        for (name in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, name, GLES30.GL_LINEAR)
        for (name in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T)) GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, name, GLES30.GL_CLAMP_TO_EDGE)
        android.opengl.GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
        return sceneTex
    }

    private var screenFrames = 0
    private var screenNs = 0L

    /**
     * Recording log at full size: the develop pass writes only the log, and the viewfinder's
     * image is made from it at half size when it's drawn ([makeViewFromLog]).
     */
    private fun viewFromLog() = recording?.let { !it.bakeLut && !it.superpixel && !it.scaled } == true

    private var viewLogProgram = 0

    /** The view of the develop pass's log at half size, into the superpixel view texture (unused while recording full size). */
    private fun makeViewFromLog(target: DevelopTarget) {
        GLES30.glUseProgram(viewLogProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, target.log)
        GLES31.glBindImageTexture(0, spViewTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        val p = profile
        setViewUniforms(viewLogProgram, p)
        GLES30.glUniform1i(Gl.uniform(viewLogProgram, "uCurve"), p.shaderId)
        GLES31.glDispatchCompute((w / 2 + 15) / 16, (h / 2 + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** For the glass's hairline sizes. */
    private val density = android.content.res.Resources.getSystem().displayMetrics.density

    private var maskProgram = 0

    private fun drawFrameMask(place: Placement) {
        if (place.keep >= 0.999f) return
        if (maskProgram == 0) maskProgram = Gl.renderProgram(PipelineShaders.displayVertex, PipelineShaders.solidFragment)
        frameMask(maskProgram, place)
    }

    /** Debug (Recorder.debugBars): red, green, blue, white, 50 % grey across the top third of a [w]×[h] frame. */
    private fun drawTestBars(w: Int, h: Int) {
        if (maskProgram == 0) maskProgram = Gl.renderProgram(PipelineShaders.displayVertex, PipelineShaders.solidFragment)
        GLES30.glUseProgram(maskProgram)
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        val colours = arrayOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 1f),
            floatArrayOf(1f, 1f, 1f), floatArrayOf(0.5f, 0.5f, 0.5f))
        val bw = w / colours.size
        for ((i, c) in colours.withIndex()) {
            GLES30.glScissor(i * bw, h - h / 3, bw, h / 3)
            GLES30.glUniform4f(Gl.uniform(maskProgram, "uColor"), c[0], c[1], c[2], 1f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
    }

    /** Mid-recording the mode is fixed by what the encoder was set up for; between recordings see [previewFullRes]. */
    private fun activeSuperpixel() = if (photo?.final == true) false else recording?.superpixel ?: (superpixel || !previewFullRes)

    /**
     * Whether drawing at [scale] source pixels per screen pixel makes noise beat. Bilinear
     * sampling averages two texels at some output pixels and copies one at others; when the scale
     * is close to a whole number that phase drifts slowly, so the noise's strength rises and falls
     * in bands: the front camera's 1632-px preview in a 1600-px box (×1.02) showed a grid every
     * ~50 px. Such scales get the smoothing filter instead (a slight blur, the same everywhere).
     */
    private fun beatsWithNoise(scale: Float): Boolean {
        val off = abs(scale - scale.roundToInt())
        return scale < 3f && off > 0.005f && off < 0.2f
    }

    /**
     * [peakingTexel] > 0 enables focus peaking, sampling that many full-res pixels apart. [crop]:
     * see Recording. [smooth]: B-spline instead of bilinear sampling (see [beatsWithNoise]).
     */
    private fun drawTexture(tex: Int, rotationQuarterTurns: Int, peakingTexel: Float = 0f, crop: FloatArray? = null,
                            smooth: Boolean = false, mirror: Boolean = false, share: Boolean = false) {
        GLES30.glUseProgram(displayProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(Gl.uniform(displayProgram, "uImage"), 0)
        GLES30.glUniform1i(Gl.uniform(displayProgram, "uRotation"), rotationQuarterTurns)
        val c = crop ?: FULL_FRAME
        GLES30.glUniform4f(Gl.uniform(displayProgram, "uCrop"), c[0], c[1], c[2], c[3])
        GLES30.glUniform1i(Gl.uniform(displayProgram, "uPeaking"), if (peakingTexel > 0) 1 else 0)
        GLES30.glUniform1i(Gl.uniform(displayProgram, "uSmooth"), if (smooth) 1 else 0)
        GLES30.glUniform1i(Gl.uniform(displayProgram, "uMirror"), if (mirror) 1 else 0)
        GLES30.glUniform1i(Gl.uniform(displayProgram, "uShare"), if (share) 1 else 0)
        GLES30.glUniform2f(Gl.uniform(displayProgram, "uTexel"), peakingTexel / w, peakingTexel / h)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    // ---- Photo mode ----

    /** A photo being taken (GL thread only). */
    private var photo: PhotoBurst? = null

    private class PhotoBurst(val frames: Int, val merge: Boolean, val align: Boolean, val keepRaw: Boolean, val cropHeight: Float,
                             val onReference: (Long) -> Unit, val onDone: (Photo?) -> Unit) {
        /** Burst frames taken so far; the first ([taken] 0) is the reference. */
        var taken = 0
        var merged = 0
        /** Frames left out of the merge because their exposure differed from the reference's. */
        var otherExposure = 0
        /** The merged reference is being developed: the photo itself. */
        var final = false
        /** Handed over; the viewfinder shows the photo for one draw, then the preview goes on. */
        var done = false
        var refTimestamp = 0L
        var refMeta: FrameMeta? = null
        var refPrepWb: FloatArray? = null
        var raw: ByteBuffer? = null
        /** The lens's real noise over its profile's (variance), from the first pair; NaN until then. */
        var noiseScale = Float.NaN
        /** The last frame's offset from the reference as a whole, and its tiles' from that: the mean, the most (RAW pixels). */
        var shiftWhole = 0f
        var shiftLastMean = 0f
        var shiftMax = 0f
        /** When the merged frame's develop began (the burst was in). */
        var finalNs = 0L
        val startNs = SystemClock.elapsedRealtimeNanos()
    }

    /**
     * A photo: [image] is the view as the viewfinder shows it (look, eDR, the frame's band, upright
     * in the screen's landscape: the front camera turned, a mirrored one mirrored). [raw]: the
     * reference frame's RAW, tightly packed 16-bit (when asked for), [rawWidth]×[rawHeight].
     */
    class Photo(val image: Bitmap, val timestamp: Long, val meta: FrameMeta?, val raw: ByteBuffer?,
                val rawWidth: Int, val rawHeight: Int, val summary: String)

    /**
     * Photo mode's shutter. The next [frames] frames are merged in RAW into the first (each one
     * aligned to it, then averaged in where it matches within noise: PipelineShaders.photoAlign,
     * photoMerge) while the viewfinder goes on as it was; then the merged frame is developed at
     * full size with Quality colour NR (a few passes over it: see [finishPhoto]). [onDone] gets
     * its view ([cropHeight]: the frame's band, as in recordings) on the GL thread, or null when
     * the burst couldn't finish (renderer released, a recording, another photo). [keepRaw]: the
     * first frame's RAW as well (for a DNG); [onReference] gets that frame's timestamp as soon as
     * it's picked (GL thread), so its capture result can be kept.
     */
    fun takePhoto(frames: Int, keepRaw: Boolean, cropHeight: Float, onReference: (Long) -> Unit = {},
                  onDone: (Photo?) -> Unit) = handler.post {
        if (photo?.done == true) photo = null
        if (released || recording != null || photo != null) return@post onDone(null)
        photo = PhotoBurst(frames.coerceAtLeast(1), debugPhotoMerge, debugPhotoAlign, keepRaw, cropHeight, onReference, onDone)
    }

    /** Gives up on a photo still in its burst. */
    fun cancelPhoto() = post {
        photo?.takeIf { !it.done }?.let {
            photo = null
            releasePhotoTextures()
            it.onDone(null)
        }
    }

    /**
     * The activity leaves the foreground: a photo still in its burst is finished with the frames
     * it has (no more are coming once the camera closes), so the shot isn't lost.
     */
    fun finishPhotoNow() = post {
        val p = photo?.takeIf { !it.done } ?: return@post
        if (p.taken == 0 || windowSurface == EGL14.EGL_NO_SURFACE) {
            photo = null
            releasePhotoTextures()
            p.onDone(null)
            return@post
        }
        egl.makeCurrent(windowSurface)
        finishPhoto(p)
    }

    private var mergeProgram = 0
    private var noiseProgram = 0
    private var diffProgram = 0
    private var greyProgram = 0
    private var downProgram = 0
    private var alignProgram = 0
    private var globalProgram = 0
    private var globalPickProgram = 0
    /** photoGlobal's cost per offset, and the offset it picked (1×1, coarsest-level pixels). */
    private var globalBuffer = 0
    private var globalTex = 0
    /** 0 until tried; -1 when the merge shaders didn't compile (photos then come without the merge). */
    private var mergeState = 0
    /** The burst's first frame (prep output), Σ weight × value per pixel, Σ weight per 2×2 quad. */
    private var refTex = 0
    private var sumTex = 0
    private var weightTex = 0
    /** Per quad, its z² against the reference (PipelineShaders.photoDiff). */
    private var z2Tex = 0
    private var histBuffer = 0
    /** Alignment pyramids (grey, level 0 one value per quad: [PYR_FACTOR]) and each level's tile offsets. */
    private val refPyr = IntArray(PYR_LEVELS)
    private val altPyr = IntArray(PYR_LEVELS)
    private val shiftTex = IntArray(PYR_LEVELS)
    private val pyrW = IntArray(PYR_LEVELS)
    private val pyrH = IntArray(PYR_LEVELS)
    private val tilesW = IntArray(PYR_LEVELS)
    private val tilesH = IntArray(PYR_LEVELS)
    /** 1×1 zero offset: frames merged without alignment, and the coarsest level's guess. */
    private var noShiftTex = 0

    /** After a burst frame's prep pass: the first becomes the reference, the others are aligned and merged into it. */
    private fun burstFrame(p: PhotoBurst, meta: FrameMeta?, prepWb: FloatArray) {
        if (p.final || !ensureMerge()) return
        if (p.taken == 0) {
            p.refPrepWb = prepWb
            runMerge(MERGE_FIRST, 1f, 1f, meta, prepWb, noShiftTex, NO_SHAKE)
            if (p.align) buildPyramid(refPyr, 1f, NO_SHAKE)
            return
        }
        if (!p.merge) return
        val gain = (exposureOf(p.refMeta) / exposureOf(meta)).toFloat()
        // AE moved between frames: brightness scales, but clipped highlights don't. Rare inside ~0.3 s.
        if (!gain.isFinite() || abs(log2(gain)) > 0.25f) {
            p.otherExposure++
            return
        }
        val shake = debugShake(p.taken)
        val shift = if (p.align) align(gain, shake, p) else noShiftTex
        if (p.noiseScale.isNaN()) {
            // The quartile of pure noise's z² (chi-square, 1 degree of freedom) is 0.1015. From the
            // first pair, the closest in time: the least has moved within the scene. (Read back,
            // so it waits for the GPU: only this once.)
            val hist = noiseHistogram(gain, meta, prepWb, shift, shake)
            p.noiseScale = if (hist.sum() == 0) 1f else (histQuantile(hist, 0.25) / 0.1015).toFloat().coerceIn(0.15f, 4f)
        }
        runDiff(gain, meta, prepWb, shift, shake)
        runMerge(MERGE_ADD, gain, p.noiseScale, meta, prepWb, shift, shake)
        p.merged++
    }

    /** Debug (adb photoshake): burst frame [k]'s made-up offset in quads (even RAW pixels), the same for every pixel. */
    private fun debugShake(k: Int): IntArray {
        val s = debugPhotoShake
        if (s == 0) return NO_SHAKE
        val a = k * 2.4
        return intArrayOf((s * kotlin.math.cos(a)).roundToInt(), (s * kotlin.math.sin(a)).roundToInt())
    }

    /** ISO × exposure time of [meta]'s frame (NaN if unknown). */
    private fun exposureOf(meta: FrameMeta?): Double =
        meta?.let { it.iso.toDouble() * it.exposureNs }?.takeIf { it > 0 } ?: Double.NaN

    /** The merge's shaders and images, made at the first photo; false if they can't be (no merge then). */
    private fun ensureMerge(): Boolean {
        if (mergeState == 0) {
            mergeState = runCatching {
                mergeProgram = Gl.computeProgram(PipelineShaders.photoMerge)
                noiseProgram = Gl.computeProgram(PipelineShaders.photoNoise)
                diffProgram = Gl.computeProgram(PipelineShaders.photoDiff)
                greyProgram = Gl.computeProgram(PipelineShaders.photoGrey)
                downProgram = Gl.computeProgram(PipelineShaders.photoDown)
                alignProgram = Gl.computeProgram(PipelineShaders.photoAlign)
                globalProgram = Gl.computeProgram(PipelineShaders.photoGlobal)
                globalPickProgram = Gl.computeProgram(PipelineShaders.photoGlobalPick)
                globalBuffer = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
                GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, globalBuffer)
                GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 4 * GLOBAL_OFFSETS, zeroInts(GLOBAL_OFFSETS), GLES30.GL_DYNAMIC_DRAW)
                globalTex = Gl.texture2D(GLES30.GL_RGBA32F, 1, 1, linear = false)
                histBuffer = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
                GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histBuffer)
                GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 4 * HIST_BINS, zeroInts(HIST_BINS), GLES30.GL_DYNAMIC_DRAW)
                noShiftTex = Gl.texture2D(GLES30.GL_RGBA32F, 1, 1, linear = false)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 1, 1, GLES30.GL_RGBA, GLES30.GL_FLOAT,
                    ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()))
                1
            }.getOrElse {
                EventLog.log("Photo: the burst merge's shaders failed; photos come without it", it)
                -1
            }
        }
        if (mergeState < 0) return false
        if (refTex == 0) {
            refTex = Gl.texture2D(GLES30.GL_R32F, w, h, linear = false)
            sumTex = Gl.texture2D(GLES30.GL_R32F, w, h, linear = false)
            weightTex = Gl.texture2D(GLES30.GL_R32F, w / 2, h / 2, linear = false)
            z2Tex = Gl.texture2D(GLES30.GL_R32F, w / 2, h / 2, linear = false)
            var lw = w / 2
            var lh = h / 2
            for (k in 0 until PYR_LEVELS) {
                if (k > 0) {
                    lw = (lw + PYR_FACTOR[k] - 1) / PYR_FACTOR[k]
                    lh = (lh + PYR_FACTOR[k] - 1) / PYR_FACTOR[k]
                }
                pyrW[k] = lw
                pyrH[k] = lh
                tilesW[k] = (lw + ALIGN_TILE[k] - 1) / ALIGN_TILE[k]
                tilesH[k] = (lh + ALIGN_TILE[k] - 1) / ALIGN_TILE[k]
                refPyr[k] = Gl.texture2D(GLES30.GL_R32F, lw, lh, linear = false)
                altPyr[k] = Gl.texture2D(GLES30.GL_R32F, lw, lh, linear = false)
                shiftTex[k] = Gl.texture2D(GLES30.GL_RGBA32F, tilesW[k], tilesH[k], linear = false)
            }
        }
        return true
    }

    /** ~150 MB at 4K: freed after each photo. */
    private fun releasePhotoTextures() {
        if (refTex == 0) return
        GLES30.glDeleteTextures(4, intArrayOf(refTex, sumTex, weightTex, z2Tex), 0)
        GLES30.glDeleteTextures(PYR_LEVELS, refPyr, 0)
        GLES30.glDeleteTextures(PYR_LEVELS, altPyr, 0)
        GLES30.glDeleteTextures(PYR_LEVELS, shiftTex, 0)
        refTex = 0
        sumTex = 0
        weightTex = 0
        z2Tex = 0
    }

    /** This frame's grey pyramid (PipelineShaders.photoGrey, photoDown) into [pyr]. */
    private fun buildPyramid(pyr: IntArray, gain: Float, shake: IntArray) {
        GLES30.glUseProgram(greyProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex)
        GLES31.glBindImageTexture(0, pyr[0], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES30.glUniform1f(Gl.uniform(greyProgram, "uGain"), gain)
        GLES30.glUniform2i(Gl.uniform(greyProgram, "uDebugShift"), shake[0], shake[1])
        GLES31.glDispatchCompute((pyrW[0] + 15) / 16, (pyrH[0] + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        GLES30.glUseProgram(downProgram)
        for (k in 1 until PYR_LEVELS) {
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, pyr[k - 1])
            GLES31.glBindImageTexture(0, pyr[k], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
            GLES30.glUniform1i(Gl.uniform(downProgram, "uFactor"), PYR_FACTOR[k])
            GLES31.glDispatchCompute((pyrW[k] + 15) / 16, (pyrH[k] + 15) / 16, 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        }
    }

    /**
     * Where each tile of the reference is in this frame (PipelineShaders.photoAlign), coarse to
     * fine; returns the last level's offsets (quads, per [PipelineShaders.PHOTO_SHIFT_TILE]²-quad
     * tile). Reads them back for the event log (a photo's burst already waits for the GPU).
     */
    private fun align(gain: Float, shake: IntArray, p: PhotoBurst): Int {
        buildPyramid(altPyr, gain, shake)
        // The whole frame's offset (PipelineShaders.photoGlobal): the coarsest tiles' guess.
        val top = PYR_LEVELS - 1
        GLES30.glUseProgram(globalProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, refPyr[top])
        Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, altPyr[top])
        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, globalBuffer)
        GLES30.glUniform1i(Gl.uniform(globalProgram, "uRadius"), GLOBAL_RADIUS)
        GLES31.glDispatchCompute(GLOBAL_OFFSETS, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        GLES30.glUseProgram(globalPickProgram)
        GLES31.glBindImageTexture(0, globalTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA32F)
        GLES30.glUniform1i(Gl.uniform(globalPickProgram, "uRadius"), GLOBAL_RADIUS)
        GLES31.glDispatchCompute(1, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)

        val prog = alignProgram
        GLES30.glUseProgram(prog)
        for (k in top downTo 0) {
            val coarsest = k == top
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, refPyr[k])
            Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, altPyr[k])
            Gl.bindTexture(2, GLES30.GL_TEXTURE_2D, if (coarsest) globalTex else shiftTex[k + 1])
            GLES31.glBindImageTexture(0, shiftTex[k], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA32F)
            GLES30.glUniform1i(Gl.uniform(prog, "uTile"), ALIGN_TILE[k])
            GLES30.glUniform1i(Gl.uniform(prog, "uRadius"), ALIGN_RADIUS[k])
            // The whole frame's offset is in this level's pixels already, one "tile" over everything.
            GLES30.glUniform1i(Gl.uniform(prog, "uCoarseScale"), if (coarsest) 1 else PYR_FACTOR[k + 1])
            GLES30.glUniform1i(Gl.uniform(prog, "uCoarseTile"), if (coarsest) 1 shl 20 else ALIGN_TILE[k + 1])
            GLES30.glUniform1i(Gl.uniform(prog, "uSubpixel"), if (k == 0) 1 else 0)
            GLES31.glDispatchCompute(tilesW[k], tilesH[k], 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        }
        // For the event log: the last frame's (reading back waits for the GPU).
        if (p.taken == p.frames - 1) runCatching { readShifts(p, shake) }
        return shiftTex[0]
    }

    /**
     * The last frame's offsets into [p]'s summary (RAW pixels, a debug shake's own taken off): the
     * whole frame's, and how far the tiles went from it, on average and at most.
     */
    private fun readShifts(p: PhotoBurst, shake: IntArray) {
        val global = readFloats(globalTex, 1, 1)
        val gx = global.get(0) * GLOBAL_PX / 2
        val gy = global.get(1) * GLOBAL_PX / 2
        p.shiftWhole = 2f * kotlin.math.hypot(gx + shake[0], gy + shake[1])
        val n = tilesW[0] * tilesH[0]
        val f = readFloats(shiftTex[0], tilesW[0], tilesH[0])
        var sum = 0.0
        for (i in 0 until n) {
            val len = 2f * kotlin.math.hypot(f.get(4 * i) - gx, f.get(4 * i + 1) - gy)
            sum += len
            if (len > p.shiftMax) p.shiftMax = len
        }
        p.shiftLastMean = (sum / n).toFloat()
    }

    /** An RGBA32F image read back (waits for the GPU). */
    private fun readFloats(tex: Int, width: Int, height: Int): java.nio.FloatBuffer {
        val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val buf = ByteBuffer.allocateDirect(16 * width * height).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        return buf.asFloatBuffer()
    }

    private fun setMergeUniforms(prog: Int, gain: Float, meta: FrameMeta?, prepWb: FloatArray, shift: Int, shake: IntArray) {
        Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, shadingTex)
        Gl.bindTexture(2, GLES30.GL_TEXTURE_2D, shift)
        val (ns, no) = rawNoise(meta)
        GLES30.glUniform4fv(Gl.uniform(prog, "uWb"), 1, prepWb, 0)
        GLES30.glUniform2f(Gl.uniform(prog, "uNoise"), ns, no)
        GLES30.glUniform1f(Gl.uniform(prog, "uGain"), gain)
        GLES30.glUniform2i(Gl.uniform(prog, "uRedOffset"), sensor.redOffset.first, sensor.redOffset.second)
        GLES30.glUniform2i(Gl.uniform(prog, "uDebugShift"), shake[0], shake[1])
        GLES30.glUniform1i(Gl.uniform(prog, "uEdgeGuard"), if (debugPhotoEdge) 1 else 0)
    }

    /** PipelineShaders.photoDiff: each quad's z² against the reference, for the merge's weights. */
    private fun runDiff(gain: Float, meta: FrameMeta?, prepWb: FloatArray, shift: Int, shake: IntArray) {
        val prog = diffProgram
        GLES30.glUseProgram(prog)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex)
        GLES31.glBindImageTexture(0, refTex, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_R32F)
        GLES31.glBindImageTexture(1, z2Tex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        setMergeUniforms(prog, gain, meta, prepWb, shift, shake)
        GLES31.glDispatchCompute((w / 2 + 15) / 16, (h / 2 + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** One PipelineShaders.photoMerge pass ([MERGE_FIRST], [MERGE_ADD] or [MERGE_RESOLVE] into the prep image). */
    private fun runMerge(mode: Int, gain: Float, scale: Float, meta: FrameMeta?, prepWb: FloatArray, shift: Int, shake: IntArray) {
        val prog = mergeProgram
        val resolve = mode == MERGE_RESOLVE
        GLES30.glUseProgram(prog)
        // Resolving writes the prep image, which isn't read then: the sampler gets the reference.
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, if (resolve) refTex else linearTex)
        Gl.bindTexture(3, GLES30.GL_TEXTURE_2D, z2Tex)
        GLES31.glBindImageTexture(0, if (resolve) linearTex else refTex, 0, false, 0, GLES31.GL_READ_WRITE, GLES30.GL_R32F)
        GLES31.glBindImageTexture(1, sumTex, 0, false, 0, GLES31.GL_READ_WRITE, GLES30.GL_R32F)
        GLES31.glBindImageTexture(2, weightTex, 0, false, 0, GLES31.GL_READ_WRITE, GLES30.GL_R32F)
        setMergeUniforms(prog, gain, meta, prepWb, shift, shake)
        GLES30.glUniform1i(Gl.uniform(prog, "uMode"), mode)
        GLES30.glUniform1f(Gl.uniform(prog, "uScale"), scale)
        GLES31.glDispatchCompute((w / 2 + 15) / 16, (h / 2 + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** PipelineShaders.photoNoise's histogram of this frame against the reference (waits for the GPU: photos only). */
    private fun noiseHistogram(gain: Float, meta: FrameMeta?, prepWb: FloatArray, shift: Int, shake: IntArray): IntArray {
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histBuffer)
        GLES30.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 4 * HIST_BINS, zeroInts(HIST_BINS))
        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, histBuffer)
        val prog = noiseProgram
        GLES30.glUseProgram(prog)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex)
        GLES31.glBindImageTexture(0, refTex, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_R32F)
        setMergeUniforms(prog, gain, meta, prepWb, shift, shake)
        GLES31.glDispatchCompute((w / 8 + 15) / 16, (h / 8 + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        val counts = IntArray(HIST_BINS)
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, histBuffer)
        (GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 4 * HIST_BINS, GLES30.GL_MAP_READ_BIT) as? ByteBuffer)?.let {
            it.order(ByteOrder.nativeOrder()).asIntBuffer().get(counts)
            GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        }
        return counts
    }

    /** The z² (profile scale) below which [share] of [hist]'s quads lie (bin k holds 2^((k-32)/4) up to the next). */
    private fun histQuantile(hist: IntArray, share: Double): Double {
        val target = hist.sum() * share
        var below = 0.0
        for (k in hist.indices) {
            if (hist[k] > 0 && below + hist[k] >= target) return 2.0.pow((k - 32 + (target - below) / hist[k]) / 4.0)
            below += hist[k]
        }
        return 2.0.pow((HIST_BINS - 32) / 4.0)
    }

    /**
     * The burst is in: the merged reference goes back into the prep image (just the reference
     * when nothing merged) and is developed at full size with Quality colour NR: [PHOTO_NR_PASSES]
     * passes over the same frame, each blending in the colour the last one left (half size,
     * clamped to its neighbours', see PipelineShaders.developB), a spatial filter on a frame the
     * merge already averaged in time. The burst's own frames moved (handheld), so colour NR
     * warmed over them left ghosts (owner, 2026-11-01). Then the dials, and the view is read back.
     */
    private fun finishPhoto(p: PhotoBurst) {
        p.finalNs = SystemClock.elapsedRealtimeNanos()
        val shot = runCatching {
            if (refTex != 0) {
                val meta = p.refMeta
                val wb = p.refPrepWb ?: floatArrayOf(1f, 1f, 1f, 1f)
                runMerge(MERGE_RESOLVE, 1f, 1f, meta, wb, noShiftTex, NO_SHAKE)
            }
            p.final = true
            historyFresh = true
            val ownGreen = photoGreen()
            if (debugPhotoNrOld) {
                repeat(PHOTO_NR_PASSES) { develop(p.refMeta) }
            } else {
                // With colour NR the develop pass writes the log alone; photoNr makes the view from it.
                photoNrPending = photoNrStrength > 0f && ensurePhotoNr()
                try {
                    develop(p.refMeta)
                    if (photoNrPending) photoNr()
                } finally {
                    photoNrPending = false
                }
            }
            if (ownGreen) GLES30.glDeleteTextures(1, intArrayOf(photoGreenTex), 0)
            photoGreenTex = 0
            val image = if (finishOn()) {
                FinishTarget(w, h).also {
                    photoFinish = it
                    applyFinish(viewTex, it, viewOctave = 0)
                }.out
            } else viewTex
            readView(image, w, h, p.cropHeight)
        }.onFailure { EventLog.log("Photo failed", it) }.getOrNull()
        releasePhotoTextures()
        p.done = true
        val m = p.refMeta
        val summary = "Photo ${w}x${(h * p.cropHeight).roundToInt()} from ${p.taken} frames: ${p.merged} merged" +
            (if (p.merged > 0) " (noise ×%.2f the profile".format(p.noiseScale) +
                (if (p.align) ", aligned: the last frame %.1f px off, its tiles %.1f px from that on average, up to %.1f px)".format(p.shiftWhole, p.shiftLastMean, p.shiftMax)
                else ", not aligned)")
            else "") +
            (if (p.otherExposure > 0) ", ${p.otherExposure} left out (exposure changed)" else "") +
            (if (!p.merge) ", merge off" else if (mergeState < 0) ", no merge (shaders failed)" else "") +
            (if (debugPhotoShake > 0) ", debug shake $debugPhotoShake" else "") +
            (if (!debugPhotoDemosaic || photoDemosaicState < 0) ", video demosaic" else "") +
            (if (debugPhotoNrOld) ", video colour NR ×$PHOTO_NR_PASSES" else if (photoNrStrength <= 0f) ", colour NR off"
                else if (photoNrState < 0) ", no colour NR (shaders failed)" else ", colour NR ×%.1f".format(photoNrStrength)) +
            ", ISO ${m?.iso ?: "-"} 1/${m?.exposureNs?.takeIf { it > 0 }?.let { (1e9 / it).roundToInt() } ?: "-"}, gain %+.1f EV".format(totalGainEv) +
            (if (finishOn()) ", texture %+.0f clarity %+.0f dehaze %+.0f".format(photoTexture * 100, photoClarity * 100, photoDehaze * 100) else "") +
            ", done in %.0f ms (burst %.0f, develop %.0f)".format((SystemClock.elapsedRealtimeNanos() - p.startNs) / 1e6,
                (p.finalNs - p.startNs) / 1e6, (SystemClock.elapsedRealtimeNanos() - p.finalNs) / 1e6)
        p.onDone(shot?.let { Photo(it, p.refTimestamp, m, p.raw, w, h, summary) })
    }

    // ---- A photo's colour NR (PipelineShaders.photoNrCommon) ----

    /**
     * How hard a photo's colour NR works: 0 off, else how many of a level's noise sigmas of
     * colour detail it drops, over [PHOTO_NR_SIGMAS] (Settings → Photo → Colour NR: Low ½,
     * Normal 1, High 2).
     */
    @Volatile var photoNrStrength = 1f
    /** The develop pass running now writes a photo's log alone: [photoNr] follows. */
    private var photoNrPending = false
    private var nrDownProgram = 0
    private var nrStatsProgram = 0
    private var nrLevelProgram = 0
    private var nrFinalProgram = 0
    private var nrHistBuffer = 0
    /** 0 not tried, 1 compiled, -1 failed (photos come without colour NR then). */
    private var photoNrState = 0

    private fun ensurePhotoNr(): Boolean {
        if (photoNrState == 0) {
            photoNrState = runCatching {
                nrDownProgram = Gl.computeProgram(PipelineShaders.photoNrDown)
                nrStatsProgram = Gl.computeProgram(PipelineShaders.photoNrStats)
                nrLevelProgram = Gl.computeProgram(PipelineShaders.photoNrLevel)
                nrFinalProgram = Gl.computeProgram(PipelineShaders.photoNrFinal)
                nrHistBuffer = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
                GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, nrHistBuffer)
                GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 4 * NR_HIST, zeroInts(NR_HIST), GLES30.GL_DYNAMIC_DRAW)
                1
            }.getOrElse {
                EventLog.log("Photo: the colour NR's shaders failed; photos come without it", it)
                -1
            }
        }
        return photoNrState > 0
    }

    /**
     * Colour NR on the photo's log image ([logTex], just developed) and its view into [viewTex]:
     * the pyramid down, then level by level back up, each level's noise measured first.
     */
    private fun photoNr() {
        val lw = IntArray(NR_LEVELS + 1)
        val lh = IntArray(NR_LEVELS + 1)
        val pyr = IntArray(NR_LEVELS + 1)
        val out = IntArray(NR_LEVELS)
        lw[0] = w
        lh[0] = h
        pyr[0] = logTex
        for (k in 1..NR_LEVELS) {
            lw[k] = (lw[k - 1] + 1) / 2
            lh[k] = (lh[k - 1] + 1) / 2
            pyr[k] = Gl.texture2D(GLES30.GL_RGBA16F, lw[k], lh[k], linear = true)
            if (k < NR_LEVELS) out[k] = Gl.texture2D(GLES30.GL_RGBA16F, lw[k], lh[k], linear = true)
        }
        try {
            GLES30.glUseProgram(nrDownProgram)
            for (k in 1..NR_LEVELS) {
                Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, pyr[k - 1])
                GLES31.glBindImageTexture(0, pyr[k], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
                GLES31.glDispatchCompute((lw[k] + 15) / 16, (lh[k] + 15) / 16, 1)
                GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
            }
            val p = profile
            for (l in NR_LEVELS - 1 downTo 0) {
                val coarseOut = if (l == NR_LEVELS - 1) pyr[NR_LEVELS] else out[l + 1]
                val bind = {
                    Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, pyr[l])
                    Gl.bindTexture(2, GLES30.GL_TEXTURE_2D, pyr[l + 1])
                    Gl.bindTexture(3, GLES30.GL_TEXTURE_2D, coarseOut)
                }
                // This level's noise: every pixel of the small levels, every 2nd or 4th of the large.
                val step = if (lw[l] > 2048) 4 else if (lw[l] > 1024) 2 else 1
                GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, nrHistBuffer)
                GLES30.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 4 * NR_HIST, zeroInts(NR_HIST))
                GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, nrHistBuffer)
                GLES30.glUseProgram(nrStatsProgram)
                bind()
                GLES30.glUniform1i(Gl.uniform(nrStatsProgram, "uStep"), step)
                GLES31.glDispatchCompute((lw[l] / step + 15) / 16, (lh[l] / step + 15) / 16, 1)
                GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
                val counts = IntArray(NR_HIST)
                GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, nrHistBuffer)
                (GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 4 * NR_HIST, GLES30.GL_MAP_READ_BIT) as? ByteBuffer)?.let {
                    it.order(ByteOrder.nativeOrder()).asIntBuffer().get(counts)
                    GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
                }
                // Colour: the quartile of the larger of two channels' sizes is 0.6745 σ, as one channel's
                // median is; brightness detail (a mean of nine): its quartile × 3 is ~2.5 × its usual size.
                val colourT = nrQuartiles(counts, 0).map { (it / 0.6745 * PHOTO_NR_SIGMAS * photoNrStrength).toFloat() }.toFloatArray()
                val brightnessT = nrQuartiles(counts, 1).map { (it * 3.0).toFloat() }.toFloatArray()

                val prog = if (l == 0) nrFinalProgram else nrLevelProgram
                GLES30.glUseProgram(prog)
                if (l == 0) {
                    setViewUniforms(prog, p) // the look's LUT on unit 1
                    GLES30.glUniform1i(Gl.uniform(prog, "uCurve"), p.shaderId)
                }
                bind()
                GLES31.glBindImageTexture(0, if (l == 0) viewTex else out[l], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
                GLES30.glUniform1fv(Gl.uniform(prog, "uColourT"), PipelineShaders.NR_BINS, colourT, 0)
                GLES30.glUniform1fv(Gl.uniform(prog, "uBrightnessT"), PipelineShaders.NR_BINS, brightnessT, 0)
                GLES31.glDispatchCompute((lw[l] + 15) / 16, (lh[l] + 15) / 16, 1)
                GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
            }
        } finally {
            GLES30.glDeleteTextures(NR_LEVELS, pyr, 1)
            GLES30.glDeleteTextures(NR_LEVELS - 1, out, 1)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, histBuffer)
        }
    }

    /**
     * The lower quartile of PipelineShaders.photoNrStats' sizes per brightness bin ([kind] 0
     * colour, 1 brightness detail): what noise alone makes (real detail only fills the upper
     * bins). A bin with few pixels takes the whole image's.
     */
    private fun nrQuartiles(counts: IntArray, kind: Int): DoubleArray {
        val bins = PipelineShaders.NR_BINS
        val mags = PipelineShaders.NR_MAGS
        fun quartile(hist: IntArray): Double {
            val target = hist.sum() * 0.25
            var below = 0.0
            for (k in hist.indices) {
                if (hist[k] > 0 && below + hist[k] >= target) return 2.0.pow((k - mags + (target - below) / hist[k]) / 4.0)
                below += hist[k]
            }
            return 0.0
        }
        val all = IntArray(mags)
        val each = Array(bins) { b -> IntArray(mags) { m -> counts[(kind * bins + b) * mags + m] } }
        for (h in each) for (m in 0 until mags) all[m] += h[m]
        val whole = quartile(all)
        return DoubleArray(bins) { b -> if (each[b].sum() >= 500) quartile(each[b]) else whole }
    }

    /** PipelineShaders.photoGreen's image while a photo is developed (its demosaic), else 0. */
    private var photoGreenTex = 0
    private var photoGreenProgram = 0
    private var photoDevelopProgram = 0
    /** 0 not tried, 1 compiled, -1 failed (photos keep the video demosaic then). */
    private var photoDemosaicState = 0

    /**
     * Green for the photo's demosaic (PipelineShaders.photoGreen) from the prep image, into the
     * merge's sum image when there is one (resolved, it's free), else its own; true if its own.
     */
    private fun photoGreen(): Boolean {
        if (!debugPhotoDemosaic) return false
        if (photoDemosaicState == 0) {
            photoDemosaicState = runCatching {
                photoGreenProgram = Gl.computeProgram(PipelineShaders.photoGreen)
                photoDevelopProgram = Gl.computeProgram(PipelineShaders.developPhoto)
                1
            }.getOrElse {
                EventLog.log("Photo: the photo demosaic's shaders failed; photos get the video one", it)
                -1
            }
        }
        if (photoDemosaicState < 0) return false
        val own = sumTex == 0
        val tex = if (own) Gl.texture2D(GLES30.GL_R32F, w, h, linear = false) else sumTex
        GLES30.glUseProgram(photoGreenProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, linearTex)
        GLES31.glBindImageTexture(0, tex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_R32F)
        GLES30.glUniform2i(Gl.uniform(photoGreenProgram, "uRedOffset"), sensor.redOffset.first, sensor.redOffset.second)
        GLES31.glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        photoGreenTex = tex
        return own
    }

    /** [tex] ([width]×[height]) read back at 8 bits (the JPEG's), upright and cropped to [cropHeight] like a recording's frame. */
    private fun readView(tex: Int, width: Int, height: Int, cropHeight: Float): Bitmap {
        val keep = cropHeight.coerceIn(0.1f, 1f)
        val fullH = ((height * keep).roundToInt() / 2 * 2).coerceAtMost(height)
        val band = fullH.toFloat() / height
        val top = (1f - band) / 2f
        // Zoomed: the pixels the crop really has (a 12 MP frame at 2× is a 3 MP picture), not an enlargement.
        val z = zoom.coerceAtLeast(1f)
        val fullW = width
        @Suppress("NAME_SHADOWING") val width = ((fullW / z).roundToInt() / 2 * 2).coerceIn(2, fullW)
        val outH = ((fullH / z).roundToInt() / 2 * 2).coerceIn(2, fullH)
        val out = Gl.texture2D(GLES30.GL_RGBA8, width, outH, linear = true)
        val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, out, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glViewport(0, 0, width, outH)
        // The band upside down (negative height): glReadPixels returns the bottom row first, so the
        // bitmap comes out upright without a flipped copy of 50 MB.
        drawTexture(tex, rotationQuarterTurns = if (rotation == 2) 2 else 0, crop = zoomed(floatArrayOf(0f, top + band, 1f, -band)), mirror = mirror)
        val pixels = ByteBuffer.allocateDirect(width * outH * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(out), 0)
        val bmp = Bitmap.createBitmap(width, outH, Bitmap.Config.ARGB_8888)
        pixels.rewind()
        bmp.copyPixelsFromBuffer(pixels)
        return bmp
    }

    // ---- Texture / Clarity / Dehaze (PipelineShaders.finishDown, photoFinish) ----

    /**
     * The dials' images for a view of [width]×[height]: the two pyramids, a texture per level, and
     * the finished view (16-bit float like the view: a 10-bit recording draws it).
     */
    private class FinishTarget(val width: Int, val height: Int) {
        val levelW = IntArray(FINISH_LEVELS)
        val levelH = IntArray(FINISH_LEVELS)
        val brightness = IntArray(FINISH_LEVELS)
        val glow = IntArray(FINISH_LEVELS)
        init {
            var lw = (width + 1) / 2
            var lh = (height + 1) / 2
            for (k in 0 until FINISH_LEVELS) {
                levelW[k] = lw
                levelH[k] = lh
                brightness[k] = Gl.texture2D(GLES30.GL_RGBA16F, lw, lh, linear = true)
                glow[k] = Gl.texture2D(GLES30.GL_RGBA16F, lw, lh, linear = true)
                lw = maxOf(1, (lw + 1) / 2)
                lh = maxOf(1, (lh + 1) / 2)
            }
        }
        val out = Gl.texture2D(GLES30.GL_RGBA16F, width, height, linear = true)
        /** finishUp's images, on the grid of the level read as the full photo's level 1 ([coarseLevel]). */
        var coarseLevel = -1
            private set
        var coarse = 0
            private set
        var coarseGlow = 0
            private set
        fun coarseAt(level: Int) {
            if (level == coarseLevel) return
            releaseCoarse()
            coarse = Gl.texture2D(GLES30.GL_RGBA16F, levelW[level], levelH[level], linear = true)
            coarseGlow = Gl.texture2D(GLES30.GL_RGBA16F, levelW[level], levelH[level], linear = true)
            coarseLevel = level
        }
        private fun releaseCoarse() {
            if (coarseLevel >= 0) GLES30.glDeleteTextures(2, intArrayOf(coarse, coarseGlow), 0)
            coarseLevel = -1
        }
        fun release() {
            GLES30.glDeleteTextures(FINISH_LEVELS, brightness, 0)
            GLES30.glDeleteTextures(FINISH_LEVELS, glow, 0)
            GLES30.glDeleteTextures(1, intArrayOf(out), 0)
            releaseCoarse()
        }
    }
    /** The viewfinder's (half size), and the photo's (full size, until the photo has been shown). */
    private var viewFinish: FinishTarget? = null
    private var photoFinish: FinishTarget? = null
    private var finishDownProgram = 0
    private var finishUpProgram = 0
    private var finishProgram = 0

    /** Photo mode's dials on [view] into [t] ([viewOctave]: 0 the full photo, 1 half its size). */
    private fun applyFinish(view: Int, t: FinishTarget, viewOctave: Int, dials: QuadPath.Dials = currentDials()) {
        if (finishProgram == 0) {
            finishDownProgram = Gl.computeProgram(PipelineShaders.finishDown)
            finishUpProgram = Gl.computeProgram(PipelineShaders.finishUp)
            finishProgram = Gl.computeProgram(PipelineShaders.photoFinish)
        }
        if (knockNow and KNOCK_PYRAMID == 0) finishPyramid(view, t, viewOctave, dials)
        if (knockNow and KNOCK_FINISH != 0) return
        GLES30.glUseProgram(finishProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, view)
        Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, t.brightness[finishLevel(0, viewOctave)])
        Gl.bindTexture(2, GLES30.GL_TEXTURE_2D, t.brightness[finishLevel(1, viewOctave)])
        Gl.bindTexture(3, GLES30.GL_TEXTURE_2D, t.coarse)
        Gl.bindTexture(4, GLES30.GL_TEXTURE_2D, t.coarseGlow)
        GLES31.glBindImageTexture(0, t.out, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES30.glUniform1i(Gl.uniform(finishProgram, "uB0Self"), if (viewOctave > 0) 1 else 0)
        GLES30.glUniform1f(Gl.uniform(finishProgram, "uTexture"), dials.texture)
        GLES30.glUniform1f(Gl.uniform(finishProgram, "uClarity"), dials.clarity)
        GLES30.glUniform1f(Gl.uniform(finishProgram, "uDehaze"), dials.dehaze)
        GLES31.glDispatchCompute((t.width + 15) / 16, (t.height + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** The level as blurred as level [n] of the full photo's, for a view [viewOctave] octaves smaller. */
    private fun finishLevel(n: Int, viewOctave: Int) = (n - viewOctave).coerceIn(0, FINISH_LEVELS - 1)

    /** [applyFinish]'s pyramids of [view], and what the last pass needs of their coarse levels. */
    private fun finishPyramid(view: Int, t: FinishTarget, viewOctave: Int, dials: QuadPath.Dials) {
        GLES30.glUseProgram(finishDownProgram)
        for (k in 0 until FINISH_LEVELS) {
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, if (k == 0) view else t.brightness[k - 1])
            // (Level 0 reads no glow; never a texture this pass writes.)
            Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, if (k == 0) view else t.glow[k - 1])
            GLES31.glBindImageTexture(0, t.brightness[k], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES31.glBindImageTexture(1, t.glow[k], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES30.glUniform1i(Gl.uniform(finishDownProgram, "uLevel"), k)
            GLES31.glDispatchCompute((t.levelW[k] + 15) / 16, (t.levelH[k] + 15) / 16, 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
        }
        fun level(n: Int) = finishLevel(n, viewOctave)
        t.coarseAt(level(1))
        GLES30.glUseProgram(finishUpProgram)
        Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, t.brightness[level(3)])
        Gl.bindTexture(1, GLES30.GL_TEXTURE_2D, t.brightness[level(5)])
        (1..5).forEachIndexed { i, n -> Gl.bindTexture(2 + i, GLES30.GL_TEXTURE_2D, t.glow[level(n)]) }
        GLES31.glBindImageTexture(0, t.coarse, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glBindImageTexture(1, t.coarseGlow, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES30.glUniform1i(Gl.uniform(finishUpProgram, "uGlow"), if (dials.dehaze < 0f) 1 else 0)
        GLES31.glDispatchCompute((t.levelW[t.coarseLevel] + 15) / 16, (t.levelH[t.coarseLevel] + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** The dials on a recording with the look baked in (its develop size), drawn into the clip and the viewfinder. */
    private var recFinish: FinishTarget? = null

    private fun finishForRecording(rec: Recording) {
        if (!rec.bakeLut || !finishOn() || viewFromLog()) {
            recFinish?.release()
            recFinish = null
            return
        }
        val target = developTarget()
        recFinish?.takeIf { it.width != target.width || it.height != target.height }?.let { it.release(); recFinish = null }
        val t = recFinish ?: FinishTarget(target.width, target.height).also { recFinish = it }
        // The dials' radii are the full photo's: a 2K clip is a level smaller.
        val octave = kotlin.math.log2(w.toFloat() / target.width).roundToInt().coerceIn(0, 2)
        applyFinish(target.view, t, viewOctave = octave)
    }

    // ---- A still while recording ----

    private class Snap(val cropHeight: Float, val onDone: (Photo?) -> Unit)
    private var pendingSnap: Snap? = null

    /**
     * A still from the recording: the next frame as it's recorded (its size, colour NR and all),
     * with the look (made from the log when the look isn't baked in). [onDone] gets it on the GL
     * thread, null when there's no recording.
     */
    fun takeSnap(cropHeight: Float, onDone: (Photo?) -> Unit) = handler.post {
        if (released || recording == null || pendingSnap != null) return@post onDone(null)
        pendingSnap = Snap(cropHeight, onDone)
    }

    private fun takeSnapNow(snap: Snap, timestamp: Long, meta: FrameMeta?): Photo? {
        val rec = recording ?: return null
        val t0 = SystemClock.elapsedRealtimeNanos()
        val target = developTarget()
        // A clip with the look and the dials baked in: what it records.
        val view = if (quadFrame) {
            quadPath!!.drawInto(viewTex, quadColour!!, view = true, quadDials)
            viewTex
        } else recFinish?.out ?: if (viewFromLog()) {
            // Recording log at full size: the develop pass wrote only the log.
            GLES30.glUseProgram(viewLogProgram)
            Gl.bindTexture(0, GLES30.GL_TEXTURE_2D, target.log)
            GLES31.glBindImageTexture(0, viewTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            setViewUniforms(viewLogProgram, profile)
            GLES30.glUniform1i(Gl.uniform(viewLogProgram, "uCurve"), profile.shaderId)
            GLES31.glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
            viewTex
        } else target.view
        val image = readView(view, target.width, target.height, snap.cropHeight)
        val summary = "Snap ${image.width}x${image.height} from the recording at %.1f s, ISO %s 1/%s, read in %.0f ms".format(
            if (rec.firstTimestamp >= 0) (timestamp - rec.firstTimestamp) / 1e9 else 0.0, meta?.iso ?: "-",
            meta?.exposureNs?.takeIf { it > 0 }?.let { (1e9 / it).roundToInt() } ?: "-",
            (SystemClock.elapsedRealtimeNanos() - t0) / 1e6)
        return Photo(image, timestamp, meta, null, w, h, summary)
    }

    /** The RAW plane without row padding (DngCreator.writeByteBuffer wants it dense). */
    private fun copyRaw(image: Image): ByteBuffer {
        val plane = image.planes[0]
        val src = plane.buffer.duplicate()
        val row = w * 2
        val out = ByteBuffer.allocateDirect(row * h).order(ByteOrder.nativeOrder())
        for (y in 0 until h) {
            src.clear()
            src.limit(y * plane.rowStride + row)
            src.position(y * plane.rowStride)
            out.put(src)
        }
        out.rewind()
        return out
    }

    /**
     * Grabs the clean log image of the next frame at about [width] px wide (8-bit is plenty for
     * previewing a look): a whole share of the image. 1000 px out of 2048 averaged four pixels here and read one
     * there, in turns every 21 px, so the noise of a dark frame stood in a grid (Xiaomi 12, 2026-12-25).
     * [onFrame] runs on the GL thread.
     */
    fun captureLogFrame(width: Int, onFrame: (Bitmap) -> Unit) = post { pendingLogCapture = width to onFrame }

    /** Set on the GL thread; the next processed frame writes the log image and hands it over. */
    private var pendingLogCapture: Pair<Int, (Bitmap) -> Unit>? = null

    private fun deliverLogCapture(about: Int, onFrame: (Bitmap) -> Unit) {
        if (quadFrame) quadPath!!.drawInto(logTex, quadColour!!, view = false, null)
        val image = developTarget()
        val share = (image.width / about.toFloat()).roundToInt().coerceAtLeast(1)
        val width = image.width / share
        val height = image.height / share
        val tex = Gl.texture2D(GLES30.GL_RGBA8, width, height, linear = true)
        val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        GLES30.glViewport(0, 0, width, height)
        drawTexture(image.log, rotationQuarterTurns = 0)
        val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(tex), 0)

        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        pixels.rewind()
        bmp.copyPixelsFromBuffer(pixels)
        // Our draw puts texture row 0 at the top of the viewport, which glReadPixels returns last.
        val upright = Bitmap.createBitmap(bmp, 0, 0, width, height, Matrix().apply { preScale(1f, -1f) }, false)
        bmp.recycle()
        onFrame(upright)
    }

    private fun uploadShading(gains: FloatArray, cols: Int, rows: Int) {
        if (shadingTex != 0) GLES30.glDeleteTextures(1, intArrayOf(shadingTex), 0)
        shadingTex = Gl.texture2D(GLES30.GL_RGBA16F, cols, rows, linear = true)
        shadingDims = cols to rows
        updateShading(gains)
    }

    /** The highest gain of each channel in the shading map (R, G_even, G_odd, B). */
    private val shadingMost = FloatArray(4) { 1f }

    private fun updateShading(gains: FloatArray) {
        val (cols, rows) = shadingDims
        shadingMost.fill(0f)
        for (i in gains.indices) if (gains[i] > shadingMost[i and 3]) shadingMost[i and 3] = gains[i]
        val buf = ByteBuffer.allocateDirect(gains.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(gains)
        buf.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadingTex)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, cols, rows, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
    }

    private fun uploadLut(lut: CubeLut) {
        lutTex = uploadLutTexture(lut, lutTex)
        lutSize = lut.size
    }

    /** [lut] as a new RGBA16F 3D texture (replacing [old], if any); returns the texture. */
    private fun uploadLutTexture(lut: CubeLut, old: Int): Int {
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
        for (param in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, param, GLES30.GL_LINEAR)
        }
        for (param in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_TEXTURE_WRAP_R)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, param, GLES30.GL_CLAMP_TO_EDGE)
        }
        return tex
    }

    private fun updateStats(msPerFrame: Double, meta: FrameMeta?, frames: Int) {
        gpuMsAvg = if (gpuMsAvg == 0.0) msPerFrame else gpuMsAvg * 0.9 + msPerFrame * 0.1
        frameCount += frames
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStart == 0L) fpsWindowStart = now
        if (now - fpsWindowStart >= 1000) {
            val fps = frameCount * 1000.0 / (now - fpsWindowStart)
            val viewFps = viewCount * 1000.0 / (now - fpsWindowStart)
            frameCount = 0
            viewCount = 0
            fpsWindowStart = now
            onStats(Stats(gpuMsAvg, fps, meta, recording?.dropped ?: 0, viewFps))
        }
    }

    private fun releaseWindowSurface() {
        drawnRects = null
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            egl.makeCurrent(EGL14.EGL_NO_SURFACE)
            egl.destroySurface(windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
        }
    }

    companion object {
        /** The 10-bit config list goes to the event log once per process, not every lens switch. */
        @Volatile private var tenBitLogged = false

        /** Extra over "match the ISP's brightness", from daylight fits against ISP JPEGs. */
        const val AUTO_BIAS_EV = 0.3f
        /** Until the first measurement arrives. */
        const val DEFAULT_GAIN_EV = 2f
        /** Night limit (see [nightKneeIso]): where it starts (the EV slider's amber point) and how much of each stop above it still lifts. */
        /** The grid of RAW samples each frame is measured on (auto gain, clipping, EVO). */
        private const val GRID_COLS = 63
        private const val GRID_ROWS = 47
        /** Of a lens's frames, every how manieth is kept for the next lens to be compared with (see updateLevel). */
        private const val KEEP_EVERY = 10
        /** Time constant a lens's first colour matrices are eased with (s), and for how long (see easeMatrix). */
        private const val MATRIX_EASE_S = 0.25f
        private const val MATRIX_EASED_S = 1.5f
        /** Of a block's 8 rows, the ones [measureMiddle] reads: both kinds of green in both halves. */
        private val MIDDLE_ROWS = intArrayOf(0, 1, 4, 5)
        /** [spotDetail]'s measures; the first [SPOT_NEAR] are of the spot alone. */
        const val SPOT_MEASURES = 5
        const val SPOT_NEAR = 3
        private const val SCENE_FRAMES = 6
        /** EVO brightens only below this effective ISO (sensor ISO × gain): scenes with light to spare. */
        private const val EVO_PUSH_MAX_ISO = 1600f
        /** The largest change of exposure taken for a short trip, in EV, and the frames it's given to come back (see steadyEv). */
        private const val STEADY_MAX = 0.5f
        private const val STEADY_FRAMES = 15
        /** The shutter time the night limit's ISO is counted at: 1/50 s (see updateNightCut). */
        private const val NIGHT_REF_NS = 20_000_000f
        const val NIGHT_KNEE_ISO = 3200f
        private const val NIGHT_SLOPE = 0.5f
        /**
         * Colour NR's Quality has been too much for this phone's GPU, in the viewfinder ([watchFinder]) or in a
         * clip ([watchBudget]): Fast runs in its place until the setting is touched or the app starts
         * anew. A warm Xiaomi 12 spent 93–99 % of its GPU on the viewfinder alone with Quality, at 27 frames a
         * second; 56–71 % with Fast, at 30 (2026-12-25).
         */
        @Volatile var qualityTooMuch = false
        /** Camera frames [watchFinder] judges by at a time. */
        private const val FINDER_SPAN = 90
        /** Frames over which a recording's frame time is averaged (see watchBudget), and those skipped first. */
        private const val BUDGET_WINDOW = 15
        private const val BUDGET_SKIP = 10
        /** While recording and behind, the preview is still drawn this often (~10 fps). */
        private const val VIEW_INTERVAL_NS = 100_000_000L
        /** The glass's blur of the preview is refreshed at most this often: between recordings (every 2nd frame at 24–30 fps) and while recording. */
        private const val GLASS_REFRESH_IDLE_NS = 50_000_000L
        /** Debug: an image file to show instead of the camera's picture (see [sceneTexture]); it outlives the renderer. */
        @Volatile var scenePath: String? = null
        private const val GLASS_REFRESH_RECORDING_NS = 500_000_000L
        /** [knockCycle]'s steps (see [knock] for the bits; 0 is the whole pipeline) and how long each lasts. */
        // Pairs that differ by one part and both sit at the GPU's lowest clock (18/22 the encoder
        // draw's read, 18/26 develop, 18/50 the log's write, 36/38 prep, 36/52 the viewfinder,
        // 36/100 its picture, 63/191 the encoder's surface itself): a part taken out of the
        // whole pipeline lets the clock drop, and busy % × MHz then overstates it by about a third.
        private val KNOCK_ORDER = intArrayOf(0, 18, 22, 26, 50, 0, 36, 38, 52, 100, 4, 20, 0, 63, 191, 0)
        private const val KNOCK_NS = 6_000_000_000L
        /** [knock]'s bits for a clip with the dials, and the one that sends a step the long way. */
        private const val KNOCK_PYRAMID = 512
        private const val KNOCK_FINISH = 1024
        private const val KNOCK_LONG_WAY = 2048
        private const val KNOCK_RAW_COPY = 4096
        /** [compareWays] reads the pictures back this many rows at a time. */
        private const val COMPARE_ROWS = 256
        /** What [tryQuads] found on this phone, across starts of the app (the activity sets it). */
        @Volatile var quadStore: android.content.SharedPreferences? = null
        /** Frames whose RAW is compared before the camera's buffers are used as they are. */
        private const val RAW_TRIES = 24
        /** In a clip: so many frames one way, then as many the other. */
        private const val RAW_TURN = 4
        /** Frames taken from the reader at most (it has 12; the camera needs some, the GPU a few): preview, recording. */
        private const val MAX_PENDING = 4
        private const val MAX_PENDING_RECORDING = 8
        /** Frames a recording lets wait for the oldest one's capture result (see readyToDevelop). */
        private const val WAIT_RECORDING = 5
        /** Debug (adb slowframe=ms): each recorded frame holds this thread that much longer, as a hot phone's GPU would. */
        @Volatile var debugSlowFrameMs = 0
        /** See [shaken]. */
        @Volatile var debugShakePx = 0
        /** Debug (adb photomerge=false): photos without the burst merge. */
        @Volatile var debugPhotoMerge = true
        /** Debug (adb photoalign=false): the burst merged without aligning its frames (as before 2026-11-02). */
        @Volatile var debugPhotoAlign = true
        /** Debug (adb photoshake=quads): each burst frame read that far off (a known shake for the alignment to undo). */
        @Volatile var debugPhotoShake = 0
        /** Debug (adb photodemosaic=false): photos demosaiced as video is (Malvar-He-Cutler, as before 2026-12-19). */
        @Volatile var debugPhotoDemosaic = true
        /** Debug (adb photonrold=true): a photo's colour NR as before 2026-12-19, the video one run [PHOTO_NR_PASSES] times on the view. */
        @Volatile var debugPhotoNrOld = false
        /** Debug (adb photocolour=false): red and blue as plain differences from green, the dotted edges under blue light of before 2026-12-23. */
        @Volatile var debugPhotoColour = true
        /** Levels of a photo's colour NR pyramid (the coarsest 32× smaller), its histograms' size, and the sigmas of colour detail Normal drops. */
        private const val NR_LEVELS = 5
        private const val NR_HIST = 2 * PipelineShaders.NR_BINS * PipelineShaders.NR_MAGS
        private const val PHOTO_NR_SIGMAS = 3.0
        /** Debug (adb photoedge=false): burst frames merged past their own edge too (as before 2026-12-19: smeared bands). */
        @Volatile var debugPhotoEdge = true
        /** For the preview's waiting rule (recordings use their own frame rate). */
        private const val PREVIEW_FRAME_NS = 33_333_333L
        /** Where notePacing's two spans end, from the first frame shown. */
        private val PACING_SPAN_NS = longArrayOf(3_000_000_000L, 10_000_000_000L)
        /** Time spent on recorded frames before the GL thread looks at its other work again. */
        private const val PASS_BUDGET_NS = 500_000_000L
        /** Frames the auto gain needs to settle on a new lens (~1.5 s at 30 fps). */
        private const val FIRST_GAIN_FRAMES = 45
        /** How far the scene's brightness has to move within a second to count as a change of scene (EV), and the frames the ISP is then followed quickly. */
        private const val SCENE_MOVED_EV = 0.25f
        private const val SCENE_FOLLOW_FRAMES = 45
        /** The most the auto gain moves per frame while the scene isn't jumping: a quarter of a stop a second at 30 fps. */
        private const val AUTO_SLEW = 0.0085f
        /** History weight of colour NR where nothing moved: "+ Colour" / "+ Colour+". */
        private const val TNR_NORMAL = 0.7f
        private const val TNR_STRONG = 0.85f
        /** Average white balance × shading gain between the RAW and the prep pass's output. */
        private const val NR_GAIN = 1.8f
        /** Photo mode: colour NR's passes over the merged photo and each one's history weight (see [finishPhoto]). */
        private const val PHOTO_NR_PASSES = 4
        private const val PHOTO_NR_ALPHA = 0.75f
        /**
         * The alignment pyramid (level 0: one grey value per quad, then ÷2, ÷4: 1/16 of the RAW),
         * each level's tile side and search radius around its guess (the last level's tile is
         * PipelineShaders.PHOTO_SHIFT_TILE quads, 32 RAW px).
         */
        private const val PYR_LEVELS = 3
        private val PYR_FACTOR = intArrayOf(1, 2, 4)
        private val ALIGN_TILE = intArrayOf(PipelineShaders.PHOTO_SHIFT_TILE, 8, 8)
        private val ALIGN_RADIUS = intArrayOf(1, 3, 4)
        /** The whole frame's offset is looked for within this many coarsest-level pixels (16 RAW px each): ±96 px. */
        private const val GLOBAL_RADIUS = 6
        private const val GLOBAL_OFFSETS = (2 * GLOBAL_RADIUS + 1) * (2 * GLOBAL_RADIUS + 1)
        /** RAW pixels per coarsest-level pixel. */
        private const val GLOBAL_PX = 16
        private val NO_SHAKE = intArrayOf(0, 0)
        /** The dials' pyramid levels: down to 1/64 of the full photo (PipelineShaders.photoFinish). */
        private const val FINISH_LEVELS = 6
        /** PipelineShaders.photoMerge's modes, and photoNoise's histogram size. */
        private const val MERGE_FIRST = 0
        private const val MERGE_ADD = 2
        private const val MERGE_RESOLVE = 3
        private const val HIST_BINS = 64
        private val FULL_FRAME = floatArrayOf(0f, 0f, 1f, 1f)

        /**
         * Where the viewfinder puts the image on a [viewW]×[viewH] screen. [imageAspect]: the
         * image's width over its height as the screen shows it (turned or not); the recorded frame
         * is its middle [keep] across the band, which runs along the screen's width when
         * [bandAcross] (the image not turned: 16:9 keeps a band of its height) or down it.
         *
         * Fit (the viewfinder as it always was): the whole image as large as the screen allows,
         * letterboxed; the frame's band inside it. Fill (owner, 2026-12-21: "fill the screen
         * (recording) ie 16:9"): the recorded frame as large as the screen allows, never cut, the
         * rest of the image beyond it as far as the screen goes (dimmed, as in Fit). On a
         * 2670×1200 screen 16:9 is 2133×1200 instead of 1600×900, 2.39:1 the full width. 4:3
         * already touches the screen's short sides, so Fill shows it as Fit does: the only way
         * to make it bigger is to cut off part of what is recorded, which a viewfinder mustn't.
         * Turned upright, the same rule: a 16:9 frame (9:16 on screen) 1200×2133.
         */
        fun place(imageAspect: Float, keep: Float, bandAcross: Boolean, viewW: Int, viewH: Int, fill: Boolean): Placement {
            val k = keep.coerceIn(0.05f, 1f)
            val viewAspect = viewW.toFloat() / viewH
            if (!fill || k >= 0.999f) {
                // Exactly as the letterbox always was, so Fit draws pixel for pixel what it did.
                val (vw, vh) = if (viewAspect > imageAspect) (viewH * imageAspect).toInt() to viewH else viewW to (viewW / imageAspect).toInt()
                return Placement((viewW - vw) / 2, (viewH - vh) / 2, vw, vh, 1f, 1f, k, bandAcross)
            }
            val frameAspect = if (bandAcross) imageAspect / k else imageAspect * k
            val (fw, fh) = if (viewAspect > frameAspect) viewH * frameAspect to viewH.toFloat() else viewW.toFloat() to viewW / frameAspect
            // The whole image at that scale (past the screen across the band) and what of it the screen holds.
            val iw = if (bandAcross) fw else fw / k
            val ih = if (bandAcross) fh / k else fh
            val vw = minOf(iw.roundToInt(), viewW)
            val vh = minOf(ih.roundToInt(), viewH)
            val keepShown = ((if (bandAcross) fh / vh else fw / vw)).coerceAtMost(1f)
            return Placement((viewW - vw) / 2, (viewH - vh) / 2, vw, vh, (vw / iw).coerceAtMost(1f), (vh / ih).coerceAtMost(1f), keepShown, bandAcross)
        }

        /**
         * Darkens what a cropped frame leaves out (either side of its band of the image as [place]
         * shows it) and draws thin frame lines at its edges; nothing where the frame fills it.
         * [program]: displayVertex + solidFragment, made on the caller's context.
         */
        internal fun frameMask(program: Int, place: Placement) {
            val keep = place.keep
            if (keep >= 0.999f) return
            val x = place.x
            val y = place.y
            val w = place.w
            val h = place.h
            // The band runs along the screen's long side unless the image is shown turned a quarter.
            val horizontal = place.bandAcross
            val span = if (horizontal) h else w
            val bar = ((1f - keep) / 2f * span).roundToInt()
            GLES30.glUseProgram(program)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            val color = Gl.uniform(program, "uColor")
            fun fill(sx: Int, sy: Int, sw: Int, sh: Int, r: Float, g: Float, b: Float, a: Float) {
                GLES30.glScissor(sx, sy, sw, sh)
                GLES30.glUniform4f(color, r, g, b, a)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            }
            val line = 3
            if (horizontal) {
                fill(x, y, w, bar, 0f, 0f, 0f, 0.62f)
                fill(x, y + h - bar, w, bar, 0f, 0f, 0f, 0.62f)
                fill(x, y + bar, w, line, 1f, 1f, 1f, 0.55f)
                fill(x, y + h - bar - line, w, line, 1f, 1f, 1f, 0.55f)
            } else {
                fill(x, y, bar, h, 0f, 0f, 0f, 0.62f)
                fill(x + w - bar, y, bar, h, 0f, 0f, 0f, 0.62f)
                fill(x + bar, y, line, h, 1f, 1f, 1f, 0.55f)
                fill(x + w - bar - line, y, line, h, 1f, 1f, 1f, 0.55f)
            }
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
    }

    /**
     * The image on screen ([Renderer.place]): the rectangle [x], [y], [w], [h] (GL pixels, origin
     * bottom left, never past the screen) shows the middle [showX] × [showY] of the image (shares
     * of its width and height as the screen shows it: Fill can reach past the screen); the
     * recorded frame keeps [keep] of the rectangle across the band, which runs along the screen's
     * width when [bandAcross]. Taps, the frame mask and the glass all go by this.
     */
    class Placement(val x: Int, val y: Int, val w: Int, val h: Int, val showX: Float, val showY: Float, val keep: Float, val bandAcross: Boolean) {
        val rect get() = intArrayOf(x, y, w, h)

        /**
         * What the display shader samples ([PipelineShaders.displayVertex]'s uCrop: x, y, width,
         * height in the image's own axes; null = all): the shown middle, the axes swapped where the
         * image is drawn turned a quarter ([quarter]), and of that the middle 1/[zoom] (the
         * digital zoom). Centred, so a mirror changes nothing. Fit unzoomed: null, as always.
         */
        fun crop(quarter: Boolean, zoom: Float): FloatArray? {
            val z = if (zoom <= 1.0005f) 1f else zoom
            val cx = (if (quarter) showY else showX) / z
            val cy = (if (quarter) showX else showY) / z
            if (cx >= 0.9999f && cy >= 0.9999f) return null
            return floatArrayOf((1f - cx) / 2f, (1f - cy) / 2f, cx, cy)
        }
    }

    private fun EglCore.swapWindow() = EGL14.eglSwapBuffers(display, windowSurface)

    // Last in the class: the GL thread can start before the constructor is through, and then finds every field declared after this empty.
    init {
        handler.post { setupGl() }
    }
}
