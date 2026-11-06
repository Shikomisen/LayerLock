package com.shikomisen.layerlock.canvas.collage

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import com.shikomisen.layerlock.canvas.AssetSource
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.ColorSpec
import kotlin.math.roundToInt

/**
 * Draws a [CollageLayer] into its box. The canvas arrives already translated to the box's top-left
 * and scaled, exactly as for a panel.
 *
 * Synchronous and non-blocking like the rest of the renderer: photos that have not decoded yet are
 * *requested* from the asset source (which decodes off-thread) and drawn as placeholders meanwhile.
 * The timeline asks for each slot's next photo too, so by the time a slot changes, its photo is
 * normally already there.
 */
class CollageRenderer {

    private val painter = SlotPainter()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(110, 255, 255, 255)
        pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
    }

    /**
     * The layer's opacity is applied once, over the whole collage, through an offscreen layer —
     * never multiplied into each draw. A transition draws one photo over another: multiplied in,
     * a crossfade's outgoing photo shows through at `opacity × (1 − opacity)` until the very last
     * frame (25% at opacity 0.5) and then vanishes at once, and the transitions that draw the
     * incoming photo first (uncover, zoom out, door, split open) have it suddenly show through the
     * old one at their first frame. The gap colour showed through the photos the same way. Fully
     * opaque, the collage draws straight to the canvas, with no layer to pay for.
     */
    fun draw(
        canvas: Canvas,
        layer: CollageLayer,
        timeMillis: Long,
        assets: AssetSource,
        inEditor: Boolean,
    ) {
        val plan = CollagePlan.of(layer)

        plan.urisNeeded(timeMillis).forEach { (uri, kind) ->
            assets.request(uri, kind == CollageMediaKind.VIDEO, plan.decodeWidth, plan.decodeHeight)
        }

        val opacity = layer.opacity.coerceIn(0f, 1f)
        if (opacity >= 1f) {
            drawCollage(canvas, plan, layer, timeMillis, assets)
        } else if (opacity > 0f) {
            // Bounded by the plan's reach, not the box: a tile spinning or flipping in an edge slot
            // pokes out past the box, and at full opacity nothing crops it either.
            val save = canvas.saveLayerAlpha(plan.reach, (opacity * 255f).roundToInt())
            try {
                drawCollage(canvas, plan, layer, timeMillis, assets)
            } finally {
                canvas.restoreToCount(save)
            }
        }

        // An empty collage in the editor shows its slots, so the layout is visible before any photo
        // has been picked. Editor chrome, so drawn over the layer rather than in it: the outline
        // stays visible however faded or dimmed the collage is. Elsewhere an empty slot is just the
        // faint placeholder.
        if (inEditor && layer.items.isEmpty()) {
            val slots = plan.slots
            for (i in slots.indices) canvas.drawPath(slots[i].path, outlinePaint)
        }
    }

    /** The gap fill, every slot and the dim, fully opaque: [draw] applies the layer's opacity. */
    private fun drawCollage(
        canvas: Canvas,
        plan: CollagePlan,
        layer: CollageLayer,
        timeMillis: Long,
        assets: AssetSource,
    ) {
        val timeline = plan.timeline
        val slots = plan.slots

        val gapColor = ColorSpec.parse(layer.gapColor)
        if (Color.alpha(gapColor) > 0) {
            fillPaint.color = gapColor
            canvas.drawRect(0f, 0f, plan.boxWidth, plan.boxHeight, fillPaint)
        }

        val hardware = canvas.isHardwareAccelerated
        for (i in slots.indices) {
            val slot = slots[i]
            painter.begin(canvas, slot, 1f)
            val state = timeline.slotState(slot.index, timeMillis)
            val incoming = mediaFor(
                layer,
                slot.index,
                state.item,
                state.itemAgeMillis,
                state.event,
                timeMillis,
                timeline,
                assets,
                hardware,
            )

            if (state.isTransitioning) {
                val outgoing = mediaFor(
                    layer,
                    slot.index,
                    state.previousItem,
                    state.itemAgeMillis + timeline.periodMillis,
                    state.event - timeline.slotCount,
                    timeMillis,
                    timeline,
                    assets,
                    hardware,
                )
                CollageTransitions.draw(
                    painter = painter,
                    transition = state.transition,
                    t = state.progress,
                    from = outgoing,
                    to = incoming,
                    seed = CollageTimeline.mix(layer.seed.toLong(), state.event),
                )
            } else {
                painter.drawMedia(incoming)
            }
        }

        if (layer.dim > 0f) {
            fillPaint.color = Color.BLACK
            fillPaint.alpha = (layer.dim.coerceIn(0f, 1f) * 255f).toInt()
            for (i in slots.indices) canvas.drawPath(slots[i].path, fillPaint)
        }
    }

    private fun mediaFor(
        layer: CollageLayer,
        slot: Int,
        index: Int,
        ageMillis: Long,
        event: Long,
        timeMillis: Long,
        timeline: CollageTimeline,
        assets: AssetSource,
        hardware: Boolean,
    ): SlotMedia {
        val item = layer.items.getOrNull(index) ?: return SlotMedia.EMPTY
        val bitmap = liveFrame(item.uri, item.kind, layer, assets, hardware) ?: assets.bitmap(item.uri)

        if (!layer.kenBurns) return SlotMedia(bitmap, item.focusX, item.focusY)

        // Ken Burns: a slow zoom and a drift along a line, both driven by `travel`, 0..1.
        val life = (timeline.periodMillis + timeline.transitionMillis).coerceAtLeast(1L)
        val seed = layer.seed.toLong()
        val zoomedIn: Float
        val travel: Float
        val angle: Double
        if (timeline.itemCount < 2) {
            // One photo: its slot never changes, but the age still resets every period, so driven
            // by age the zoom would snap from its end back to its start every few seconds, often
            // reversing too. Instead the wall clock drives a triangle wave, in over one photo's
            // life and back out over the next, eased at the turns so it never jerks, along a
            // direction fixed per slot. Each slot starts at its own point in the wave, so a mosaic
            // of one photo does not breathe in unison.
            val cycle = 2L * life
            val offset = (CollageTimeline.unitHash(seed, slot.toLong(), KEN_BURNS_SALT + 2) * cycle).toLong()
            val phase = Math.floorMod(timeMillis + offset, cycle)
            val triangle = (if (phase < life) phase else cycle - phase).toFloat() / life
            travel = Easing.inOutSine(triangle)
            zoomedIn = travel
            angle = CollageTimeline.unitHash(seed, slot.toLong(), KEN_BURNS_SALT + 3) * 2.0 * Math.PI
        } else {
            // From the moment the photo starts arriving until the end of its outgoing transition,
            // towards a corner picked per change, zooming in or out as picked per change too.
            travel = (ageMillis.toFloat() / life).coerceIn(0f, 1f)
            val zoomingIn = CollageTimeline.mix(seed, event, KEN_BURNS_SALT) and 1L == 0L
            zoomedIn = if (zoomingIn) travel else 1f - travel
            angle = CollageTimeline.unitHash(seed, event, KEN_BURNS_SALT + 1) * 2.0 * Math.PI
        }
        val drift = KEN_BURNS_DRIFT * (travel - 0.5f)
        return SlotMedia(
            bitmap = bitmap,
            focusX = item.focusX,
            focusY = item.focusY,
            zoom = 1f + KEN_BURNS_ZOOM * zoomedIn,
            panX = (kotlin.math.cos(angle) * drift).toFloat(),
            panY = (kotlin.math.sin(angle) * drift).toFloat(),
        )
    }

    /** A live video frame when the host is playing this item and this canvas can draw it. */
    private fun liveFrame(
        uri: String,
        kind: CollageMediaKind,
        layer: CollageLayer,
        assets: AssetSource,
        hardware: Boolean,
    ): Bitmap? {
        if (kind != CollageMediaKind.VIDEO || !layer.playVideos) return null
        val frame = assets.liveFrame(uri) ?: return null
        return frame.takeIf { hardware || it.config != Bitmap.Config.HARDWARE }
    }

    private companion object {
        const val KEN_BURNS_ZOOM = 0.14f
        const val KEN_BURNS_DRIFT = 0.06f
        const val KEN_BURNS_SALT = 0x4B42L
    }
}
