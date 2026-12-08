package com.shikomisen.layerlock.canvas

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import com.shikomisen.layerlock.scene.ColorSpec
import com.shikomisen.layerlock.scene.Layer
import com.shikomisen.layerlock.scene.NotificationListLayer
import com.shikomisen.layerlock.scene.NowPlayingLayer
import com.shikomisen.layerlock.scene.Scene
import com.shikomisen.layerlock.scene.TextStyleSpec
import com.shikomisen.layerlock.scene.isPanel
import com.shikomisen.layerlock.scene.textStyle
import kotlin.math.cos
import kotlin.math.sin

/**
 * Something on a panel layer that responds to touch.
 *
 * Panels ([NotificationListLayer], [NowPlayingLayer]) are drawn by the shared canvas renderer like
 * every other layer, so the lock scene cannot attach click listeners to them. Instead each panel's
 * layout reports where its touchable parts are, and the lock scene hit-tests a touch against that
 * same layout — the renderer and the touch handling read one set of rectangles, so a tap always lands
 * on exactly what was drawn there.
 */
sealed interface PanelTarget {
    /** Stable identity, for expansion and swipe state. */
    val id: String

    /** [nested] when it is listed inside an expanded app group, where a tap opens it straight away. */
    data class Notification(val key: String, val clearable: Boolean, val nested: Boolean = false) : PanelTarget {
        override val id: String get() = key
    }

    /** One app's older notifications, collapsed into a single row. */
    data class AppGroup(val packageName: String, val keys: List<String>, val clearableKeys: List<String>) : PanelTarget {
        override val id: String get() = "group:$packageName"
    }

    data object Previous : PanelTarget {
        override val id: String get() = "media:previous"
    }

    data object PlayPause : PanelTarget {
        override val id: String get() = "media:play_pause"
    }

    data object Next : PanelTarget {
        override val id: String get() = "media:next"
    }

    data object Progress : PanelTarget {
        override val id: String get() = "media:progress"
    }

    /** "+ N more" under a notification column: opens the column as a scrollable list. */
    data class More(val column: Int) : PanelTarget {
        override val id: String get() = "more:$column"
    }

    /** "Show less" at the end of a scrolling column: puts it back. */
    data class Less(val column: Int) : PanelTarget {
        override val id: String get() = "less:$column"
    }

    /** The whole of a scrolling column, so a vertical drag anywhere in it scrolls. */
    data class ScrollArea(val column: Int) : PanelTarget {
        override val id: String get() = "scroll:$column"
    }

    /** The small round button that closes a panel like a curtain, and opens it again. */
    data object Toggle : PanelTarget {
        override val id: String get() = "toggle"
    }

    /** The player's artwork (or its title, without artwork): opens the app that is playing. */
    data object OpenPlayer : PanelTarget {
        override val id: String get() = "media:open"
    }
}

/**
 * A touchable area, in the panel's own box: origin top-left, before the layer's transform.
 *
 * [scrollColumn] is set for everything inside a column that is scrolling, so a vertical drag that
 * starts on a row there scrolls the column instead of unlocking.
 */
data class PanelSlot(val target: PanelTarget, val bounds: RectF, val scrollColumn: Int? = null)

/** One notification column opened as a scrollable list. */
data class PanelScroll(
    val layerId: String,
    val column: Int,
    val offset: Float = 0f,
    /**
     * The app group whose opening turned this column into a list, when that is how it happened
     * (see [Panels.openAppGroup]); closing that group closes the list again. Null when the list was
     * opened with "+ N more", which only "Show less" or a tap elsewhere closes.
     */
    val openedForGroup: String? = null,
)

/**
 * Transient touch state the lock scene feeds back into drawing. Never saved, and empty everywhere
 * but the lock scene — the editor, wallpaper and exports always draw panels at rest.
 */
data class PanelInteraction(
    /** The notification row showing its full text. */
    val expandedId: String? = null,
    /**
     * The app group showing its notifications. Separate from [expandedId] so that tapping a
     * notification inside an open group does not close the group around it.
     */
    val expandedGroupId: String? = null,
    /** The row being dragged sideways, and how far, in panel px. */
    val swipingId: String? = null,
    val swipeOffset: Float = 0f,
    /** 0..1 while the progress bar is being dragged, so the knob follows the finger. */
    val seekFraction: Float? = null,
    /** The notification column opened as a scrollable list, if any. */
    val scroll: PanelScroll? = null,
    /**
     * How far each panel's curtain is closed, by layer id: 0 open, 1 closed, in between while it
     * animates. Absent means open.
     */
    val collapse: Map<String, Float> = emptyMap(),
) {
    fun collapseOf(layerId: String): Float = collapse[layerId]?.coerceIn(0f, 1f) ?: 0f
}

/** Where a touch landed on a panel. */
data class PanelHit(
    val layerId: String,
    val target: PanelTarget,
    /** The slot that was hit, in the panel's box. */
    val slot: RectF,
    /** The touch, in the panel's box. */
    val boxX: Float,
    val boxY: Float,
    /** View px per panel px, for turning a drag in view px into panel px. */
    val viewPxPerBoxPx: Float,
    /** Set when the touch is inside a scrolling column. See [PanelSlot.scrollColumn]. */
    val scrollColumn: Int?,
)

object Panels {

    /**
     * The box a panel (or collage) lays its content out in: its own size, grown by any edge-handle
     * stretch.
     */
    fun boxWidth(layer: Layer): Float = when (layer) {
        is NotificationListLayer -> layer.width * layer.transform.stretchX
        is NowPlayingLayer -> layer.width * layer.transform.stretchX
        is com.shikomisen.layerlock.scene.CollageLayer -> layer.width * layer.transform.stretchX
        else -> 0f
    }

    fun boxHeight(layer: Layer): Float = when (layer) {
        is NotificationListLayer -> layer.height * layer.transform.stretchY
        is NowPlayingLayer -> layer.height * layer.transform.stretchY
        is com.shikomisen.layerlock.scene.CollageLayer -> layer.height * layer.transform.stretchY
        else -> 0f
    }

    /** How far a scrolling notification column can scroll, in panel px; 0 when it all fits. */
    fun maxScroll(layer: Layer, column: Int, widgets: WidgetSnapshot, timeMillis: Long, interaction: PanelInteraction): Float =
        (layer as? NotificationListLayer)
            ?.let { NotificationListPanel.layout(it, widgets, timeMillis, interaction).columns.getOrNull(column)?.maxScroll }
            ?: 0f

    /**
     * [interaction] with app group [groupId] on [layer] opened.
     *
     * A group whose notifications then run past the bottom of their column opens that column as a
     * scrolling list straight away, scrolled so the group's own row is at the top. Without this the
     * group opened, its notifications ran off the bottom, and only a further tap on "+ N more" made
     * them reachable — a step that read as the list being broken. A column already scrolling just
     * shows the group inside the list it has.
     */
    fun openAppGroup(
        layer: Layer,
        groupId: String,
        widgets: WidgetSnapshot,
        timeMillis: Long,
        interaction: PanelInteraction,
    ): PanelInteraction {
        val opened = interaction.copy(expandedGroupId = groupId)
        if (layer !is NotificationListLayer) return opened

        val column = NotificationListPanel.layout(layer, widgets, timeMillis, opened).columns
            .firstOrNull { column -> column.rows.any { it.target.id == groupId } }
            ?: return opened

        val scroll = opened.scroll
        if (scroll != null && scroll.layerId == layer.id && scroll.column == column.index) {
            // Already a list. If an earlier group opened it, this group now owns it, so closing this
            // one closes the list.
            return if (scroll.openedForGroup != null) opened.copy(scroll = scroll.copy(openedForGroup = groupId)) else opened
        }
        if (column.pinned.none { it.target is PanelTarget.More }) return opened // It all fits.

        // As "+ N more" does, a list starts with no single notification expanded — and the group's
        // row is found again without one, since an expanded row above it would move it down.
        val listed = opened.copy(expandedId = null)
        val header = NotificationListPanel.layout(layer, widgets, timeMillis, listed).columns
            .getOrNull(column.index)
            ?.let { laidOut -> laidOut.rows.firstOrNull { it.target.id == groupId }?.let { it.bounds.top - laidOut.viewport.top } }
            ?: 0f
        // The layout clamps the offset to what the list can actually scroll.
        return listed.copy(scroll = PanelScroll(layer.id, column.index, offset = header, openedForGroup = groupId))
    }

    /**
     * [interaction] with the open app group closed — and, if opening that group is what turned its
     * column into a list, the list closed with it, so there is no "Show less" left to tap.
     */
    fun closeAppGroup(interaction: PanelInteraction): PanelInteraction {
        val closing = interaction.expandedGroupId
        val scroll = interaction.scroll?.takeUnless { closing != null && it.openedForGroup == closing }
        return interaction.copy(expandedGroupId = null, scroll = scroll)
    }

    /** Where a drag at [boxX] on a now-playing panel's progress bar puts playback, 0..1. */
    fun seekFraction(layer: Layer, boxX: Float): Float =
        (layer as? NowPlayingLayer)?.let { NowPlayingPanel.seekFraction(it, boxX) } ?: 0f

    /**
     * Touchable slots of one panel, from the same layout its painter draws. While its curtain is
     * closed, or closing, only the toggle is touchable; it is listed last, so it wins over whatever
     * it sits on.
     */
    fun slots(layer: Layer, widgets: WidgetSnapshot, timeMillis: Long, interaction: PanelInteraction): List<PanelSlot> {
        // An empty list draws nothing at all on the lock scene, toggle included.
        if (layer is NotificationListLayer && widgets.notifications.isEmpty()) return emptyList()
        val collapse = interaction.collapseOf(layer.id)
        val toggle = PanelSlot(PanelTarget.Toggle, toggleBounds(layer, collapse))
        if (collapse > 0f) return listOf(toggle)
        val content = when (layer) {
            is NotificationListLayer -> NotificationListPanel.layout(layer, widgets, timeMillis, interaction).slots
            is NowPlayingLayer -> NowPlayingPanel.layout(layer, widgets.media).slots
            else -> emptyList()
        }
        return content + toggle
    }

    // -- The hide / show toggle -------------------------------------------------------------------

    /** Room a panel leaves free in its bottom-right corner for the toggle. */
    internal fun toggleSize(layer: Layer): Float = (layer.textStyle?.fontSize ?: 32f) * 1.3f

    internal fun toggleMargin(layer: Layer): Float = (layer.textStyle?.fontSize ?: 32f) * 0.25f

    /**
     * Where the toggle sits for a curtain [collapse]d this far: in the bottom-right corner while
     * open, riding the curtain's edge as it closes, and resting at the bottom-left once closed.
     */
    internal fun toggleBounds(layer: Layer, collapse: Float): RectF {
        val size = toggleSize(layer)
        val margin = toggleMargin(layer)
        val curtainEdge = boxWidth(layer) * (1f - collapse)
        val right = maxOf(size + margin, curtainEdge - margin)
        val bottom = boxHeight(layer) - margin
        return RectF(right - size, bottom - size, right, bottom)
    }

    /**
     * Applies a panel's curtain: everything drawn inside [content] is clipped to the part still
     * open, then the toggle is drawn on top, unclipped. [closedLabel] is what the toggle shows
     * once closed — a count, a note — so a hidden panel still says what is behind it.
     */
    internal fun drawWithCurtain(
        canvas: Canvas,
        layer: Layer,
        collapse: Float,
        closedLabel: String,
        style: TextStyleSpec,
        opacity: Float,
        content: () -> Unit,
    ) {
        if (collapse < 1f) {
            val save = canvas.save()
            canvas.clipRect(0f, 0f, boxWidth(layer) * (1f - collapse), boxHeight(layer))
            content()
            canvas.restoreToCount(save)
        }

        val bounds = toggleBounds(layer, collapse)
        val primary = ColorSpec.parse(style.color)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorSpec.withAlpha(primary, 0.22f * opacity) }
        canvas.drawOval(bounds, fill)

        if (collapse >= 0.5f) {
            val label = textPaint(style, bounds.height() * 0.42f, 700, primary, opacity).apply {
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(
                ellipsize(closedLabel, label, bounds.width() * 0.9f),
                bounds.centerX(),
                baseline(bounds.top, bounds.height(), label),
                label,
            )
        } else {
            // A chevron pointing the way the curtain will close.
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.style = Paint.Style.STROKE
                strokeWidth = bounds.width() * 0.09f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = ColorSpec.withAlpha(primary, opacity)
            }
            val arm = bounds.width() * 0.17f
            canvas.drawPath(
                Path().apply {
                    moveTo(bounds.centerX() + arm * 0.5f, bounds.centerY() - arm)
                    lineTo(bounds.centerX() - arm * 0.5f, bounds.centerY())
                    lineTo(bounds.centerX() + arm * 0.5f, bounds.centerY() + arm)
                },
                stroke,
            )
        }
    }

    /**
     * The topmost panel slot under a view-space point, or null.
     *
     * The point is mapped exactly as the renderer maps the panel: scene mapping, then the layer's
     * translation, rotation and *uniform* scale (panels absorb stretch into their box instead).
     */
    fun hitTest(
        scene: Scene,
        viewWidth: Float,
        viewHeight: Float,
        viewX: Float,
        viewY: Float,
        widgets: WidgetSnapshot,
        timeMillis: Long,
        interaction: PanelInteraction,
    ): PanelHit? {
        val mapping = SceneMapping.of(scene, viewWidth, viewHeight)
        val sceneX = mapping.viewToSceneX(viewX)
        val sceneY = mapping.viewToSceneY(viewY)

        scene.drawOrder.asReversed()
            .filter { it.visible && it.isPanel }
            .forEach { layer ->
                val transform = layer.transform
                val scale = transform.scale.takeIf { it > 0f } ?: return@forEach
                val radians = Math.toRadians(-transform.rotation.toDouble())
                val dx = sceneX - transform.x
                val dy = sceneY - transform.y
                val boxX = ((dx * cos(radians) - dy * sin(radians)) / scale).toFloat() + boxWidth(layer) / 2f
                val boxY = ((dx * sin(radians) + dy * cos(radians)) / scale).toFloat() + boxHeight(layer) / 2f
                if (boxX < 0f || boxY < 0f || boxX > boxWidth(layer) || boxY > boxHeight(layer)) return@forEach

                val slot = slots(layer, widgets, timeMillis, interaction)
                    .lastOrNull { it.bounds.contains(boxX, boxY) }
                    ?: return@forEach
                return PanelHit(
                    layerId = layer.id,
                    target = slot.target,
                    slot = slot.bounds,
                    boxX = boxX,
                    boxY = boxY,
                    viewPxPerBoxPx = mapping.scale * scale,
                    scrollColumn = slot.scrollColumn,
                )
            }
        return null
    }

    // -- Shared drawing helpers -----------------------------------------------------------------

    internal fun textPaint(style: TextStyleSpec, size: Float, weight: Int, color: Int, opacity: Float): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = FontCatalog.resolve(style.fontFamily, weight, style.italic)
            textSize = size
            letterSpacing = style.letterSpacing
            this.color = ColorSpec.withAlpha(color, opacity)
            if (style.shadow) {
                setShadowLayer(
                    style.shadowRadius.coerceAtLeast(0.01f),
                    style.shadowDx,
                    style.shadowDy,
                    ColorSpec.withAlpha(ColorSpec.parse(style.shadowColor), opacity),
                )
            }
        }

    internal fun ellipsize(text: String, paint: TextPaint, width: Float): String =
        if (width <= 0f) "" else TextUtils.ellipsize(text, paint, width, TextUtils.TruncateAt.END).toString()

    /** Baseline that vertically centres [paint]'s text in a line box starting at [top]. */
    internal fun baseline(top: Float, lineHeight: Float, paint: Paint): Float {
        val metrics = paint.fontMetrics
        return top + (lineHeight - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
    }
}
