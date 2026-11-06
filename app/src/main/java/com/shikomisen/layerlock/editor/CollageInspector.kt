package com.shikomisen.layerlock.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.shikomisen.layerlock.canvas.collage.CollageTimeline
import com.shikomisen.layerlock.scene.CollageChangeMode
import com.shikomisen.layerlock.scene.CollageItem
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageLayout
import com.shikomisen.layerlock.scene.CollageLayouts
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.CollageOrder
import com.shikomisen.layerlock.scene.CollageTransition
import com.shikomisen.layerlock.scene.SceneOps
import com.shikomisen.layerlock.scene.TransitionFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * What the collage inspector asks of the editor. One object rather than five more parameters on
 * [InspectorPanel], which only passes them through.
 */
class CollageActions(
    /** Chips, toggles, swatches and buttons: one undo step per call. */
    val update: ((CollageLayer) -> CollageLayer) -> Unit,
    /**
     * Slider drags. Takes no undo step of its own: the slider calls `onGestureStart` as the drag
     * begins, which takes it, so the whole drag undoes in one go.
     */
    val slide: ((CollageLayer) -> CollageLayer) -> Unit,
    /** Opens the photo picker and appends whatever comes back. */
    val addPhotos: () -> Unit,
    val removeItem: (index: Int) -> Unit,
    val moveItem: (from: Int, to: Int) -> Unit,
)

/**
 * Gap colours: see-through first, which lets the scene's own background show between the photos.
 * The same style as the panels' card swatches.
 */
private val GAP_SWATCHES = listOf(
    "#00000000", "#FF000000", "#FFFFFFFF", "#FF1C1C1E",
    "#FFEDEDED", "#FFF3E9DC", "#66000000", "#66FFFFFF",
)

// Slider ranges. Narrower than what the scene allows (SceneOps.MAX_COLLAGE_* and friends), which is
// the point: a slider spanning ten minutes of hold time could not pick out two seconds from three.
// Values already outside a range, from a preset say, are kept until the slider is moved.
private val HOLD_RANGE = maxOf(1f, SceneOps.MIN_COLLAGE_HOLD_SECONDS)..minOf(30f, SceneOps.MAX_COLLAGE_HOLD_SECONDS)
private val TRANSITION_RANGE = 0.2f..minOf(3f, SceneOps.MAX_COLLAGE_TRANSITION_MILLIS / 1000f)
private val GAP_RANGE = 0f..minOf(60f, SceneOps.MAX_COLLAGE_GAP)
private val CORNER_RANGE = 0f..minOf(120f, SceneOps.MAX_COLLAGE_CORNER)
private val DIM_RANGE = 0f..0.8f

private val THUMBNAIL_SIZE = 72.dp
private val PREVIEW_HEIGHT = 84.dp
private val PREVIEW_MIN_WIDTH = 36.dp
private val PREVIEW_MAX_WIDTH = 132.dp
private val PREVIEW_LABEL_WIDTH = 72.dp
private val PREVIEW_GAP = 2.5.dp
private val PREVIEW_CORNER = 2.dp

/**
 * A collage's own controls, below the position, size and opacity ones every layer has.
 *
 * In the order people tend to work in: choose the photos, then a layout, then tune how it moves and
 * how it looks.
 */
@Composable
fun CollageInspector(
    layer: CollageLayer,
    isPro: Boolean,
    actions: CollageActions,
    onGestureStart: () -> Unit,
) {
    // Keyed so a different collage starts its thumbnail and layout rows scrolled to its own state
    // rather than inheriting the last one's scroll positions.
    key(layer.id) {
        val layout = CollageLayouts.get(layer.layout)
        PhotosSection(layer, layout, isPro, actions)
        LayoutSection(layer, layout, actions)
        TimingSection(layer, layout, actions, onGestureStart)
        TransitionsSection(layer, actions)
        LookSection(layer, actions, onGestureStart)
    }
}

// -- Photos -----------------------------------------------------------------------------------

@Composable
private fun PhotosSection(
    layer: CollageLayer,
    layout: CollageLayout,
    isPro: Boolean,
    actions: CollageActions,
) {
    Section("Photos") {
        Text(
            itemsSummary(layer.items, layout),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (layer.items.isNotEmpty()) {
            // Lazy: a collage can hold hundreds of photos, and only the few on screen need decoding.
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(layer.items) { index, item ->
                    ItemThumbnail(
                        item = item,
                        position = index + 1,
                        canMoveEarlier = index > 0,
                        canMoveLater = index < layer.items.lastIndex,
                        onMoveEarlier = { actions.moveItem(index, index - 1) },
                        onMoveLater = { actions.moveItem(index, index + 1) },
                        onRemove = { actions.removeItem(index) },
                    )
                }
            }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AssistChip(
                onClick = actions.addPhotos,
                label = { Text(if (isPro) "Add photos or videos" else "Add photos") },
                leadingIcon = {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize))
                },
            )
            // A new seed deals the photos into a new order and re-rolls which transition plays when.
            AssistChip(
                onClick = { actions.update { it.copy(seed = it.seed + 1) } },
                label = { Text("Reshuffle") },
                leadingIcon = {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize))
                },
            )
        }

        Text("Order", style = MaterialTheme.typography.labelMedium)
        ChipRow(
            options = CollageOrder.entries.map { it to it.label },
            selected = layer.order,
            onSelect = { order -> actions.update { it.copy(order = order) } },
        )
    }
}

/**
 * The count, and whether it is enough. Fewer photos than slots means the same photo on screen twice
 * at once, which reads as a mistake unless the user knows why.
 */
private fun itemsSummary(items: List<CollageItem>, layout: CollageLayout): String {
    val slots = layout.slotCount
    if (items.isEmpty()) return "No photos yet. Add some to fill the ${countOf(slots, "slot")}."

    val videos = items.count { it.kind == CollageMediaKind.VIDEO }
    val photos = items.size - videos
    val counts = listOfNotNull(
        photos.takeIf { it > 0 }?.let { countOf(it, "photo") },
        videos.takeIf { it > 0 }?.let { countOf(it, "video") },
    ).joinToString(" and ")

    return if (items.size < slots) {
        "$counts for ${countOf(slots, "slot")}, so some will show twice. Add more for variety."
    } else {
        "$counts, $slots on screen at a time."
    }
}

/**
 * One item: its picture, a badge if it is a video, remove in the corner and move-earlier/later
 * arrows either side of its position underneath. The position is what "In order" plays it at.
 */
@Composable
private fun ItemThumbnail(
    item: CollageItem,
    position: Int,
    canMoveEarlier: Boolean,
    canMoveLater: Boolean,
    onMoveEarlier: () -> Unit,
    onMoveLater: () -> Unit,
    onRemove: () -> Unit,
) {
    val isVideo = item.kind == CollageMediaKind.VIDEO
    val name = if (isVideo) "video $position" else "photo $position"

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(THUMBNAIL_SIZE)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            if (isVideo) {
                VideoThumbnail(item.uri, contentDescription = name.replaceFirstChar { it.uppercase() })
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.6f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            } else {
                AsyncImage(
                    model = item.uri,
                    contentDescription = name.replaceFirstChar { it.uppercase() },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // A finger-sized target around a small visible dot, so it stays out of the picture's way.
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.6f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Remove $name",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            SmallIconAction(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                description = "Move $name earlier",
                enabled = canMoveEarlier,
                onClick = onMoveEarlier,
            )
            Text(
                position.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SmallIconAction(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                description = "Move $name later",
                enabled = canMoveLater,
                onClick = onMoveLater,
            )
        }
    }
}

/** A compact icon button: a standard `IconButton` is 48dp, and two of them would double a thumbnail's width. */
@Composable
private fun SmallIconAction(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = if (enabled) tint else tint.copy(alpha = 0.38f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun VideoThumbnail(uri: String, contentDescription: String) {
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { THUMBNAIL_SIZE.roundToPx() }
    val frame by produceState<ImageBitmap?>(VideoPosters.cached(uri), uri, sizePx) {
        if (value == null) value = VideoPosters.load(context, uri, sizePx)
    }
    frame?.let {
        Image(
            bitmap = it,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Small poster frames for video items.
 *
 * Coil cannot decode video without its video module, which the app does not ship, and a thumbnail
 * only needs one frame, so this asks the platform directly. Cached because the thumbnail row drops
 * and recreates items as they scroll past, and pulling a frame means opening the file each time.
 */
private object VideoPosters {
    private val cache = LruCache<String, ImageBitmap>(32)

    fun cached(uri: String): ImageBitmap? = cache.get(uri)

    suspend fun load(context: Context, uri: String, sizePx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, Uri.parse(uri))
            // Twice the thumbnail on each side, fitted: the short side then still covers the square
            // the frame is cropped to, whatever the video's shape.
            val bound = sizePx * 2
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, bound, bound)
            } else {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.fittedInto(bound)
            }
            frame?.asImageBitmap()?.also { cache.put(uri, it) }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun Bitmap.fittedInto(bound: Int): Bitmap {
        val scale = bound.toFloat() / maxOf(width, height)
        if (scale >= 1f) return this
        return Bitmap.createScaledBitmap(
            this,
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
            true,
        ).also { if (it !== this) recycle() }
    }
}

// -- Layout -----------------------------------------------------------------------------------

@Composable
private fun LayoutSection(layer: CollageLayer, layout: CollageLayout, actions: CollageActions) {
    // The previews take the collage's own proportions, so a box stretched wide shows what each
    // layout will really look like in it rather than how it looks on a phone-shaped one.
    val boxWidth = layer.width * layer.transform.stretchX
    val boxHeight = layer.height * layer.transform.stretchY
    val aspect = if (boxWidth > 0f && boxHeight > 0f) boxWidth / boxHeight else DEFAULT_PREVIEW_ASPECT
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = CollageLayouts.all.indexOf(layout).coerceAtLeast(0),
    )

    Section("Layout") {
        LazyRow(state = listState, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(CollageLayouts.all, key = { it.id }) { option ->
                LayoutPreview(
                    layout = option,
                    aspect = aspect,
                    // By identity with the resolved layout, so an unknown id highlights the
                    // fallback the renderer is actually drawing.
                    selected = option.id == layout.id,
                    onClick = { actions.update { it.copy(layout = option.id) } },
                )
            }
        }
    }
}

@Composable
private fun LayoutPreview(
    layout: CollageLayout,
    aspect: Float,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colours = MaterialTheme.colorScheme
    val slotColour = if (selected) colours.primary else colours.onSurfaceVariant.copy(alpha = 0.55f)
    val previewWidth = (PREVIEW_HEIGHT * aspect).coerceIn(PREVIEW_MIN_WIDTH, PREVIEW_MAX_WIDTH)
    val shape = RoundedCornerShape(6.dp)

    Column(
        modifier = Modifier
            .width(maxOf(previewWidth, PREVIEW_LABEL_WIDTH))
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Spacer(
            modifier = Modifier
                .size(previewWidth, PREVIEW_HEIGHT)
                .clip(shape)
                .background(colours.surface)
                .border(if (selected) 2.dp else 1.dp, if (selected) colours.primary else colours.outlineVariant, shape)
                .drawWithCache {
                    val outlines = slotOutlines(layout, size.width, size.height, PREVIEW_GAP.toPx())
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        color = slotColour.toArgb()
                        pathEffect = CornerPathEffect(PREVIEW_CORNER.toPx())
                    }
                    onDrawBehind {
                        drawIntoCanvas { canvas -> outlines.forEach { canvas.nativeCanvas.drawPath(it, paint) } }
                    }
                },
        )
        Text(
            layout.name,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) colours.primary else colours.onSurface,
            maxLines = 1,
        )
    }
}

/**
 * Each slot's outline in a [width] × [height] preview, shaped the way the renderer shapes them:
 * cells inset by half a gap and joined across the gaps inside a slot, so a tetromino reads as one
 * piece rather than four squares. Empty (`.`) cells belong to no slot and are simply left out.
 */
private fun slotOutlines(layout: CollageLayout, width: Float, height: Float, gap: Float): List<Path> {
    val half = gap / 2f
    val cellWidth = (width - gap) / layout.columns.coerceAtLeast(1)
    val cellHeight = (height - gap) / layout.rows.coerceAtLeast(1)
    fun x(column: Int) = half + column * cellWidth
    fun y(row: Int) = half + row * cellHeight

    val piece = Path()
    return layout.slots.map { cells ->
        val members = cells.toHashSet()
        fun has(column: Int, row: Int) = CollageLayout.Cell(column, row) in members

        val outline = Path()
        fun add(left: Float, top: Float, right: Float, bottom: Float) {
            if (right <= left || bottom <= top) return
            piece.reset()
            piece.addRect(left, top, right, bottom, Path.Direction.CW)
            outline.op(piece, Path.Op.UNION)
        }

        cells.forEach { cell ->
            val c = cell.column
            val r = cell.row
            add(x(c) + half, y(r) + half, x(c + 1) - half, y(r + 1) - half)
            // Bridges to the neighbours in the same slot, and the square where four of them meet.
            if (has(c + 1, r)) add(x(c + 1) - half, y(r) + half, x(c + 1) + half, y(r + 1) - half)
            if (has(c, r + 1)) add(x(c) + half, y(r + 1) - half, x(c + 1) - half, y(r + 1) + half)
            if (has(c + 1, r) && has(c, r + 1) && has(c + 1, r + 1)) {
                add(x(c + 1) - half, y(r + 1) - half, x(c + 1) + half, y(r + 1) + half)
            }
        }
        outline
    }
}

/** A phone screen's shape, for a collage whose box somehow has no size. */
private const val DEFAULT_PREVIEW_ASPECT = 1080f / 2400f

// -- Timing -----------------------------------------------------------------------------------

@Composable
private fun TimingSection(
    layer: CollageLayer,
    layout: CollageLayout,
    actions: CollageActions,
    onGestureStart: () -> Unit,
) {
    Section("Timing") {
        LabelledSlider(
            label = "Show each photo for",
            value = layer.holdSeconds,
            valueRange = HOLD_RANGE,
            display = formatSeconds(layer.holdSeconds),
            onStart = onGestureStart,
            // Half-second steps: finer than that is not something anyone can tell apart.
            onValueChange = { value -> actions.slide { it.copy(holdSeconds = (value * 2f).roundToInt() / 2f) } },
        )

        LabelledSlider(
            label = "Transition length",
            value = layer.transitionMillis / 1000f,
            valueRange = TRANSITION_RANGE,
            display = formatSeconds(layer.transitionMillis / 1000f),
            onStart = onGestureStart,
            onValueChange = { value ->
                actions.slide { it.copy(transitionMillis = (value * 10f).roundToInt() * 100) }
            },
        )

        Text("Slots change", style = MaterialTheme.typography.labelMedium)
        ChipRow(
            options = CollageChangeMode.entries.map { it to it.label },
            selected = layer.changeMode,
            onSelect = { mode -> actions.update { it.copy(changeMode = mode) } },
        )
        Text(
            changeModeHint(layer, layout.slotCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Read from the timeline itself rather than worked out here, because turn-taking stretches the cycle
 * on layouts with many slots (see `CollageTimeline.periodMillis`): the hint is where the user learns
 * that a photo will stay up longer than the slider above says.
 */
private fun changeModeHint(layer: CollageLayer, slots: Int): String {
    val timeline = CollageTimeline(layer, slots)
    val stays = (timeline.periodMillis - timeline.transitionMillis) / 1000f
    val stretched = timeline.holdMillis + 50 < timeline.periodMillis - timeline.transitionMillis
    val staysNote = if (stretched) " With $slots slots, each photo stays about ${formatSeconds(stays)}." else ""
    return when (layer.changeMode) {
        CollageChangeMode.ONE_BY_ONE -> {
            val every = timeline.periodMillis / 1000f / slots.coerceAtLeast(1)
            "Slots take turns, one at a time, so something changes every ${formatSeconds(every)}.$staysNote"
        }

        CollageChangeMode.ALL_TOGETHER -> "Every slot changes at the same moment."
        CollageChangeMode.WAVE -> "Every slot changes, in a ripple from the top left."
        CollageChangeMode.RANDOM -> "Each slot changes on its own irregular schedule, one at a time.$staysNote"
    }
}

/** "5 s", "0.9 s". Tenths at most, and always a dot, matching the other slider readouts' brevity. */
private fun formatSeconds(seconds: Float): String {
    val tenths = (seconds * 10f).roundToInt()
    return if (tenths % 10 == 0) "${tenths / 10} s" else "${tenths / 10}.${tenths % 10} s"
}

// -- Transitions ------------------------------------------------------------------------------

/**
 * Every transition as a chip, grouped by family, plus quick sets.
 *
 * The set can never become empty: the last chip that is on is disabled rather than allowed off, so
 * what the chips show is always what plays.
 */
@Composable
private fun TransitionsSection(layer: CollageLayer, actions: CollageActions) {
    // An empty stored set plays as crossfade (see CollageLayer.transitions), so show it that way.
    val enabled = layer.transitions.toSet().ifEmpty { setOf(CollageTransition.CROSSFADE) }
    val all = CollageTransition.entries

    // Stored in enum order, so switching one off and on again gives back an equal layer, and the
    // quick-set chips below can tell when they match.
    fun choose(next: Collection<CollageTransition>) {
        if (next.isEmpty()) return
        val ordered = all.filter { it in next }
        actions.update { it.copy(transitions = ordered) }
    }

    Section("Transitions") {
        Text(
            if (enabled.size == 1) {
                "Only ${enabled.first().label.lowercase()}. At least one transition always stays on."
            } else {
                "${enabled.size} of ${all.size} on. Each change picks one of them at random."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = enabled.size == all.size,
                onClick = { choose(all) },
                label = { Text("All") },
            )
            FilterChip(
                selected = enabled == CollageTransition.DEFAULT_SET.toSet(),
                onClick = { choose(CollageTransition.DEFAULT_SET) },
                label = { Text("Default mix") },
            )
            FilterChip(
                selected = enabled == setOf(CollageTransition.CROSSFADE),
                onClick = { choose(listOf(CollageTransition.CROSSFADE)) },
                label = { Text("Crossfade only") },
            )
        }

        TransitionFamily.entries.forEach { family ->
            val members = all.filter { it.family == family }
            if (members.isEmpty()) return@forEach

            // The family name sits beside its chips rather than above them, which keeps eleven
            // families from turning into a very long scroll.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    family.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(76.dp),
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    members.forEach { transition ->
                        val on = transition in enabled
                        FilterChip(
                            selected = on,
                            onClick = { choose(if (on) enabled - transition else enabled + transition) },
                            enabled = !(on && enabled.size == 1),
                            label = { Text(transition.label) },
                        )
                    }
                }
            }
        }
    }
}

// -- Look -------------------------------------------------------------------------------------

@Composable
private fun LookSection(layer: CollageLayer, actions: CollageActions, onGestureStart: () -> Unit) {
    Section("Look") {
        LabelledSlider(
            label = "Gap",
            value = layer.gap,
            valueRange = GAP_RANGE,
            display = layer.gap.roundToInt().toString(),
            onStart = onGestureStart,
            onValueChange = { value -> actions.slide { it.copy(gap = value.roundToInt().toFloat()) } },
        )

        LabelledSlider(
            label = "Corner radius",
            value = layer.cornerRadius,
            valueRange = CORNER_RANGE,
            display = layer.cornerRadius.roundToInt().toString(),
            onStart = onGestureStart,
            onValueChange = { value -> actions.slide { it.copy(cornerRadius = value.roundToInt().toFloat()) } },
        )

        Text("Gap colour", style = MaterialTheme.typography.labelMedium)
        ColourSwatches(layer.gapColor, GAP_SWATCHES) { colour -> actions.update { it.copy(gapColor = colour) } }

        LabelledSlider(
            label = "Dim",
            value = layer.dim,
            valueRange = DIM_RANGE,
            display = "${(layer.dim * 100).roundToInt()}%",
            onStart = onGestureStart,
            onValueChange = { value -> actions.slide { it.copy(dim = (value * 100f).roundToInt() / 100f) } },
        )

        ToggleRow("Slow zoom (Ken Burns)", layer.kenBurns) { on -> actions.update { it.copy(kenBurns = on) } }
        Text(
            "Each photo slowly pans and zooms. Uses more battery, since the screen redraws every frame.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        ToggleRow("Play videos", layer.playVideos) { on -> actions.update { it.copy(playVideos = on) } }
        Text(
            "When off, videos show a still frame instead, which saves battery.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun countOf(count: Int, noun: String) = if (count == 1) "1 $noun" else "$count ${noun}s"
