/* SPDX-License-Identifier: Apache-2.0
 *
 * Copyright © 2026 deeps kaskad
 */

package org.amnezia.awg.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import org.amnezia.awg.R
import org.amnezia.awg.panel.PanelTrafficPoint

/**
 * Traffic history drawn like the panel chart: two smoothed lines, download (server to
 * client) in panel blue and upload in panel green, with gradient fills, a grid labelled
 * in bytes per second, totals with the peak above the plot and a from/to bar below it.
 *
 * Time runs right-to-left like on the panel: the newest bucket is on the left. Buckets
 * without samples break the lines instead of drawing through the gap.
 *
 * A tap selects the nearest bucket and shows its time, rates and totals; the selection
 * is also exposed as the content description.
 */
class TrafficChartView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val downStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DOWN
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val upStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UP
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val downFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val upFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val downDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = DOWN }
    private val upDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = UP }
    private val gridPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GRID
            strokeWidth = 1f
        }
    private val guidePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GUIDE
            strokeWidth = 1f
        }
    private val tooltipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TOOLTIP_BG }
    private val axisPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = GRID
            style = Paint.Style.STROKE
            strokeWidth = 1f
        }
    private val labelPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LABEL
            textSize = 11f * scaledDensity
        }
    private val numberPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = NUMBER
            textSize = 11f * scaledDensity
        }
    private val squareRect = RectF()
    private val tooltipRect = RectF()
    private val axisRect = RectF()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())

    private var points: List<PanelTrafficPoint> = emptyList()
    private var spanHours: Int = 24
    private var stepSeconds: Int = 300

    private var buckets: List<Bucket?> = emptyList()
    private var bucketSeconds: Long = 300
    private var totalRx: Long = 0
    private var totalTx: Long = 0
    private var peakRate: Double = 0.0
    private var selectedIndex: Int = -1

    private var plotLeft: Float = 0f
    private var plotRight: Float = 0f
    private var plotTop: Float = 0f
    private var plotBottom: Float = 0f
    private var sampleX: MutableList<Float?> = mutableListOf()

    fun setPoints(newPoints: List<PanelTrafficPoint>, hours: Int = 24, step: Int = 300) {
        points = newPoints
        spanHours = hours
        stepSeconds = step.coerceAtLeast(1)
        selectedIndex = -1
        bucketize()
        contentDescription = context.getString(R.string.panel_stats_chart_description)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val legendHeight = 20f * density
        val axisHeight = 28f * density
        val legendBase = 4f * density + labelPaint.textSize
        plotTop = legendHeight + 6f * density
        plotBottom = height - axisHeight - 10f * density
        plotLeft = labelPaint.measureText("999.9 GiB/s") + 8f * density
        plotRight = width - 8f * density
        if (plotRight - plotLeft <= 0f || plotBottom - plotTop <= 0f) return

        drawGridOrEmpty(canvas, legendBase, top = height - axisHeight)
    }

    /** A tap picks the nearest bucket; a tap far from the plot keeps the current one. */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (sampleX.all { it == null }) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (selectAt(event.x)) return true
            }
            MotionEvent.ACTION_UP -> {
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun selectAt(x: Float): Boolean {
        var best = -1
        var bestDistance = Float.MAX_VALUE
        sampleX.forEachIndexed { index, sample ->
            if (sample == null) return@forEachIndexed
            val distance = kotlin.math.abs(sample - x)
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        if (best == selectedIndex) return false
        selectedIndex = best
        contentDescription =
            if (best >= 0) {
                val bucket = buckets[best]!!
                getString(
                    R.string.panel_stats_point_description,
                    formatTime(bucket.firstTs),
                    formatBytes(bucket.tx),
                    formatBytes(bucket.rx),
                )
            } else {
                context.getString(R.string.panel_stats_chart_description)
            }
        invalidate()
        return true
    }

    private fun getString(id: Int, vararg args: Any): String = context.getString(id, *args)

    // ------------------------------------------------------------------ layout

    private fun drawGridOrEmpty(canvas: Canvas, legendBase: Float, top: Float) {
        if (buckets.all { it == null }) {
            canvas.drawText(
                context.getString(R.string.panel_stats_no_history),
                plotLeft,
                (plotTop + plotBottom) / 2f,
                labelPaint,
            )
        } else {
            drawLegend(canvas, legendBase)
            drawGrid(canvas)
            drawRuns(canvas)
            if (selectedIndex in buckets.indices) drawSelection(canvas)
        }
        drawAxis(canvas, top)
    }

    private fun drawLegend(canvas: Canvas, baseline: Float) {
        val afterDown = drawKey(canvas, 0f, baseline, downDot, R.string.panel_stats_downloaded, totalTx)
        drawKey(canvas, afterDown + 12f * density, baseline, upDot, R.string.panel_stats_uploaded, totalRx)
        val peak = "${context.getString(R.string.panel_stats_peak)} ${formatRate(peakRate)}"
        canvas.drawText(peak, width - numberPaint.measureText(peak) - 4f * density, baseline, numberPaint)
    }

    private fun drawKey(
        canvas: Canvas,
        x: Float,
        baseline: Float,
        dot: Paint,
        label: Int,
        value: Long,
    ): Float {
        val size = 8f * density
        val top = baseline - labelPaint.textSize + (labelPaint.textSize - size) / 2f
        squareRect.set(x, top, x + size, top + size)
        canvas.drawRoundRect(squareRect, 2f * density, 2f * density, dot)
        var cursor = x + size + 6f * density
        val word = context.getString(label)
        canvas.drawText(word, cursor, baseline, labelPaint)
        cursor += labelPaint.measureText(word) + 4f * density
        val text = formatBytes(value)
        canvas.drawText(text, cursor, baseline, numberPaint)
        return cursor + numberPaint.measureText(text)
    }

    private fun drawAxis(canvas: Canvas, top: Float) {
        val height = 22f * density
        axisRect.set(0f, top, width.toFloat(), top + height)
        canvas.drawRoundRect(axisRect, 6f * density, 6f * density, axisPaint)
        val baseline = top + height / 2f + labelPaint.textSize / 3f
        val now = System.currentTimeMillis() / 1000
        val from = now - spanHours.coerceAtLeast(1) * 3600L
        // Newest on the left, like the panel.
        canvas.drawText(formatTime(now), 8f * density, baseline, labelPaint)
        val old = formatTime(from)
        canvas.drawText(old, width - labelPaint.measureText(old) - 8f * density, baseline, labelPaint)
    }

    // ------------------------------------------------------------------ plot

    private fun drawGrid(canvas: Canvas) {
        for (fraction in floatArrayOf(1f, 2f / 3f, 1f / 3f, 0f)) {
            val y = plotBottom - fraction * (plotBottom - plotTop)
            canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
            val label = if (fraction == 0f) "0" else formatRate(peakRate * fraction)
            canvas.drawText(label, 0f, y + labelPaint.textSize / 3f, labelPaint)
        }
    }

    private fun drawRuns(canvas: Canvas) {
        downFill.shader =
            LinearGradient(0f, plotTop, 0f, plotBottom, DOWN_FILL, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        upFill.shader =
            LinearGradient(0f, plotTop, 0f, plotBottom, UP_FILL, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        sampleX = MutableList(buckets.size) { null }
        var run = mutableListOf<Int>()
        fun closeRun() {
            if (run.isEmpty()) return
            if (run.size == 1) {
                val bucket = buckets[run[0]]!!
                val x = xAt(run[0])
                sampleX[run[0]] = x
                canvas.drawCircle(x, yAt(bucket.tx.toDouble() / bucketSeconds), 2.5f * density, downDot)
                canvas.drawCircle(x, yAt(bucket.rx.toDouble() / bucketSeconds), 2.5f * density, upDot)
            } else {
                for (key in run) sampleX[key] = xAt(key)
                drawArea(canvas, run, down = true)
                drawArea(canvas, run, down = false)
                drawLine(canvas, run, down = true)
                drawLine(canvas, run, down = false)
            }
            run = mutableListOf()
        }
        buckets.forEachIndexed { index, bucket ->
            if (bucket == null) {
                closeRun()
            } else {
                if (run.isNotEmpty() && index - run.last() > 1) closeRun()
                run.add(index)
            }
        }
        closeRun()
    }

    private fun xAt(key: Int): Float {
        val span = spanHours.coerceAtLeast(1) * 3600L
        return (plotLeft + (1 - (key * bucketSeconds + bucketSeconds / 2.0) / span) * (plotRight - plotLeft))
            .toFloat()
    }

    private fun yAt(rate: Double): Float {
        val scale = peakRate.takeIf { it > 0 } ?: 1.0
        return plotBottom - (rate / scale).toFloat() * (plotBottom - plotTop)
    }

    private fun rateOf(key: Int, down: Boolean): Double {
        val bucket = buckets[key]!!
        return (if (down) bucket.tx else bucket.rx).toDouble() / bucketSeconds
    }

    /**
     * A Catmull-Rom curve through the samples, clamped to the plot, like the panel:
     * straight segments on a sparse range would look like a saw.
     */
    private fun drawLine(canvas: Canvas, run: List<Int>, down: Boolean) {
        val path = android.graphics.Path()
        path.moveTo(xAt(run[0]), yAt(rateOf(run[0], down)))
        for (i in 0 until run.size - 1) {
            val p0 = run[max(i - 1, 0)]
            val p1 = run[i]
            val p2 = run[i + 1]
            val p3 = run[min(i + 2, run.size - 1)]
            if (run.size == 2) {
                path.lineTo(xAt(p2), yAt(rateOf(p2, down)))
            } else {
                val c1x = xAt(p1) + (xAt(p2) - xAt(p0)) / 6
                val c1y = yAt(rateOf(p1, down)) + (yAt(rateOf(p2, down)) - yAt(rateOf(p0, down))) / 6
                val c2x = xAt(p2) - (xAt(p3) - xAt(p1)) / 6
                val c2y = yAt(rateOf(p2, down)) - (yAt(rateOf(p3, down)) - yAt(rateOf(p1, down))) / 6
                path.cubicTo(
                    c1x, c1y.coerceIn(plotTop, plotBottom),
                    c2x, c2y.coerceIn(plotTop, plotBottom),
                    xAt(p2), yAt(rateOf(p2, down)).coerceIn(plotTop, plotBottom),
                )
            }
        }
        canvas.drawPath(path, if (down) downStroke else upStroke)
    }

    private fun drawArea(canvas: Canvas, run: List<Int>, down: Boolean) {
        val path = android.graphics.Path()
        path.moveTo(xAt(run[0]), plotBottom)
        path.lineTo(xAt(run[0]), yAt(rateOf(run[0], down)).coerceIn(plotTop, plotBottom))
        for (i in 0 until run.size - 1) {
            val p0 = run[max(i - 1, 0)]
            val p1 = run[i]
            val p2 = run[i + 1]
            val p3 = run[min(i + 2, run.size - 1)]
            if (run.size == 2) {
                path.lineTo(xAt(p2), yAt(rateOf(p2, down)).coerceIn(plotTop, plotBottom))
            } else {
                val c1x = xAt(p1) + (xAt(p2) - xAt(p0)) / 6
                val c1y = yAt(rateOf(p1, down)) + (yAt(rateOf(p2, down)) - yAt(rateOf(p0, down))) / 6
                val c2x = xAt(p2) - (xAt(p3) - xAt(p1)) / 6
                val c2y = yAt(rateOf(p2, down)) - (yAt(rateOf(p3, down)) - yAt(rateOf(p1, down))) / 6
                path.cubicTo(
                    c1x, c1y.coerceIn(plotTop, plotBottom),
                    c2x, c2y.coerceIn(plotTop, plotBottom),
                    xAt(p2), yAt(rateOf(p2, down)).coerceIn(plotTop, plotBottom),
                )
            }
        }
        path.lineTo(xAt(run.last()), plotBottom)
        path.close()
        canvas.drawPath(path, if (down) downFill else upFill)
    }

    private fun drawSelection(canvas: Canvas) {
        val bucket = buckets[selectedIndex] ?: return
        val x = sampleX[selectedIndex] ?: return
        canvas.drawLine(x, plotTop, x, plotBottom, guidePaint)
        val downY = yAt(bucket.tx.toDouble() / bucketSeconds)
        val upY = yAt(bucket.rx.toDouble() / bucketSeconds)
        canvas.drawCircle(x, downY, 3.5f * density, downDot)
        canvas.drawCircle(x, upY, 3.5f * density, upDot)
        val bucketLabel =
            if (bucketSeconds >= 3600) {
                getString(R.string.panel_stats_bucket_h, (bucketSeconds / 3600).toInt())
            } else {
                getString(R.string.panel_stats_bucket_min, max(bucketSeconds / 60, 1).toInt())
            }
        val first =
            getString(
                R.string.panel_stats_point_rate,
                formatTime(bucket.firstTs),
                formatRate(bucket.tx.toDouble() / bucketSeconds),
                formatRate(bucket.rx.toDouble() / bucketSeconds),
            )
        val second =
            "↓ ${formatBytes(bucket.tx)} ↑ ${formatBytes(bucket.rx)} · $bucketLabel"
        val padding = 6f * density
        val textWidth = max(labelPaint.measureText(first), labelPaint.measureText(second))
        val textHeight = labelPaint.textSize * 2 + padding * 2
        val left = min(max(x - textWidth / 2 - padding, plotLeft), plotRight - textWidth - padding * 2)
            .coerceAtLeast(plotLeft)
        val top = plotTop + 4f * density
        tooltipRect.set(left, top, left + textWidth + padding * 2, top + textHeight)
        canvas.drawRoundRect(tooltipRect, 4f * density, 4f * density, tooltipPaint)
        canvas.drawText(first, left + padding, top + padding + labelPaint.textSize * 0.8f, labelPaint)
        canvas.drawText(
            second, left + padding, top + padding + labelPaint.textSize * 1.8f, labelPaint,
        )
    }

    // ------------------------------------------------------------------ data

    private class Bucket(val start: Long, var firstTs: Long, var rx: Long, var tx: Long)

    /**
     * Sums the samples into panel-sized buckets over the requested range. A bucket without
     * samples stays null and breaks the lines; the label time is the first real sample.
     */
    private fun bucketize() {
        val span = spanHours.coerceAtLeast(1) * 3600L
        val native = max(1, (span / stepSeconds).toInt())
        val count = minOf(MAX_COLUMNS, native)
        // Same ceiling as the panel: ceil(span / count / step) buckets of `step`.
        bucketSeconds =
            max(stepSeconds.toLong(), ((span + count * stepSeconds - 1) / (count * stepSeconds)) * stepSeconds)
        val bucketCount = max(1, ((span + bucketSeconds - 1) / bucketSeconds).toInt())
        val now = System.currentTimeMillis() / 1000
        val start = max(now, points.maxOfOrNull { it.ts } ?: now) - span
        val sums = mutableMapOf<Int, Bucket>()
        totalRx = 0
        totalTx = 0
        for (point in points) {
            val key = ((point.ts - start) / bucketSeconds).toInt().coerceIn(0, bucketCount - 1)
            val bucket = sums.getOrPut(key) { Bucket(start + key * bucketSeconds, point.ts, 0, 0) }
            bucket.rx += point.rx
            bucket.tx += point.tx
            bucket.firstTs = min(bucket.firstTs, point.ts)
            totalRx += point.rx
            totalTx += point.tx
        }
        buckets = List(bucketCount) { sums[it] }
        peakRate =
            sums.values.maxOfOrNull { max(it.rx, it.tx).toDouble() / bucketSeconds } ?: 0.0
    }

    // ------------------------------------------------------------------ text

    private fun formatTime(ts: Long): String =
        if (spanHours >= 24) dateFormat.format(Date(ts * 1000)) else timeFormat.format(Date(ts * 1000))

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0"
        if (bytes < 1024) return "$bytes B"
        var value = bytes.toDouble() / 1024
        var unit = 0
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
    }

    private fun formatRate(bytesPerSecond: Double): String {
        if (bytesPerSecond <= 0) return "0 B/s"
        if (bytesPerSecond < 1024) return "${bytesPerSecond.toInt()} B/s"
        var value = bytesPerSecond / 1024
        var unit = 0
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(Locale.getDefault(), "%.1f %s/s", value, units[unit])
    }

    private companion object {
        const val MAX_COLUMNS = 240
        val DOWN = Color.parseColor("#7698FD")
        val UP = Color.parseColor("#6BD586")
        val DOWN_FILL = Color.parseColor("#807698FD")
        val UP_FILL = Color.parseColor("#806BD586")
        const val GRID = 0x14FFFFFF
        val GUIDE = 0x80AEAEAE.toInt()
        val LABEL = Color.parseColor("#AEAEAE")
        val NUMBER = Color.parseColor("#F2F2F2")
        val TOOLTIP_BG = Color.parseColor("#2E2E2E")
    }
}
