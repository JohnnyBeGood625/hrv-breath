package io.github.hrvbreath

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min

private fun View.dp(v: Float) = v * resources.displayMetrics.density
private fun View.sp(v: Float) = v * resources.displayMetrics.scaledDensity

/** Last 60 s: heart rate line plus breathing wave from the accelerometer. */
class ChartView(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {
    private val hrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(2.5f); color = ctx.getColor(R.color.accent)
        strokeJoin = Paint.Join.ROUND
    }
    private val brPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.5f); color = ctx.getColor(R.color.breath); alpha = 150
    }
    private val gridPaint = Paint().apply { color = ctx.getColor(R.color.grid); strokeWidth = dp(1f) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ctx.getColor(R.color.muted); textSize = sp(12f) }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val now = SystemClock.elapsedRealtime()
        val span = 60_000f
        val w = width.toFloat()
        val h = height.toFloat()
        val left = dp(34f)
        val top = dp(6f)
        // Two lanes: heart rate on top, breathing wave below.
        val split = h * 0.62f
        val bottom = split - dp(6f)
        val brTop = split + dp(6f)
        val brBottom = h - dp(4f)
        fun x(t: Long) = left + (w - left) * (1f - (now - t) / span)

        c.drawLine(left, top, w, top, gridPaint)
        c.drawLine(left, bottom, w, bottom, gridPaint)
        c.drawLine(left, (brTop + brBottom) / 2f, w, (brTop + brBottom) / 2f, gridPaint)

        val br = Live.breathSnapshot()
        if (br.size >= 2) {
            path.reset()
            var started = false
            val mid = (brTop + brBottom) / 2f
            val amp = (brBottom - brTop) / 2f / 3f
            for ((t, v) in br) {
                val px = x(t)
                if (px < left) continue
                val py = mid - v * amp
                if (!started) { path.moveTo(px, py); started = true } else path.lineTo(px, py)
            }
            c.drawPath(path, brPaint)
        }

        val hr = Live.hrSnapshot()
        if (hr.size < 2) {
            label.textAlign = Paint.Align.CENTER
            c.drawText(context.getString(R.string.waiting), w / 2f, h / 2f, label)
            label.textAlign = Paint.Align.LEFT
            return
        }
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for ((t, v) in hr) if (now - t <= span) { lo = min(lo, v); hi = maxOf(hi, v) }
        if (lo > hi) return
        lo = floor(lo - 2f)
        hi = ceil(hi + 2f)
        if (hi - lo < 10f) { val m = (hi + lo) / 2f; lo = m - 5f; hi = m + 5f }
        fun y(v: Float) = bottom - (v - lo) / (hi - lo) * (bottom - top)

        path.reset()
        var started = false
        for ((t, v) in hr) {
            val px = x(t)
            if (px < left) continue
            if (!started) { path.moveTo(px, y(v)); started = true } else path.lineTo(px, y(v))
        }
        c.drawPath(path, hrPaint)
        label.textAlign = Paint.Align.LEFT
        c.drawText(hi.toInt().toString(), 0f, top + label.textSize, label)
        c.drawText(lo.toInt().toString(), 0f, bottom, label)
    }
}

/** Breathing pacer: the circle grows on inhale and shrinks on exhale. */
class PacerView(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ctx.getColor(R.color.accent) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(2f); color = ctx.getColor(R.color.muted)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ctx.getColor(R.color.on_accent); textAlign = Paint.Align.CENTER; textSize = sp(20f)
        isFakeBoldText = true
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(width, height) / 2f - dp(4f)
        val minR = maxR * 0.3f
        c.drawCircle(cx, cy, maxR, ring)
        if (!Live.pacerOn) {
            fill.alpha = 90
            c.drawCircle(cx, cy, minR, fill)
            return
        }
        val (inhale, p) = Live.pacerPhase(SystemClock.elapsedRealtime())
        val e = ((1 - cos(PI * p)) / 2).toFloat()
        val r = if (inhale) minR + (maxR - minR) * e else maxR - (maxR - minR) * e
        fill.alpha = 220
        c.drawCircle(cx, cy, r, fill)
        c.drawText(
            context.getString(if (inhale) R.string.inhale else R.string.exhale),
            cx, cy + text.textSize / 3f, text
        )
        postInvalidateOnAnimation()
    }
}
