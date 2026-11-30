package com.lanna.scan3d

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * วงแหวนแสดงความคืบหน้า 3 ระดับ (นอก = ต่ำ, กลาง = กลาง, ใน = สูง)
 * แต่ละวงแบ่งเป็น SEGMENTS ช่อง ช่องสีเขียว = ถ่ายแล้ว, สีเหลือง = ตำแหน่งปัจจุบัน
 */
class RingProgressView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var captured: Array<BooleanArray> = Array(ScanConfig.RINGS) { BooleanArray(ScanConfig.SEGMENTS) }
        set(value) { field = value; invalidate() }
    var currentRing = -1
    var currentSeg = -1

    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88000000.toInt() }
    private val rect = RectF()

    fun setPosition(ring: Int, seg: Int) {
        if (ring != currentRing || seg != currentSeg) {
            currentRing = ring; currentSeg = seg; invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(width, height) / 2f - 4f
        canvas.drawCircle(cx, cy, maxR, bgPaint)

        val rings = ScanConfig.RINGS
        val segs = ScanConfig.SEGMENTS
        val band = maxR * 0.78f / rings
        val sweepEach = 360f / segs
        val gap = 1.5f
        segPaint.strokeWidth = band * 0.75f

        for (r in 0 until rings) {
            val radius = maxR - band * (r + 0.5f) - 2f
            rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
            for (s in 0 until segs) {
                segPaint.color = when {
                    r == currentRing && s == currentSeg -> 0xFFFFEB3B.toInt()
                    captured[r][s] -> 0xFF43A047.toInt()
                    r == currentRing -> 0x88FFFFFF.toInt()
                    else -> 0x44FFFFFF
                }
                canvas.drawArc(rect, -90f + s * sweepEach + gap, sweepEach - 2 * gap, false, segPaint)
            }
        }

        val total = rings * segs
        val done = captured.sumOf { row -> row.count { it } }
        textPaint.textSize = maxR * 0.28f
        canvas.drawText("${done * 100 / total}%", cx, cy + textPaint.textSize / 3f, textPaint)
    }
}
