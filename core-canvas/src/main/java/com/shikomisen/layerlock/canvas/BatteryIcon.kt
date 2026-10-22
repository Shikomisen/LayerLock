package com.shikomisen.layerlock.canvas

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/**
 * The battery widget's icon: an upright battery outline, filled from the bottom to the current
 * charge, in the widget's own text colour — red at or below [LOW_PERCENT], as status bars do.
 *
 * Drawn into the slot the widget's placeholder glyph occupies (see [TextPainter.drawWithLeadingIcon])
 * and sitting on the text baseline at roughly cap height, so it lines up with the percentage beside it.
 */
internal object BatteryIcon {

    private const val LOW_PERCENT = 15
    private const val LOW_COLOUR = 0xFFFF5A5F.toInt()

    fun draw(canvas: Canvas, left: Float, advance: Float, baseline: Float, fontSize: Float, percent: Int, textPaint: Paint) {
        val height = fontSize * 0.7f
        val width = minOf(advance * 0.9f, height * 0.56f)
        val centreX = left + advance / 2f
        val nubHeight = height * 0.09f
        val stroke = width * 0.13f

        val body = RectF(centreX - width / 2f, baseline - height + nubHeight, centreX + width / 2f, baseline)
        val corner = width * 0.2f

        // Copies colour, alpha and any drop shadow from the text, so the icon reads as part of it.
        val outline = Paint(textPaint).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
        val inset = stroke / 2f
        canvas.drawRoundRect(
            RectF(body.left + inset, body.top + inset, body.right - inset, body.bottom - inset),
            corner,
            corner,
            outline,
        )

        val fill = Paint(textPaint).apply { style = Paint.Style.FILL }
        val nubWidth = width * 0.42f
        canvas.drawRect(centreX - nubWidth / 2f, body.top - nubHeight, centreX + nubWidth / 2f, body.top + inset, fill)

        val level = percent.coerceIn(0, 100) / 100f
        if (level > 0f) {
            val gap = stroke * 1.4f
            val inner = RectF(body.left + gap, body.top + gap, body.right - gap, body.bottom - gap)
            if (percent <= LOW_PERCENT) fill.color = withAlphaOf(LOW_COLOUR, textPaint.alpha)
            canvas.drawRoundRect(
                RectF(inner.left, inner.bottom - inner.height() * level, inner.right, inner.bottom),
                corner / 2f,
                corner / 2f,
                fill,
            )
        }
    }

    private fun withAlphaOf(colour: Int, alpha: Int): Int = (alpha shl 24) or (colour and 0x00FFFFFF)
}
