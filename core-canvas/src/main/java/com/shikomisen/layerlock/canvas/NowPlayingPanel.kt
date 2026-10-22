package com.shikomisen.layerlock.canvas

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import com.shikomisen.layerlock.scene.ColorSpec
import com.shikomisen.layerlock.scene.NowPlayingLayer

/**
 * Layout and drawing for [NowPlayingLayer].
 *
 * ```
 * ┌──────┐  Title
 * │ art  │  Artist
 * │      │  ━━━━━━━━━━●──────────
 * └──────┘  1:23     ⏮  ⏯  ⏭    3:45
 * ```
 *
 * Buttons appear only for the actions the media session says it supports, and the bar only accepts a
 * drag when the session can seek. Tapping the artwork — or the title, when artwork is off — opens the
 * app that is playing. With no media session it still shows, as "Nothing playing" with faded controls,
 * so it stays where the user put it and can be hidden with its toggle like the notification list.
 * [layout] is shared by [draw] and the lock scene's touch handling.
 */
internal object NowPlayingPanel {

    class Metrics(size: Float) {
        val pad = size * 0.6f
        val titleSize = size
        val titleLine = size * 1.25f
        val artistSize = size * 0.82f
        val artistLine = artistSize * 1.3f
        val timeSize = size * 0.62f
        val barThickness = size * 0.16f
        val knobRadius = size * 0.3f
        val button = size * 1.5f
        val buttonGap = size * 1.0f
        val corner = size * 0.6f
        val touchSlack = size * 0.8f
    }

    class Result(
        val metrics: Metrics,
        val art: RectF?,
        val textLeft: Float,
        val textRight: Float,
        /** Where the total time ends: short of the hide / show toggle in the corner. */
        val timeRight: Float,
        val titleTop: Float,
        val artistTop: Float,
        val barY: Float,
        val previous: RectF,
        val playPause: RectF,
        val next: RectF,
        val slots: List<PanelSlot>,
    )

    fun layout(layer: NowPlayingLayer, media: NowPlaying?): Result {
        val metrics = Metrics(layer.style.fontSize)
        val width = Panels.boxWidth(layer)
        val height = Panels.boxHeight(layer)

        val artSide = height - metrics.pad * 2
        val art = if (layer.showArt && artSide >= layer.style.fontSize * 2) {
            RectF(metrics.pad, metrics.pad, metrics.pad + artSide, metrics.pad + artSide)
        } else {
            null
        }
        val textLeft = (art?.right ?: 0f) + metrics.pad
        val textRight = (width - metrics.pad).coerceAtLeast(textLeft + 1f)

        val titleTop = metrics.pad
        val artistTop = titleTop + metrics.titleLine
        val controlsCentreY = height - metrics.pad - metrics.button / 2f
        val barY = (artistTop + metrics.artistLine + controlsCentreY - metrics.button / 2f) / 2f

        val centreX = (textLeft + textRight) / 2f
        fun button(centre: Float) = RectF(
            centre - metrics.button / 2f,
            controlsCentreY - metrics.button / 2f,
            centre + metrics.button / 2f,
            controlsCentreY + metrics.button / 2f,
        )
        val playPause = button(centreX)
        val previous = button(centreX - metrics.button - metrics.buttonGap)
        val next = button(centreX + metrics.button + metrics.buttonGap)
        val toggleLeft = width - Panels.toggleSize(layer) - Panels.toggleMargin(layer)
        val timeRight = minOf(textRight, toggleLeft - metrics.pad / 2f)

        val slots = buildList {
            if (media == null) return@buildList
            // First, so the buttons and bar beside it win wherever they overlap.
            add(PanelSlot(PanelTarget.OpenPlayer, art ?: RectF(textLeft, titleTop, textRight, artistTop + metrics.artistLine)))
            if (media.canSkipPrevious) add(PanelSlot(PanelTarget.Previous, previous))
            add(PanelSlot(PanelTarget.PlayPause, playPause))
            if (media.canSkipNext) add(PanelSlot(PanelTarget.Next, next))
            if (media.canSeek && media.durationMs > 0) {
                add(
                    PanelSlot(
                        PanelTarget.Progress,
                        RectF(textLeft, barY - metrics.touchSlack, textRight, barY + metrics.touchSlack),
                    ),
                )
            }
        }

        return Result(metrics, art, textLeft, textRight, timeRight, titleTop, artistTop, barY, previous, playPause, next, slots)
    }

    /** Where a drag at [boxX] puts playback, as a fraction of the track. */
    fun seekFraction(layer: NowPlayingLayer, boxX: Float): Float {
        val result = layout(layer, null)
        val span = result.textRight - result.textLeft
        return if (span <= 0f) 0f else ((boxX - result.textLeft) / span).coerceIn(0f, 1f)
    }

    // -- Drawing -------------------------------------------------------------------------------

    /** Draws into a canvas already translated so the panel's box starts at the origin. */
    fun draw(
        canvas: Canvas,
        layer: NowPlayingLayer,
        media: NowPlaying?,
        interaction: PanelInteraction,
    ) {
        Panels.drawWithCurtain(
            canvas = canvas,
            layer = layer,
            collapse = interaction.collapseOf(layer.id),
            closedLabel = "♪",
            style = layer.style,
            opacity = layer.opacity,
        ) {
            drawContent(canvas, layer, media, interaction)
        }
    }

    private fun drawContent(canvas: Canvas, layer: NowPlayingLayer, media: NowPlaying?, interaction: PanelInteraction) {
        val result = layout(layer, media)
        val metrics = result.metrics
        val style = layer.style
        val opacity = layer.opacity
        val primary = ColorSpec.parse(style.color)
        val secondary = ColorSpec.withAlpha(primary, 0.7f)
        val accent = ColorSpec.parse(layer.accentColor)
        // With nothing playing, the controls are drawn faded: present, but plainly inactive.
        val controlsOpacity = if (media == null) opacity * 0.4f else opacity

        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        fill.color = ColorSpec.withAlpha(ColorSpec.parse(layer.cardColor), opacity)
        canvas.drawRoundRect(
            RectF(0f, 0f, Panels.boxWidth(layer), Panels.boxHeight(layer)),
            metrics.corner,
            metrics.corner,
            fill,
        )

        result.art?.let { artRect ->
            val art = media?.art
            if (art != null) {
                val save = canvas.save()
                val clip = Path().apply { addRoundRect(artRect, metrics.corner, metrics.corner, Path.Direction.CW) }
                canvas.clipPath(clip)
                val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                bitmapPaint.alpha = (opacity * 255).toInt().coerceIn(0, 255)
                canvas.drawBitmap(art, null, LayerGeometry.fit(art.width.toFloat(), art.height.toFloat(), artRect, cover = true), bitmapPaint)
                canvas.restoreToCount(save)
            } else {
                fill.color = ColorSpec.withAlpha(secondary, opacity * 0.25f)
                canvas.drawRoundRect(artRect, metrics.corner, metrics.corner, fill)
            }
        }

        val textWidth = result.textRight - result.textLeft
        val titlePaint = Panels.textPaint(style, metrics.titleSize, 600, primary, opacity)
        val artistPaint = Panels.textPaint(style, metrics.artistSize, 400, secondary, opacity)
        val title = media?.title?.takeIf { it.isNotBlank() } ?: if (media == null) "Nothing playing" else "Unknown track"
        canvas.drawText(
            Panels.ellipsize(title, titlePaint, textWidth),
            result.textLeft,
            Panels.baseline(result.titleTop, metrics.titleLine, titlePaint),
            titlePaint,
        )
        val subtitle = listOfNotNull(media?.artist, media?.album).firstOrNull { it.isNotBlank() }
            ?: if (media == null) "Now playing" else null
        subtitle?.let {
            canvas.drawText(
                Panels.ellipsize(it, artistPaint, textWidth),
                result.textLeft,
                Panels.baseline(result.artistTop, metrics.artistLine, artistPaint),
                artistPaint,
            )
        }

        // Progress: extrapolated from the session's last report, or wherever the user is dragging.
        val duration = media?.durationMs ?: 0L
        val position = media?.positionAt(SystemClock.elapsedRealtime()) ?: 0L
        val fraction = interaction.seekFraction
            ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
        val shownPosition = if (interaction.seekFraction != null) (fraction * duration).toLong() else position

        fill.color = ColorSpec.withAlpha(accent, controlsOpacity * 0.3f)
        val half = metrics.barThickness / 2f
        canvas.drawRoundRect(RectF(result.textLeft, result.barY - half, result.textRight, result.barY + half), half, half, fill)
        if (duration > 0) {
            val knobX = result.textLeft + textWidth * fraction
            fill.color = ColorSpec.withAlpha(accent, controlsOpacity)
            canvas.drawRoundRect(RectF(result.textLeft, result.barY - half, knobX, result.barY + half), half, half, fill)
            canvas.drawCircle(knobX, result.barY, metrics.knobRadius, fill)
        }

        val timePaint = Panels.textPaint(style, metrics.timeSize, 500, secondary, controlsOpacity)
        val timeBaseline = Panels.baseline(result.playPause.top, result.playPause.height(), timePaint)
        canvas.drawText(formatTime(shownPosition), result.textLeft, timeBaseline, timePaint)
        timePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(if (duration > 0) formatTime(duration) else "--:--", result.timeRight, timeBaseline, timePaint)

        fill.color = ColorSpec.withAlpha(accent, controlsOpacity)
        if (media == null || media.canSkipPrevious) drawSkip(canvas, result.previous, forward = false, fill)
        if (media?.isPlaying == true) drawPause(canvas, result.playPause, fill) else drawPlay(canvas, result.playPause, fill)
        if (media == null || media.canSkipNext) drawSkip(canvas, result.next, forward = true, fill)
    }

    private fun drawPlay(canvas: Canvas, bounds: RectF, paint: Paint) {
        val inset = bounds.width() * 0.2f
        val path = Path().apply {
            moveTo(bounds.left + inset * 1.3f, bounds.top + inset)
            lineTo(bounds.left + inset * 1.3f, bounds.bottom - inset)
            lineTo(bounds.right - inset, bounds.centerY())
            close()
        }
        canvas.drawPath(path, paint)
    }

    private fun drawPause(canvas: Canvas, bounds: RectF, paint: Paint) {
        val inset = bounds.width() * 0.22f
        val bar = bounds.width() * 0.18f
        val radius = bar / 3f
        canvas.drawRoundRect(RectF(bounds.left + inset, bounds.top + inset, bounds.left + inset + bar, bounds.bottom - inset), radius, radius, paint)
        canvas.drawRoundRect(RectF(bounds.right - inset - bar, bounds.top + inset, bounds.right - inset, bounds.bottom - inset), radius, radius, paint)
    }

    /** A triangle and a bar: ⏭ when [forward], ⏮ otherwise. */
    private fun drawSkip(canvas: Canvas, bounds: RectF, forward: Boolean, paint: Paint) {
        val inset = bounds.width() * 0.25f
        val bar = bounds.width() * 0.1f
        val top = bounds.top + inset
        val bottom = bounds.bottom - inset
        val path = Path()
        if (forward) {
            path.moveTo(bounds.left + inset, top)
            path.lineTo(bounds.left + inset, bottom)
            path.lineTo(bounds.right - inset - bar, bounds.centerY())
            path.close()
            canvas.drawRect(bounds.right - inset - bar, top, bounds.right - inset, bottom, paint)
        } else {
            path.moveTo(bounds.right - inset, top)
            path.lineTo(bounds.right - inset, bottom)
            path.lineTo(bounds.left + inset + bar, bounds.centerY())
            path.close()
            canvas.drawRect(bounds.left + inset, top, bounds.left + inset + bar, bottom, paint)
        }
        canvas.drawPath(path, paint)
    }

    /** "3:07", or "1:02:45" past an hour. */
    fun formatTime(millis: Long): String {
        val totalSeconds = (millis / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
    }
}
