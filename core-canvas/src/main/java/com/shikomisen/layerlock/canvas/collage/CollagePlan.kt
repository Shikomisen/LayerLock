package com.shikomisen.layerlock.canvas.collage

import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.LruCache
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageLayout
import com.shikomisen.layerlock.scene.CollageLayouts
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.CollageTransition
import com.shikomisen.layerlock.scene.Scene
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * One slot's shape, in the collage's box coordinates (origin at the box's top-left).
 *
 * [path] is the slot's outline with the gap already taken off and the corners already rounded, so
 * anything filling it — a photo through a shader, a placeholder, a transition's mask — gets the same
 * anti-aliased edge on every canvas, hardware or software.
 */
class SlotGeometry(
    val index: Int,
    val path: Path,
    /** The slot's bounding box. Photos are cover-fitted to this. */
    val bounds: RectF,
    /** Each grid cell the slot is made of, inset like the slot. The block transitions use these. */
    val cells: List<RectF>,
    /** Whether the slot is a plain rectangle — lets the painter skip path maths it does not need. */
    val isRectangle: Boolean,
)

/**
 * Everything about a collage layer that does not depend on the time: its slots' shapes, its
 * timeline, and how big to decode its photos. Built once per layer value and cached — see [of].
 *
 * The slots' shapes are the one expensive part, so they are cached on their own, keyed on only what
 * they depend on (see [ShapeKey]): the many plans a gesture in the editor makes all share one set.
 */
class CollagePlan private constructor(val layer: CollageLayer) {

    val layout: CollageLayout = CollageLayouts.get(layer.layout)

    /** The box the slots fill: the layer's size grown by any edge-handle stretch. */
    val boxWidth: Float = layer.width * layer.transform.stretchX
    val boxHeight: Float = layer.height * layer.transform.stretchY

    val timeline: CollageTimeline = CollageTimeline(layer, layout.slotCount, slotCentres(layout))

    /**
     * Lazy, so a host that only asks a plan about time ([millisUntilNextChange], [liveVideoUris])
     * never builds outlines; and held once fetched, so [shapeCache] evicting them costs this plan
     * nothing.
     */
    private val shapes: SlotShapes by lazy {
        val key = ShapeKey(
            layoutId = layout.id,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
            gap = layer.gap.coerceAtLeast(0f),
            cornerRadius = layer.cornerRadius.coerceAtLeast(0f),
        )
        // Never null: a miss is filled by the cache's create().
        checkNotNull(shapeCache.get(key))
    }

    val slots: List<SlotGeometry> get() = shapes.slots

    /**
     * The box grown to cover everything the slots can draw, whole-tile transitions included. A
     * spin or a flip turns the slot's outline along with its photo, so an edge slot mid-spin pokes
     * out past the box. Anything that bounds the collage's drawing — an opacity layer — uses this
     * rather than the box, or it would crop those tiles. Shared between plans: never modify it.
     */
    val reach: RectF get() = shapes.reach

    /**
     * Decode size for this collage's photos: its largest slot, at the layer's scale. A slot never
     * shows more pixels than that, so decoding any larger only costs memory — and a collage can hold
     * dozens of photos, so this is the difference between fitting in a wallpaper process and not.
     */
    val decodeWidth: Int
    val decodeHeight: Int

    init {
        val cellWidth = boxWidth / layout.columns.coerceAtLeast(1)
        val cellHeight = boxHeight / layout.rows.coerceAtLeast(1)
        var widest = 1
        var tallest = 1
        layout.slots.forEach { cells ->
            widest = maxOf(widest, cells.maxOf { it.column } - cells.minOf { it.column } + 1)
            tallest = maxOf(tallest, cells.maxOf { it.row } - cells.minOf { it.row } + 1)
        }
        val scale = layer.transform.scale.coerceAtLeast(0.05f)
        decodeWidth = ceil(widest * cellWidth * scale).toInt().coerceIn(MIN_DECODE_PX, MAX_DECODE_PX)
        decodeHeight = ceil(tallest * cellHeight * scale).toInt().coerceIn(MIN_DECODE_PX, MAX_DECODE_PX)
    }

    /**
     * Uris of the items the collage needs decoded at [timeMillis] (see [CollageTimeline.itemsNeeded]).
     *
     * Looks ahead only as far as the next draw is guaranteed to come — the longest quiet stretch
     * between changes, plus time to decode — rather than to every slot's next change. On a 10-slot
     * mosaic changing one by one that is the difference between ~13 photos decoded and ~20.
     */
    fun urisNeeded(timeMillis: Long): List<Pair<String, CollageMediaKind>> =
        timeline.itemsNeeded(timeMillis, timeline.longestQuietMillis + DECODE_LEAD_MILLIS).mapNotNull { index ->
            layer.items.getOrNull(index)?.let { it.uri to it.kind }
        }

    /**
     * Exactly what slot outlines depend on, and nothing else: the key [SlotShapes] are cached on.
     *
     * Not the layer. Dim, hold, transitions, photos, seed, opacity, a move, and a pinch (which
     * scales the canvas, not the box) all leave it alone. Each frame of a slider drag or gesture in
     * the editor makes a new plan, and keyed on the layer, every one of them rebuilt every outline
     * on the UI thread and pushed the wallpaper's and lock screen's out of the cache. Keyed on this,
     * they share one set, and the plans themselves are cheap to make.
     */
    private data class ShapeKey(
        val layoutId: String,
        val boxWidth: Float,
        val boxHeight: Float,
        val gap: Float,
        val cornerRadius: Float,
    )

    /** One collage shape's slots: a union of `Path.op`s and a corner-rounding pass per slot. */
    private class SlotShapes(key: ShapeKey) {
        val slots: List<SlotGeometry> = buildSlots(key)
        val reach: RectF = reachOf(key, slots)
    }

    companion object {
        private const val MIN_DECODE_PX = 64

        /** How long before a change its photo should be requested: a decode, with room to spare. */
        private const val DECODE_LEAD_MILLIS = 1_500L
        private const val MAX_DECODE_PX = 2_400

        /**
         * How far past its circumscribed circle a turning tile can reach, as a factor of the circle.
         * A spin or a shrink never scales a tile past 1, so it stays inside the circle; a flip's
         * perspective brings its near edge closer, by under 1% at the painter's camera distance. A
         * tenth is plenty.
         */
        private const val REACH_SLACK = 1.1f

        /** Anti-aliasing reaches a pixel or so past a shape's edge. */
        private const val REACH_AA_PX = 2f

        /**
         * Plans are keyed on the layer value itself, since every frame of every host asks for one.
         * Without their outlines (in [shapeCache]) they are cheap, so a gesture churning through
         * this cache only costs other hosts a timeline rebuild.
         */
        private val cache = LruCache<CollageLayer, CollagePlan>(16)

        /**
         * Slot outlines, on their own key. They are built in [LruCache.create], which runs outside
         * the cache's lock, so a wallpaper thread building one never stalls the UI thread fetching
         * another. Two threads missing on one key both build, and the cache keeps one copy.
         */
        private val shapeCache = object : LruCache<ShapeKey, SlotShapes>(16) {
            override fun create(key: ShapeKey): SlotShapes = SlotShapes(key)
        }

        /**
         * The plan for [layer]. Keyed on the layer with everything a plan does not depend on zeroed
         * out — position, rotation, z, opacity — so dragging or fading a collage in the editor reuses
         * one plan instead of making a new one on every frame of the gesture.
         */
        fun of(layer: CollageLayer): CollagePlan {
            val key = layer.copy(
                z = 0,
                transform = layer.transform.copy(x = 0f, y = 0f, rotation = 0f),
                gridSnapped = false,
                opacity = 1f,
                visible = true,
            )
            return synchronized(cache) { cache.get(key) ?: CollagePlan(key).also { cache.put(key, it) } }
        }

        /**
         * [scene] with its collages cutting instead of animating, for a single frame that is kept:
         * a PNG export, a static wallpaper, a home-screen widget. Every transition becomes
         * [CollageTransition.CUT], and Ken Burns and live video are off.
         *
         * Slots' transition windows overlap — one by one across the default mosaic's ten slots, some
         * slot is mid-transition about half the time — so a frame drawn at an arbitrary moment can
         * freeze a half-pushed tile, an edge-on flip or a shaded cube face. A cut only ever shows
         * whole photos, so whatever moment the frame is drawn at, it is clean.
         *
         * Which photo is in which slot is untouched: transitions, Ken Burns and video playback feed
         * nothing into the timeline's order or timing, so the still shows the same photo in the same
         * slot as the editor and the lock screen do at that moment. Apply it before preparing assets
         * as well as before drawing, so the photos waited for are the ones drawn.
         */
        fun forStill(scene: Scene): Scene {
            if (scene.layers.none { it is CollageLayer }) return scene
            return scene.copy(
                layers = scene.layers.map { layer ->
                    if (layer is CollageLayer) {
                        layer.copy(
                            transitions = listOf(CollageTransition.CUT),
                            kenBurns = false,
                            playVideos = false,
                        )
                    } else {
                        layer
                    }
                },
            )
        }

        /** Each slot's centre, 0..1 of the box. Needs no geometry, so it is cheap and testable. */
        fun slotCentres(layout: CollageLayout): List<Pair<Float, Float>> = layout.slots.map { cells ->
            val minColumn = cells.minOf { it.column }
            val maxColumn = cells.maxOf { it.column } + 1
            val minRow = cells.minOf { it.row }
            val maxRow = cells.maxOf { it.row } + 1
            ((minColumn + maxColumn) / 2f / layout.columns) to ((minRow + maxRow) / 2f / layout.rows)
        }

        /** Collage layers of [scene] that a host actually draws. */
        fun collagesOf(scene: Scene): List<CollageLayer> =
            scene.layers.filterIsInstance<CollageLayer>().filter { it.visible }

        /**
         * How long until any collage in [scene] next looks different: 0 while one is mid-transition,
         * null when none of them will ever change. Hosts use this to sleep between transitions
         * instead of running a frame loop through a five-second hold.
         */
        fun millisUntilNextChange(scene: Scene, timeMillis: Long): Long? =
            collagesOf(scene).mapNotNull { of(it).timeline.millisUntilNextChange(timeMillis) }.minOrNull()

        /**
         * Video items of [scene]'s collages that are on screen or mid-transition at [timeMillis] —
         * the ones a host should be playing live. Layers with `playVideos` off are left out.
         */
        fun liveVideoUris(scene: Scene, timeMillis: Long): Set<String> = buildSet {
            collagesOf(scene).filter { it.playVideos }.forEach { layer ->
                val timeline = of(layer).timeline
                for (slot in 0 until timeline.slotCount) {
                    val state = timeline.slotState(slot, timeMillis)
                    listOf(state.item, state.previousItem).forEach { index ->
                        layer.items.getOrNull(index)
                            ?.takeIf { it.kind == CollageMediaKind.VIDEO }
                            ?.let { add(it.uri) }
                    }
                }
            }
        }

        /**
         * The box grown by every slot's circumscribed circle (times [REACH_SLACK]): as far as a
         * whole-tile transition can carry a slot's outline. See [reach].
         */
        private fun reachOf(key: ShapeKey, slots: List<SlotGeometry>): RectF =
            RectF(0f, 0f, key.boxWidth, key.boxHeight).apply {
                slots.forEach { slot ->
                    val b = slot.bounds
                    val radius = hypot(b.width(), b.height()) / 2f * REACH_SLACK + REACH_AA_PX
                    union(b.centerX() - radius, b.centerY() - radius, b.centerX() + radius, b.centerY() + radius)
                }
            }

        private fun buildSlots(key: ShapeKey): List<SlotGeometry> {
            val layout = CollageLayouts.get(key.layoutId)
            val gap = key.gap
            val half = gap / 2f
            // The outer margin matches the gap between slots: cells are laid out in a box shrunk by
            // half a gap, then each is inset by another half.
            val left = half
            val top = half
            val cellWidth = (key.boxWidth - gap) / layout.columns.coerceAtLeast(1)
            val cellHeight = (key.boxHeight - gap) / layout.rows.coerceAtLeast(1)
            fun x(column: Int) = left + column * cellWidth
            fun y(row: Int) = top + row * cellHeight

            val rounding = Paint().apply {
                style = Paint.Style.FILL
                if (key.cornerRadius > 0f) pathEffect = CornerPathEffect(key.cornerRadius)
            }

            return layout.slots.mapIndexed { index, cells ->
                val members = cells.toHashSet()
                fun has(column: Int, row: Int) = CollageLayout.Cell(column, row) in members

                val cellRects = cells.map { cell ->
                    RectF(x(cell.column) + half, y(cell.row) + half, x(cell.column + 1) - half, y(cell.row + 1) - half)
                }
                val bounds = RectF(cellRects.first()).apply { cellRects.forEach { union(it) } }

                val columns = cells.maxOf { it.column } - cells.minOf { it.column } + 1
                val rows = cells.maxOf { it.row } - cells.minOf { it.row } + 1
                val isRectangle = columns * rows == cells.size

                val outline = Path()
                if (isRectangle) {
                    outline.addRect(bounds, Path.Direction.CW)
                } else {
                    // The union of: every cell inset by half a gap; a bridge across the gap between
                    // any two neighbouring cells of this slot; and a square over the gap's crossing
                    // point wherever four of this slot's cells meet. That is exactly the slot's
                    // outline inset by half a gap — including at an L's inside corner, where
                    // insetting cells one by one would leave a notch.
                    val piece = Path()
                    fun add(l: Float, t: Float, r: Float, b: Float) {
                        if (r <= l || b <= t) return
                        piece.reset()
                        piece.addRect(l, t, r, b, Path.Direction.CW)
                        outline.op(piece, Path.Op.UNION)
                    }
                    cells.forEach { cell ->
                        val c = cell.column
                        val r = cell.row
                        add(x(c) + half, y(r) + half, x(c + 1) - half, y(r + 1) - half)
                        if (has(c + 1, r)) add(x(c + 1) - half, y(r) + half, x(c + 1) + half, y(r + 1) - half)
                        if (has(c, r + 1)) add(x(c) + half, y(r + 1) - half, x(c + 1) - half, y(r + 1) + half)
                        if (has(c + 1, r) && has(c, r + 1) && has(c + 1, r + 1)) {
                            add(x(c + 1) - half, y(r + 1) - half, x(c + 1) + half, y(r + 1) + half)
                        }
                    }
                }

                val path = if (key.cornerRadius > 0f) {
                    Path().also {
                        @Suppress("DEPRECATION")
                        rounding.getFillPath(outline, it)
                    }
                } else {
                    outline
                }
                SlotGeometry(index, path, bounds, cellRects, isRectangle)
            }
        }
    }
}
