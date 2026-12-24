package com.authrec.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.widget.SeekBar
import kotlin.math.roundToInt

/**
 * The player's timeline, in milliseconds. While it is dragged the time grows out of the knob and
 * rides above it, clear of the finger, and goes again shortly after (owner, 2026-12-24: like the
 * number on the EV slider; "unnecessary to have that time there all the time").
 *
 * The number is drawn above the view's own box: what holds the bar must not clip its children.
 */
internal class TimelineBar(context: Context) : SeekBar(context) {
    /** A finger took hold of the knob, or let it go. */
    var onHold: (Boolean) -> Unit = {}
    /** Dragged to here (ms). */
    var onDrag: (Int) -> Unit = {}

    private var grow = 0f
    private var animator: ValueAnimator? = null
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0xC0000000.toInt())
    }

    init {
        progressTintList = ColorStateList.valueOf(Glass.ACCENT)
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        progressBackgroundTintList = ColorStateList.valueOf(0xE0FFFFFF.toInt())
        // More to take hold of than the thin line shows.
        setPadding(dp(16), dp(14), dp(16), dp(14))
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, at: Int, byUser: Boolean) {
                stateDescription = timeText(at)
                if (byUser) onDrag(at)
            }
            override fun onStartTrackingTouch(s: SeekBar) { growTo(1f, 0, 120); onHold(true) }
            override fun onStopTrackingTouch(s: SeekBar) { growTo(0f, 500, 250); onHold(false) }
        })
    }

    private fun growTo(target: Float, delayMs: Long, ms: Long) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(grow, target).apply {
            startDelay = delayMs
            duration = ms
            addUpdateListener { grow = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val knob = thumb ?: return
        if (grow <= 0f) return
        val x = paddingLeft - thumbOffset + knob.bounds.exactCenterX()
        val y = paddingTop + knob.bounds.exactCenterY()
        label.textSize = Glass.dp(context, 10f + 14f * grow)
        label.alpha = (255 * grow).roundToInt()
        val text = timeText(progress)
        val half = label.measureText(text) / 2
        canvas.drawText(text, x.coerceIn(half, (width - half).coerceAtLeast(half)), y - Glass.dp(context, 6f + 26f * grow), label)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        grow = 0f
        super.onDetachedFromWindow()
    }

    companion object {
        /** "0:02", "12:40", "1:02:03". */
        fun timeText(ms: Int): String {
            val s = ms / 1000
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
    }
}
