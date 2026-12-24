package com.authrec.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The ruler beside the Glass lens track while a finger drags along it to zoom (owner, 2026-12-19:
 * "slitted lines that fade out on sides … similar to how shutter etc sliders have it"). Fine ticks
 * on a drum that turns with the zoom, in the ISO / shutter dial's style ([ValueDial]): white on a
 * fixed accent mark, fading out towards both ends, where they also close up as on a drum seen
 * from the front. The back lenses' own factors (where the zoom hands over) are accent ticks with
 * their names, every doubling a longer white one; past the mark the zoom reads "2.4×" with its
 * 35 mm equivalent.
 *
 * [vertical]: a column in landscape, the zoom growing downwards as the track's lenses do (the
 * drag up zooms in, so the drum turns with the finger); upright a row, growing to the right. The
 * ticks hang from the edge facing the track and the readout sits past their far end, away from
 * the thumb on the track. It draws a few dozen lines: light enough for a clip.
 *
 * While it's up the drum itself can be dragged too (owner, 2026-12-22: "when it comes out, you can
 * actually drag the ruler yourself"): it turns with the finger, as the ISO and shutter dials do.
 */
internal class ZoomRuler(context: Context) : View(context) {

    /** A column with the track on its right (landscape), or a row with the track below it (upright). */
    var vertical = true
        set(v) { if (field != v) { field = v; scrim.shader = null; invalidate() } }

    // NaN until the first [set], so even a first showing at exactly 1.0× gets its readout (it
    // started at 1 and "1.0×" was never written: only "23 mm" showed, X14 2026-12-21).
    private var total = Float.NaN
    private var mm: Float? = null
    private var from = 1f
    private var to = 6f
    private var marks: List<Pair<Float, String>> = emptyList()
    private var value = ""
    private var equiv = ""

    /**
     * [total]: the lens's factor times the digital zoom; [mm]: the 35 mm equivalent (null: none
     * shown); [from]..[to]: the zoom the drum runs over (its ticks stop there); [marks]: the
     * lenses' factors and names.
     */
    fun set(total: Float, mm: Float?, from: Float, to: Float, marks: List<Pair<Float, String>>) {
        if (total == this.total && mm == this.mm && from == this.from && to == this.to && marks == this.marks) return
        if (total != this.total) value = (if (total >= 9.95f) "%.0f×" else "%.1f×").format(java.util.Locale.US, total)
        if (mm != this.mm) equiv = mm?.let { "%.0f mm".format(it) } ?: ""
        this.total = total
        this.mm = mm
        this.from = from
        this.to = to
        this.marks = marks
        invalidate()
    }

    /** The drum turned under a finger, by this many doublings (more is closer). */
    var onTurn: ((Float) -> Unit)? = null
    /** A finger is on the ruler (true), or has left it (false; [onTap] comes instead of it for a tap). */
    var onHeld: ((Boolean) -> Unit)? = null
    var onTap: (() -> Unit)? = null
    /** Off while it fades out: what it lay over is on its way back and takes the touches again. */
    var grabbable = false

    private var turning = false
    private var last = 0f
    private var fingers = 0

    @android.annotation.SuppressLint("ClickableViewAccessibility") // a quicker way to what the lens track does
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val at = if (vertical) e.y else e.x
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!grabbable) return false
                turning = false
                last = at
                fingers = 1
                parent?.requestDisallowInterceptTouchEvent(true)
                onHeld?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> {
                // Another finger came or went: the first one's place may be another finger's now.
                if (e.pointerCount != fingers) { fingers = e.pointerCount; last = at; return true }
                if (!turning && abs(at - last) >= dp(6f)) { turning = true; last = at }
                if (turning && at != last) {
                    onTurn?.invoke((last - at) / step)
                    last = at
                }
            }
            MotionEvent.ACTION_UP -> if (turning) onHeld?.invoke(false) else onTap?.invoke()
            MotionEvent.ACTION_CANCEL -> onHeld?.invoke(false)
        }
        return true
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    /** Pixels of the drum's surface per doubling of the zoom. */
    private val step = dp(STEP_DP)

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1.2f) }
    /** A soft dark edge under each line, for the ruler over a bright picture (upright it lies on the image). */
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; strokeWidth = dp(2.8f); strokeCap = Paint.Cap.ROUND }
    private val centre = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Glass.ACCENT; strokeWidth = dp(3f); strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(10f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(3f, 0f, 1f, 0x80000000.toInt())
    }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(16f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setShadowLayer(4f, 0f, 1f, 0x99000000.toInt())
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Glass.TEXT_DIM
        textSize = dp(11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(3f, 0f, 1f, 0x99000000.toInt())
    }
    private val arrow = Path()
    /**
     * A soft dark oval behind the ticks and the readout: upright the ruler lies on the image, and
     * over a bright sky the white ticks and "2.4×" were lost. (On the black margin it doesn't show.)
     */
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG)

    // Across the ruler, from the edge facing the track: the arrow, the ticks (ending together on
    // the far side, as the dial's do on its labels' side), then the names and the readout: in a
    // column the readout is level with the mark and the names step aside for it; in a row it has
    // a line of its own above the names, so every lens keeps its name.
    private val arrowDepth = dp(7f)
    private val tickEnd = dp(23f)
    private val textFrom = dp(29f)
    private val readoutFrom get() = if (vertical) textFrom else textFrom + dp(12f)

    // Where a point is drawn: [along] the ruler and [across] from the edge facing the track.
    private fun x(along: Float, across: Float) = if (vertical) width - across else along
    private fun y(along: Float, across: Float) = if (vertical) along else height - across

    private fun line(c: Canvas, along: Float, a0: Float, a1: Float, paint: Paint) =
        c.drawLine(x(along, a0), y(along, a0), x(along, a1), y(along, a1), paint)

    /** A tick with its dark edge, at [alpha] (0..1). */
    private fun tickAt(c: Canvas, along: Float, length: Float, color: Int, alpha: Float) {
        shade.alpha = (45 * alpha).toInt()
        line(c, along, tickEnd - length, tickEnd, shade)
        tick.color = color
        tick.alpha = (255 * alpha).toInt()
        line(c, along, tickEnd - length, tickEnd, tick)
    }

    /** A name beside its tick. */
    private fun labelAt(c: Canvas, along: Float, text: String, color: Int, alpha: Float) {
        label.color = color
        label.alpha = (255 * alpha).toInt()
        if (vertical) {
            label.textAlign = Paint.Align.RIGHT
            c.drawText(text, x(along, textFrom), along + label.textSize * 0.36f, label)
        } else {
            label.textAlign = Paint.Align.CENTER
            c.drawText(text, along, y(along, textFrom), label)
        }
    }

    override fun onDraw(c: Canvas) {
        val length = (if (vertical) height else width).toFloat()
        if (length <= 0f || to <= from || total.isNaN()) return
        val mid = length / 2f
        // The drum's radius: its rim meets the ruler's ends, so a quarter turn each way shows.
        val radius = mid

        if (scrim.shader == null) {
            // A unit circle's gradient stretched over the ruler; clear before the far edge (the
            // one on the image upright), cut only at the edge facing the track, on the black margin.
            val g = RadialGradient(0f, 0f, 1f, intArrayOf(0x70000000, 0x4D000000, 0), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            val centreAcross = if (vertical) dp(36f) else dp(30f)
            val reachAcross = if (vertical) dp(40f) else dp(46f)
            g.setLocalMatrix(Matrix().apply {
                setScale(if (vertical) reachAcross else mid, if (vertical) mid else reachAcross)
                postTranslate(x(mid, centreAcross), y(mid, centreAcross))
            })
            scrim.shader = g
        }
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrim)
        val here = log2(total)

        // How far a point at [arc] along the drum's surface shows from the middle, or NaN round the back.
        fun onDrum(arc: Float): Float = if (abs(arc) >= radius * HALF_PI) Float.NaN else radius * sin(arc / radius)
        // Fading out towards the ends like the dial's (linear in the distance on screen).
        fun fadeAt(off: Float) = (1f - abs(off) / radius).coerceIn(0f, 1f)

        // Names that pass behind the readout (a column) or under the mark (a row) step aside.
        big.textAlign = if (vertical) Paint.Align.RIGHT else Paint.Align.CENTER
        val valueW = big.measureText(value)
        val clearBefore = if (vertical) dp(14f) else dp(4f)
        val clearAfter = if (vertical) dp(30f) else dp(4f)
        fun nameFade(off: Float) = ((if (off < 0) -off - clearBefore else off - clearAfter) / dp(10f)).coerceIn(0f, 1f)

        // Fine ticks, PER a doubling; longer at each half and whole doubling.
        val reach = radius * HALF_PI / step * PER
        val k0 = max(ceil(log2(from) * PER - 1e-3f).toInt(), ceil(here * PER - reach).toInt())
        val k1 = min(floor(log2(to) * PER + 1e-3f).toInt(), floor(here * PER + reach).toInt())
        for (k in k0..k1) {
            val off = onDrum((k.toFloat() / PER - here) * step)
            if (off.isNaN()) continue
            val fade = fadeAt(off)
            if (fade <= 0.01f) continue
            val whole = k % PER == 0
            val len = if (whole) dp(13f) else if (k % (PER / 2) == 0) dp(9f) else dp(5.5f)
            tickAt(c, mid + off, len, Color.WHITE, fade * (if (whole) 0.95f else 0.7f))
            // Whole doublings by name (2×, 4×, 8×) where no lens has its own name close by.
            val name = if (whole) DOUBLINGS.getOrNull(k / PER + 2) else null
            if (name != null && marks.none { abs(log2(it.first) - k.toFloat() / PER) < 0.3f }) {
                val nf = nameFade(off)
                if (nf > 0f) labelAt(c, mid + off, name, Color.WHITE, fade * nf * 0.75f)
            }
        }
        // The lenses, where the zoom hands over.
        for ((f, name) in marks) {
            if (f < from * 0.999f || f > to * 1.001f) continue
            val off = onDrum((log2(f) - here) * step)
            if (off.isNaN()) continue
            val fade = fadeAt(off)
            if (fade <= 0.01f) continue
            tickAt(c, mid + off, dp(16f), Glass.ACCENT, fade)
            val nf = nameFade(off)
            if (nf > 0f) labelAt(c, mid + off, name, Glass.ACCENT, fade * nf)
        }

        // The fixed mark the drum turns under, and its arrow on the track's side.
        shade.alpha = 60
        line(c, mid, dp(5f), tickEnd + dp(3f), shade)
        line(c, mid, dp(5f), tickEnd + dp(3f), centre)
        val s = dp(5f)
        arrow.reset()
        arrow.moveTo(x(mid - s, 0f), y(mid - s, 0f))
        arrow.lineTo(x(mid + s, 0f), y(mid + s, 0f))
        arrow.lineTo(x(mid, arrowDepth), y(mid, arrowDepth))
        arrow.close()
        centre.style = Paint.Style.FILL
        c.drawPath(arrow, centre)
        centre.style = Paint.Style.STROKE

        // The readout past the mark: the zoom, its 35 mm equivalent under it (column) or beside it (row).
        val cap = big.textSize * 0.36f
        if (vertical) {
            small.textAlign = Paint.Align.RIGHT
            c.drawText(value, x(mid, readoutFrom), mid + cap, big)
            if (equiv.isNotEmpty()) c.drawText(equiv, x(mid, readoutFrom), mid + cap + dp(15f), small)
        } else {
            small.textAlign = Paint.Align.LEFT
            val base = y(mid, readoutFrom)
            c.drawText(value, mid, base, big)
            if (equiv.isNotEmpty()) c.drawText(equiv, mid + valueW / 2 + dp(6f), base, small)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scrim.shader = null
    }

    private fun log2(v: Float) = (ln(v.toDouble()) / LN2).toFloat()

    companion object {
        /** Drum surface per doubling: a little under the drag's 90 dp, so 0.6×–2.6× fit a landscape column. */
        const val STEP_DP = 72f
        /** Ticks per doubling. */
        const val PER = 10
        /** The whole doublings' names, from ¼× (made once: the ruler is drawn while recording). */
        private val DOUBLINGS = arrayOf("0.25×", "0.5×", "1×", "2×", "4×", "8×", "16×", "32×", "64×")
        private const val HALF_PI = (PI / 2).toFloat()
        private val LN2 = ln(2.0)
    }
}
