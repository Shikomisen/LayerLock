package com.shikomisen.layerlock.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.shikomisen.layerlock.scene.ColorSpec
import com.shikomisen.layerlock.scene.NotificationListLayer
import com.shikomisen.layerlock.scene.TextStyleSpec
import kotlin.math.abs

/**
 * Layout and drawing for [NotificationListLayer].
 *
 * Two columns — priority on the left, everything else on the right — each listing, in order:
 * - notifications from the last [NotificationListLayer.recentMinutes], one row each, newest first;
 * - then everything older collapsed into one row per app, apps ordered by their newest notification.
 *   An app with a single older notification just shows that notification.
 *
 * Whatever does not fit is summarised as "+ N more", which the lock scene can open into a scrollable
 * list ([PanelScroll]) ending in "Show less". [layout] is the single source of where everything is,
 * used both by [draw] and, through [Panels.slots], by the lock scene's touch handling.
 *
 * Private content is drawn only per [LockNotification.revealed]: until the user unlocks, rows Android
 * would redact show the app's public version or "Contents hidden".
 */
internal object NotificationListPanel {

    class Row(
        val target: PanelTarget,
        val bounds: RectF,
        val icon: Bitmap?,
        val appName: String,
        val count: Int,
        val time: String,
        val title: String?,
        val body: String?,
        /** Set when the row is expanded to its full text. */
        val bodyLayout: StaticLayout?,
        val indented: Boolean,
    )

    /** A line of text; with a [target] it is a tappable pill ("+ 12 more", "Show less"). */
    class Label(val text: String, val bounds: RectF, val target: PanelTarget? = null)

    class Column(
        val index: Int,
        /** The area rows are drawn and clipped to. */
        val viewport: RectF,
        val rows: List<Row>,
        val labels: List<Label>,
        val scrolling: Boolean,
        val scrollOffset: Float,
        val maxScroll: Float,
        /**
         * Pills fixed to the bottom of the column, outside [viewport]: "+ N more", and in its place
         * "Show less" while the column is a list. Never scrolled or clipped with the rows, so the way
         * out of a list is always where the way in was.
         */
        val pinned: List<Label> = emptyList(),
    ) {
        val slots: List<PanelSlot>
            get() = buildList {
                val scrollColumn = index.takeIf { scrolling }
                // First, so that rows and labels on top of it win the hit test.
                if (scrolling) add(PanelSlot(PanelTarget.ScrollArea(index), viewport, scrollColumn))
                // Only what is visible is touchable: a half-scrolled row must not catch touches
                // above the column, where it is clipped away.
                rows.forEach { row -> visible(row.bounds)?.let { add(PanelSlot(row.target, it, scrollColumn)) } }
                labels.forEach { label ->
                    val target = label.target ?: return@forEach
                    visible(label.bounds)?.let { add(PanelSlot(target, it, scrollColumn)) }
                }
                // Last, so a pill wins over a row scrolled up behind it.
                pinned.forEach { label -> label.target?.let { add(PanelSlot(it, RectF(label.bounds), scrollColumn)) } }
            }

        private fun visible(bounds: RectF): RectF? = RectF(bounds).takeIf { it.intersect(viewport) }
    }

    class Result(val headings: List<Label>, val columns: List<Column>, val metrics: Metrics) {
        val slots: List<PanelSlot> get() = columns.flatMap { it.slots }
        val isEmpty: Boolean get() = columns.all { it.rows.isEmpty() && it.labels.isEmpty() && it.pinned.isEmpty() }
    }

    /** Every dimension derives from the layer's font size, so the size slider scales the whole list. */
    class Metrics(size: Float) {
        val pad = size * 0.5f
        val gap = size * 0.3f
        val columnGap = size * 0.5f
        val smallSize = size * 0.78f
        val smallLine = smallSize * 1.3f
        val pill = smallLine * 1.5f
        val titleSize = size
        val titleLine = size * 1.3f
        val bodySize = size * 0.9f
        val bodyLine = bodySize * 1.3f
        val iconSize = size * 1.15f
        val iconGap = size * 0.45f
        val corner = size * 0.6f
        val indent = size * 0.8f
        val scrollbar = size * 0.12f
        val expandedMaxLines = 8
    }

    /**
     * @param showEmptyHeadings label a column even when it has nothing in it — for the editor, where
     *   the headings show what goes where; on the lock scene an empty column is simply blank.
     */
    fun layout(
        layer: NotificationListLayer,
        widgets: WidgetSnapshot,
        timeMillis: Long,
        interaction: PanelInteraction,
        showEmptyHeadings: Boolean = false,
    ): Result {
        val metrics = Metrics(layer.style.fontSize)
        val boxWidth = Panels.boxWidth(layer)
        val boxHeight = Panels.boxHeight(layer)
        val columnWidth = ((boxWidth - metrics.columnGap) / 2f).coerceAtLeast(1f)
        val (priority, other) = widgets.notifications.partition { it.isPriority }
        val bodyPaint = Panels.textPaint(layer.style, metrics.bodySize, 400, ColorSpec.parse(layer.style.color), 1f)

        // The bottom strip belongs to the hide / show toggle, so it never sits on "+ N more".
        val contentBottom = boxHeight - Panels.toggleSize(layer) - Panels.toggleMargin(layer) * 2
        val headings = mutableListOf<Label>()
        val columns = listOf(
            Triple("Priority", priority, 0f),
            Triple("Notifications", other, columnWidth + metrics.columnGap),
        ).mapIndexed { index, (heading, items, left) ->
            if (items.isNotEmpty() || showEmptyHeadings) {
                headings += Label(heading, RectF(left, 0f, left + columnWidth, metrics.smallLine))
            }
            layoutColumn(
                index = index,
                layer = layer,
                items = items,
                viewport = RectF(left, metrics.smallLine + metrics.gap, left + columnWidth, contentBottom),
                widgets = widgets,
                timeMillis = timeMillis,
                interaction = interaction,
                metrics = metrics,
                bodyPaint = bodyPaint,
            )
        }
        return Result(headings, columns, metrics)
    }

    private sealed interface Entry {
        val count: Int

        class Single(val notification: LockNotification, val indented: Boolean = false) : Entry {
            override val count: Int get() = 1
        }

        class Group(val notifications: List<LockNotification>) : Entry {
            override val count: Int get() = notifications.size
        }
    }

    private fun entries(
        layer: NotificationListLayer,
        items: List<LockNotification>,
        timeMillis: Long,
        expandedGroupId: String?,
    ): List<Entry> {
        val cutoff = timeMillis - layer.recentMinutes.coerceAtLeast(0) * 60_000L
        val (recent, older) = items.partition { it.postedAt >= cutoff }

        val entries = recent.sortedByDescending { it.postedAt }.mapTo(mutableListOf<Entry>()) { Entry.Single(it) }
        older.groupBy { it.packageName }
            .values
            .map { group -> group.sortedByDescending { it.postedAt } }
            .sortedByDescending { it.first().postedAt }
            .forEach { group ->
                if (group.size == 1) {
                    entries += Entry.Single(group.single())
                } else {
                    entries += Entry.Group(group)
                    // An expanded group lists its notifications underneath it.
                    if (expandedGroupId == groupTarget(group).id) {
                        group.forEach { entries += Entry.Single(it, indented = true) }
                    }
                }
            }
        return entries
    }

    private fun layoutColumn(
        index: Int,
        layer: NotificationListLayer,
        items: List<LockNotification>,
        viewport: RectF,
        widgets: WidgetSnapshot,
        timeMillis: Long,
        interaction: PanelInteraction,
        metrics: Metrics,
        bodyPaint: TextPaint,
    ): Column {
        val entries = entries(layer, items, timeMillis, interaction.expandedGroupId)
        val scroll = interaction.scroll?.takeIf { it.layerId == layer.id && it.column == index }
        val rows = mutableListOf<Row>()
        val labels = mutableListOf<Label>()

        if (scroll != null) {
            // Everything, scrolled and clipped above a "Show less" pinned to the bottom.
            var y = viewport.top
            entries.forEach { entry ->
                val row = buildRow(entry, viewport.left, y, viewport.width(), widgets, timeMillis, interaction, metrics, bodyPaint)
                rows += row
                y = row.bounds.bottom + metrics.gap
            }
            // Everything fits after all — the group that needed the room was closed, notifications
            // were cleared — so there is nothing to scroll, and a "Show less" would only be one more
            // thing to tap. Lay the column out as usual instead.
            val allFit = rows.isEmpty() || rows.last().bounds.bottom <= viewport.bottom
            if (!allFit) {
                // "Show less" takes the exact place "+ N more" had, and the list scrolls in the space
                // above it. At the end of the list, as it used to be, it stayed out of sight until the
                // very bottom, so getting out of a long list meant scrolling through all of it.
                val pill = bottomPill(viewport, metrics)
                val list = RectF(viewport.left, viewport.top, viewport.right, pill.top - metrics.gap)
                val maxScroll = (rows.last().bounds.bottom - list.bottom).coerceAtLeast(0f)
                val offset = scroll.offset.coerceIn(0f, maxScroll)
                rows.forEach { it.bounds.offset(0f, -offset) }
                return Column(
                    index, list, rows, labels,
                    scrolling = true,
                    scrollOffset = offset,
                    maxScroll = maxScroll,
                    pinned = listOf(Label("Show less", pill, PanelTarget.Less(index))),
                )
            }
            rows.clear()
        }

        var y = viewport.top
        // How many notifications each laid-out row puts on screen, so "+ N more" counts exactly
        // what isn't. An expanded group's own row counts none: its notifications are listed as rows
        // of their own underneath it, and whichever of those don't fit are hidden. (Counting the whole
        // group at its row hid the pill, and with it the only way to scroll, when one big expanded
        // group filled a column: e.g. 20 relayed iPhone notifications, all from NotiBridge.)
        val onScreen = mutableListOf<Int>()
        for (entry in entries) {
            val row = buildRow(entry, viewport.left, y, viewport.width(), widgets, timeMillis, interaction, metrics, bodyPaint)
            if (row.bounds.bottom > viewport.bottom) break
            rows += row
            onScreen += shownBy(entry, interaction.expandedGroupId)
            y = row.bounds.bottom + metrics.gap
        }

        var hidden = items.size - onScreen.sum()
        val pinned = mutableListOf<Label>()
        if (hidden > 0) {
            // "+ N more" sits at the very bottom of the column, where "Show less" will be once it is
            // tapped, dropping rows from the bottom if they are in its way.
            val pill = bottomPill(viewport, metrics)
            while (rows.isNotEmpty() && rows.last().bounds.bottom + metrics.gap > pill.top) {
                rows.removeAt(rows.lastIndex)
                hidden += onScreen.removeAt(onScreen.lastIndex)
            }
            if (pill.top >= viewport.top) pinned += Label("+ $hidden more", pill, PanelTarget.More(index))
        }
        return Column(index, viewport, rows, labels, scrolling = false, scrollOffset = 0f, maxScroll = 0f, pinned = pinned)
    }

    /** The bottom of a column, where "+ N more" and "Show less" both live. */
    private fun bottomPill(viewport: RectF, metrics: Metrics): RectF =
        RectF(viewport.left, viewport.bottom - metrics.pill, viewport.right, viewport.bottom)

    private fun buildRow(
        entry: Entry,
        left: Float,
        top: Float,
        width: Float,
        widgets: WidgetSnapshot,
        timeMillis: Long,
        interaction: PanelInteraction,
        metrics: Metrics,
        bodyPaint: TextPaint,
    ): Row {
        val indented = entry is Entry.Single && entry.indented
        val rowLeft = if (indented) left + metrics.indent else left
        val rowWidth = if (indented) width - metrics.indent else width
        val textWidth = (rowWidth - metrics.pad * 2 - metrics.iconSize - metrics.iconGap).coerceAtLeast(1f)

        return when (entry) {
            is Entry.Single -> {
                val notification = entry.notification
                val target = PanelTarget.Notification(notification.key, notification.isClearable, nested = indented)
                // A notification inside an open group opens on a tap rather than expanding.
                val expanded = !indented && interaction.expandedId == target.id
                val revealed = notification.revealed(widgets.deviceUnlocked)
                val title = (if (revealed) notification.title else notification.publicTitle)
                    ?.takeIf { it.isNotBlank() }
                    ?: if (revealed) null else "Contents hidden"
                val body = when {
                    !revealed -> notification.publicText
                    expanded -> notification.expandedText ?: notification.text
                    else -> notification.text
                }?.takeIf { it.isNotBlank() }
                val bodyLayout = if (expanded && body != null) {
                    StaticLayout.Builder.obtain(body, 0, body.length, bodyPaint, textWidth.toInt())
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(metrics.expandedMaxLines)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .build()
                } else {
                    null
                }
                val contentHeight = metrics.smallLine +
                    (if (title != null) metrics.titleLine else 0f) +
                    (bodyLayout?.height?.toFloat() ?: if (body != null) metrics.bodyLine else 0f)
                Row(
                    target = target,
                    bounds = RectF(rowLeft, top, rowLeft + rowWidth, top + rowHeight(contentHeight, metrics)),
                    icon = notification.icon,
                    appName = notification.appName,
                    count = 1,
                    time = relativeTime(notification.postedAt, timeMillis),
                    title = title,
                    body = body,
                    bodyLayout = bodyLayout,
                    indented = indented,
                )
            }

            is Entry.Group -> {
                val newest = entry.notifications.first()
                val readable = entry.notifications.firstOrNull {
                    it.revealed(widgets.deviceUnlocked) && !it.title.isNullOrBlank()
                }
                Row(
                    target = groupTarget(entry.notifications),
                    bounds = RectF(
                        rowLeft,
                        top,
                        rowLeft + rowWidth,
                        top + rowHeight(metrics.smallLine + metrics.titleLine, metrics),
                    ),
                    icon = newest.icon,
                    appName = newest.appName,
                    count = entry.count,
                    time = relativeTime(newest.postedAt, timeMillis),
                    title = readable?.title ?: "${entry.count} notifications",
                    body = null,
                    bodyLayout = null,
                    indented = false,
                )
            }
        }
    }

    /** Notifications a row for [entry] shows: a collapsed group all of its own, an expanded one none. */
    private fun shownBy(entry: Entry, expandedGroupId: String?): Int = when (entry) {
        is Entry.Single -> 1
        is Entry.Group -> if (groupTarget(entry.notifications).id == expandedGroupId) 0 else entry.count
    }

    private fun rowHeight(contentHeight: Float, metrics: Metrics): Float =
        metrics.pad * 2 + maxOf(contentHeight, metrics.iconSize)

    private fun groupTarget(group: List<LockNotification>) = PanelTarget.AppGroup(
        packageName = group.first().packageName,
        keys = group.map { it.key },
        clearableKeys = group.filter { it.isClearable }.map { it.key },
    )

    /** "now", "5m", "3h", "2d" — the same coarse form the system shade uses. */
    fun relativeTime(postedAt: Long, now: Long): String {
        val minutes = (now - postedAt).coerceAtLeast(0L) / 60_000L
        return when {
            minutes < 1 -> "now"
            minutes < 60 -> "${minutes}m"
            minutes < 24 * 60 -> "${minutes / 60}h"
            else -> "${minutes / (24 * 60)}d"
        }
    }

    // -- Drawing -------------------------------------------------------------------------------

    /** Draws into a canvas already translated so the panel's box starts at the origin. */
    fun draw(
        canvas: Canvas,
        layer: NotificationListLayer,
        widgets: WidgetSnapshot,
        timeMillis: Long,
        interaction: PanelInteraction,
        inEditor: Boolean,
    ) {
        val result = layout(layer, widgets, timeMillis, interaction, showEmptyHeadings = inEditor)
        val metrics = result.metrics
        val style = layer.style
        val opacity = layer.opacity
        val primary = ColorSpec.parse(style.color)
        val secondary = ColorSpec.withAlpha(primary, 0.7f)
        val card = ColorSpec.parse(layer.cardColor)

        if (result.isEmpty) {
            // Nothing to show: invisible on the lock scene, but the editor needs something to place.
            if (inEditor) drawEmpty(canvas, layer, metrics, card, secondary, opacity)
            return
        }

        val count = widgets.notifications.size
        Panels.drawWithCurtain(
            canvas = canvas,
            layer = layer,
            collapse = interaction.collapseOf(layer.id),
            closedLabel = if (count > 99) "99+" else count.toString(),
            style = style,
            opacity = opacity,
        ) {
            drawContent(canvas, result, interaction, style, opacity, primary, secondary, card)
        }
    }

    private fun drawContent(
        canvas: Canvas,
        result: Result,
        interaction: PanelInteraction,
        style: TextStyleSpec,
        opacity: Float,
        primary: Int,
        secondary: Int,
        card: Int,
    ) {
        val metrics = result.metrics
        val smallPaint = Panels.textPaint(style, metrics.smallSize, 500, secondary, opacity)
        result.headings.forEach { heading ->
            canvas.drawText(
                Panels.ellipsize(heading.text, smallPaint, heading.bounds.width()),
                heading.bounds.left,
                Panels.baseline(heading.bounds.top, metrics.smallLine, smallPaint),
                smallPaint,
            )
        }

        val paints = RowPaints(
            card = Paint(Paint.ANTI_ALIAS_FLAG),
            bitmap = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
            small = smallPaint,
            time = Panels.textPaint(style, metrics.smallSize, 400, secondary, opacity).apply {
                textAlign = Paint.Align.RIGHT
            },
            title = Panels.textPaint(style, metrics.titleSize, 600, primary, opacity),
            body = Panels.textPaint(style, metrics.bodySize, 400, secondary, opacity),
            pill = Panels.textPaint(style, metrics.smallSize, 600, primary, opacity).apply {
                textAlign = Paint.Align.CENTER
            },
        )

        result.columns.forEach { column ->
            val save = canvas.save()
            if (column.scrolling) canvas.clipRect(column.viewport)
            column.rows.forEach { row ->
                drawRow(canvas, row, interaction, metrics, paints, card, primary, secondary, opacity)
            }
            column.labels.forEach { drawPill(canvas, it, paints, card, opacity) }
            canvas.restoreToCount(save)
            // Outside the column's clip: a pinned pill never scrolls away with the rows.
            column.pinned.forEach { drawPill(canvas, it, paints, card, opacity) }

            if (column.scrolling && column.maxScroll > 0f) drawScrollbar(canvas, column, metrics, secondary, opacity)
        }
    }

    private fun drawPill(canvas: Canvas, label: Label, paints: RowPaints, card: Int, opacity: Float) {
        paints.card.color = ColorSpec.withAlpha(card, opacity)
        canvas.drawRoundRect(label.bounds, label.bounds.height() / 2f, label.bounds.height() / 2f, paints.card)
        canvas.drawText(
            label.text,
            label.bounds.centerX(),
            Panels.baseline(label.bounds.top, label.bounds.height(), paints.pill),
            paints.pill,
        )
    }

    private class RowPaints(
        val card: Paint,
        val bitmap: Paint,
        val small: TextPaint,
        val time: TextPaint,
        val title: TextPaint,
        val body: TextPaint,
        val pill: TextPaint,
    )

    private fun drawRow(
        canvas: Canvas,
        row: Row,
        interaction: PanelInteraction,
        metrics: Metrics,
        paints: RowPaints,
        card: Int,
        primary: Int,
        secondary: Int,
        opacity: Float,
    ) {
        val swiping = interaction.swipingId == row.target.id
        val offset = if (swiping) interaction.swipeOffset else 0f
        val fade = if (swiping) (1f - abs(offset) / row.bounds.width()).coerceIn(0f, 1f) else 1f
        val rowOpacity = opacity * fade

        val save = canvas.save()
        canvas.translate(offset, 0f)

        paints.card.color = ColorSpec.withAlpha(card, rowOpacity)
        canvas.drawRoundRect(row.bounds, metrics.corner, metrics.corner, paints.card)

        val iconLeft = row.bounds.left + metrics.pad
        val iconTop = row.bounds.top + metrics.pad
        val iconRect = RectF(iconLeft, iconTop, iconLeft + metrics.iconSize, iconTop + metrics.iconSize)
        if (row.icon != null) {
            paints.bitmap.alpha = (rowOpacity * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(row.icon, null, iconRect, paints.bitmap)
        } else {
            paints.card.color = ColorSpec.withAlpha(secondary, rowOpacity * 0.5f)
            canvas.drawOval(iconRect, paints.card)
        }

        val textLeft = iconRect.right + metrics.iconGap
        val textRight = row.bounds.right - metrics.pad
        val textWidth = textRight - textLeft
        var lineTop = row.bounds.top + metrics.pad

        val secondaryAlpha = (rowOpacity * Color.alpha(secondary)).toInt().coerceIn(0, 255)
        paints.small.alpha = secondaryAlpha
        paints.time.alpha = secondaryAlpha
        paints.body.alpha = secondaryAlpha
        paints.title.alpha = (rowOpacity * Color.alpha(primary)).toInt().coerceIn(0, 255)

        val timeWidth = paints.time.measureText(row.time) + metrics.gap
        val header = if (row.count > 1) "${row.appName} · ${row.count}" else row.appName
        canvas.drawText(
            Panels.ellipsize(header, paints.small, textWidth - timeWidth),
            textLeft,
            Panels.baseline(lineTop, metrics.smallLine, paints.small),
            paints.small,
        )
        canvas.drawText(row.time, textRight, Panels.baseline(lineTop, metrics.smallLine, paints.time), paints.time)
        lineTop += metrics.smallLine

        row.title?.let { title ->
            canvas.drawText(
                Panels.ellipsize(title, paints.title, textWidth),
                textLeft,
                Panels.baseline(lineTop, metrics.titleLine, paints.title),
                paints.title,
            )
            lineTop += metrics.titleLine
        }

        if (row.bodyLayout != null) {
            val bodySave = canvas.save()
            canvas.translate(textLeft, lineTop)
            row.bodyLayout.paint.color = paints.body.color
            row.bodyLayout.draw(canvas)
            canvas.restoreToCount(bodySave)
        } else if (row.body != null) {
            canvas.drawText(
                Panels.ellipsize(row.body.replace('\n', ' '), paints.body, textWidth),
                textLeft,
                Panels.baseline(lineTop, metrics.bodyLine, paints.body),
                paints.body,
            )
        }

        canvas.restoreToCount(save)
    }

    /** A thin thumb down the column's right edge, so a scrolling column reads as one. */
    private fun drawScrollbar(canvas: Canvas, column: Column, metrics: Metrics, secondary: Int, opacity: Float) {
        val viewport = column.viewport
        val content = viewport.height() + column.maxScroll
        val thumbHeight = (viewport.height() * viewport.height() / content).coerceAtLeast(metrics.pill)
        val thumbTop = viewport.top + (viewport.height() - thumbHeight) * (column.scrollOffset / column.maxScroll)
        val right = viewport.right + metrics.columnGap / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorSpec.withAlpha(secondary, opacity * 0.6f) }
        canvas.drawRoundRect(
            RectF(right - metrics.scrollbar / 2f, thumbTop, right + metrics.scrollbar / 2f, thumbTop + thumbHeight),
            metrics.scrollbar,
            metrics.scrollbar,
            paint,
        )
    }

    private fun drawEmpty(
        canvas: Canvas,
        layer: NotificationListLayer,
        metrics: Metrics,
        card: Int,
        secondary: Int,
        opacity: Float,
    ) {
        val bounds = RectF(0f, 0f, Panels.boxWidth(layer), Panels.boxHeight(layer))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorSpec.withAlpha(card, opacity) }
        canvas.drawRoundRect(bounds, metrics.corner, metrics.corner, paint)
        val text = Panels.textPaint(layer.style, metrics.titleSize, 500, secondary, opacity).apply {
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(
            "Notifications appear here",
            bounds.centerX(),
            Panels.baseline(bounds.centerY() - metrics.titleLine / 2f, metrics.titleLine, text),
            text,
        )
    }
}
