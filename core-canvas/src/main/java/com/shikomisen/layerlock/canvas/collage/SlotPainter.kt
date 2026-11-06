package com.shikomisen.layerlock.canvas.collage

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

/**
 * One photo as a slot sees it: the decoded pixels (null while decoding, or if the file is gone), and
 * where in it to keep in view when the slot crops.
 */
class SlotMedia(
    val bitmap: Bitmap?,
    val focusX: Float = 0.5f,
    val focusY: Float = 0.5f,
    /** Extra zoom from Ken Burns, about the focus point. 1 is none. */
    val zoom: Float = 1f,
    /** Ken Burns drift, as a fraction of the slot's size. */
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    companion object {
        val EMPTY = SlotMedia(null)
    }
}

/**
 * The drawing vocabulary transitions are written in.
 *
 * Everything is in the collage box's coordinates, and every fill goes through the slot's own
 * (rounded, gap-inset) outline, so a transition never has to think about the slot's shape: it says
 * *what* to draw — this photo, shifted half a slot left, at 40% — and the painter keeps it inside the
 * slot. Photos are drawn through a [BitmapShader] rather than clipped, which is what gives tetromino
 * edges and rounded corners the same anti-aliasing on the wallpaper's software canvas as in the
 * editor.
 *
 * Two kinds of movement are on offer, and the distinction is what makes slides read correctly:
 *
 * - **Content** movement ([drawMedia]'s `dx`/`dy`/`scale`/`rotation`) moves the photo *inside* a slot
 *   that stays put — a push or a slide-over.
 * - **Tile** movement ([withTile]) moves the slot's outline along with the photo — a card flip, a
 *   spin, a block dropping into place.
 *
 * One painter is reused for every slot of every frame, so apart from one shader per photo drawn (see
 * [drawMedia] for why those are not cached) it allocates only while warming its pools.
 */
class SlotPainter internal constructor() {

    lateinit var canvas: Canvas
        private set
    lateinit var slot: SlotGeometry
        private set

    /**
     * Multiplied into the alpha of every draw. The collage renderer always passes 1. It applies the
     * layer's opacity once, over the whole collage, because applied per draw, the outgoing and
     * incoming photos that overlap mid-transition would each be translucent and show through each
     * other. Kept for other callers.
     */
    var baseAlpha: Float = 1f
        private set

    val bounds: RectF get() = slot.bounds
    val centreX: Float get() = slot.bounds.centerX()
    val centreY: Float get() = slot.bounds.centerY()
    val width: Float get() = slot.bounds.width()
    val height: Float get() = slot.bounds.height()

    /**
     * How far the 3D camera sits from the slot, in box px. [tileMatrix3d] projects through it; a
     * transition that has to keep a turning shape inside the slot needs it for the maths.
     */
    val cameraDistance: Float get() = maxOf(width, height) * CAMERA_DISTANCE_SLOTS

    private val mediaPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val moveMatrix = Matrix()
    private val tileMatrix = Matrix()
    private val camera = Camera()
    private val pathPool = ArrayList<Path>()
    private var pathsInUse = 0
    private val rectPool = ArrayList<RectF>()
    private var rectsInUse = 0

    /** The slot [cellGap] was last measured for, so it is measured once per slot, not per call. */
    private var gapMeasuredFor: SlotGeometry? = null
    private var measuredGap = 0f

    internal fun begin(canvas: Canvas, slot: SlotGeometry, baseAlpha: Float) {
        this.canvas = canvas
        this.slot = slot
        this.baseAlpha = baseAlpha.coerceIn(0f, 1f)
        pathsInUse = 0
        rectsInUse = 0
    }

    /**
     * A scratch path, valid until the next slot starts. For transitions that build masks — wipes,
     * irises, blinds. Already reset, fill type included: `Path.reset()` keeps the fill type, and a
     * pooled path left even-odd by one mask would quietly punch holes in the next one's overlaps.
     */
    fun path(): Path {
        if (pathsInUse == pathPool.size) pathPool += Path()
        return pathPool[pathsInUse++].apply {
            reset()
            fillType = Path.FillType.WINDING
        }
    }

    /** A scratch rect, valid until the next slot starts, like [path]. Already empty. */
    fun rect(): RectF {
        if (rectsInUse == rectPool.size) rectPool += RectF()
        return rectPool[rectsInUse++].apply { setEmpty() }
    }

    /**
     * How many blocks the block transitions cut this slot into: one per cell, or, for a slot that
     * is a single cell, a small grid of roughly square blocks, so a lone photo still breaks into
     * blocks rather than moving as one.
     */
    fun blockCount(): Int =
        if (slot.cells.size > 1) minOf(slot.cells.size, MAX_BLOCKS) else blockColumns() * blockRows()

    /**
     * Block [index]'s rectangle, in box coordinates, written into [out] and returned.
     *
     * Together the blocks cover the whole slot. Cells are inset by half a gap each, but the slot's
     * outline bridges the gaps between its own cells, so a cell block is grown by half that gap on
     * every side to meet its neighbours. Otherwise a finished block transition would leave the old
     * photo showing in thin lines between the cells. Growth past the slot's outer edge is harmless,
     * because every draw is clipped to the outline anyway.
     */
    fun block(index: Int, out: RectF): RectF {
        val cells = slot.cells
        if (cells.size > 1) {
            val reach = cellGap() / 2f
            out.set(cells[index])
            out.inset(-reach, -reach)
            return out
        }
        val columns = blockColumns()
        val rows = blockRows()
        val column = index % columns
        val row = index / columns
        val b = slot.bounds
        // Neighbours compute their shared edge with the same expression, so they meet exactly.
        out.set(
            b.left + b.width() * column / columns,
            b.top + b.height() * row / rows,
            b.left + b.width() * (column + 1) / columns,
            b.top + b.height() * (row + 1) / rows,
        )
        return out
    }

    private fun blockSide(): Float = (minOf(width, height) / 2f).coerceAtLeast(1f)
    private fun blockColumns(): Int = Math.round(width / blockSide()).coerceIn(2, MAX_BLOCK_GRID)
    private fun blockRows(): Int = Math.round(height / blockSide()).coerceIn(2, MAX_BLOCK_GRID)

    /**
     * The gap between two neighbouring cells of this slot: the nearest pair side by side or one
     * above the other. 0 for a single cell.
     */
    private fun cellGap(): Float {
        if (gapMeasuredFor === slot) return measuredGap
        val cells = slot.cells
        var gap = Float.MAX_VALUE
        for (i in cells.indices) {
            val a = cells[i]
            for (j in cells.indices) {
                val c = cells[j]
                if (kotlin.math.abs(c.top - a.top) < EDGE_SLOP && c.left >= a.right - EDGE_SLOP) {
                    gap = minOf(gap, c.left - a.right)
                }
                if (kotlin.math.abs(c.left - a.left) < EDGE_SLOP && c.top >= a.bottom - EDGE_SLOP) {
                    gap = minOf(gap, c.top - a.bottom)
                }
            }
        }
        measuredGap = if (gap == Float.MAX_VALUE) 0f else gap.coerceAtLeast(0f)
        gapMeasuredFor = slot
        return measuredGap
    }

    /**
     * Draws [media] cover-fitted to the slot.
     *
     * What moves is the photo *as the slot shows it*: its slot-sized crop, a card the size of the
     * slot's box. The parts of the photo that cover-fitting cropped away stay hidden however far it
     * moves, so a photo sliding in from the right shows its own left edge first, exactly as it will
     * look once settled, instead of a strip of what was cropped off. Without that, a slide would
     * start with part of the incoming photo already in view, a jump at t = 0.
     *
     * Every call builds its own [BitmapShader], deliberately uncached. A shader holds its bitmap
     * strongly, so a cache of them kept alive photos [com.shikomisen.layerlock.canvas.SceneAssets]
     * had already evicted to stay inside its memory budget: a cache's worth of decoded photos, and
     * hardware video frames, held past their eviction, which defeated the budget. And a cache bought
     * almost nothing. [Shader.setLocalMatrix] throws the native shader away whenever the matrix
     * changes, which in a transition is every draw. On a hardware canvas the photo's GPU texture is
     * cached against the Bitmap's own pixels, not the shader, and a live frame is a texture already.
     * So a fresh shader costs one small object, not a re-upload.
     *
     * @param alpha 0..1, multiplied by the layer's opacity.
     * @param dx moves the photo right by this many box px, inside the fixed slot.
     * @param dy moves the photo down.
     * @param scale scales the photo about the slot's centre (or [pivotX]/[pivotY]).
     * @param rotation rotates the photo, in degrees clockwise, about the same pivot.
     * @param mask further limits where the photo shows, in box coordinates — intersected with the
     *   slot. Null for the whole slot.
     */
    fun drawMedia(
        media: SlotMedia,
        alpha: Float = 1f,
        dx: Float = 0f,
        dy: Float = 0f,
        scale: Float = 1f,
        rotation: Float = 0f,
        mask: Path? = null,
        pivotX: Float = centreX,
        pivotY: Float = centreY,
    ) {
        val opacity = (alpha * baseAlpha).coerceIn(0f, 1f)
        if (opacity <= 0f || scale <= 0f) return
        val bitmap = media.bitmap?.takeUnless { it.isRecycled }
        if (bitmap == null || !canDraw(bitmap)) {
            drawPlaceholder(opacity, dx, dy, scale, rotation, mask, pivotX, pivotY)
            return
        }

        // Cover-fit: the smallest scale at which the photo fills the slot's bounding box, then the
        // photo slid so its focus point is as close to the slot's centre as the crop allows.
        val b = slot.bounds
        val fit = maxOf(b.width() / bitmap.width, b.height() / bitmap.height) * media.zoom.coerceAtLeast(1f)
        val drawnWidth = bitmap.width * fit
        val drawnHeight = bitmap.height * fit
        var left = b.centerX() - media.focusX.coerceIn(0f, 1f) * drawnWidth + media.panX * b.width()
        var top = b.centerY() - media.focusY.coerceIn(0f, 1f) * drawnHeight + media.panY * b.height()
        // Not coerceIn: on the fitted side drawnWidth can round to a hair under the slot's width,
        // which puts the lower limit above the upper, and coerceIn throws on that.
        left = maxOf(minOf(left, b.left), b.right - drawnWidth)
        top = maxOf(minOf(top, b.top), b.bottom - drawnHeight)

        matrix.setScale(fit, fit)
        matrix.postTranslate(left, top)
        val moved = dx != 0f || dy != 0f || scale != 1f || rotation != 0f
        if (moved) {
            setMovement(moveMatrix, dx, dy, scale, rotation, pivotX, pivotY)
            matrix.postConcat(moveMatrix)
        }

        // Not cached: see the doc above.
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(matrix)
        mediaPaint.shader = shader
        mediaPaint.alpha = (opacity * 255f).toInt()

        // Once moved, only the slot's box, moved the same way, is filled: that keeps the cropped-off
        // parts of the photo hidden (see above). Cover-fitting always covers the box, so the moved
        // box also lies inside the moved photo, and the clamped shader never gets to smear its edge
        // pixels across the gap the photo leaves behind.
        var area: Path = slot.path
        if (moved) {
            val window = path()
            window.addRect(slot.bounds, Path.Direction.CW)
            window.transform(moveMatrix)
            area = intersect(area, window)
        }
        if (mask != null) area = intersect(area, mask)
        canvas.drawPath(area, mediaPaint)
        mediaPaint.shader = null
    }

    /** Fills the slot (or [mask] within it) with a flat colour — a flash, a fade through black. */
    fun fill(color: Int, alpha: Float = 1f, mask: Path? = null) {
        val opacity = (alpha * baseAlpha * Color.alpha(color) / 255f).coerceIn(0f, 1f)
        if (opacity <= 0f) return
        fillPaint.shader = null
        fillPaint.color = color
        fillPaint.alpha = (opacity * 255f).toInt()
        canvas.drawPath(if (mask == null) slot.path else intersect(slot.path, mask), fillPaint)
    }

    /**
     * Runs [block] with the canvas transformed by [transform] — the whole tile, outline and all,
     * moves. Use [tileMatrix3d] or [tileMatrix2d] to build one.
     */
    inline fun withTile(transform: Matrix, block: () -> Unit) {
        val save = canvas.save()
        canvas.concat(transform)
        try {
            block()
        } finally {
            canvas.restoreToCount(save)
        }
    }

    /**
     * A perspective turn of the tile about an axis through ([pivotX], [pivotY]): [rotateX] tips the
     * top away, [rotateY] swings the right side away, both in degrees. [translateZ] pushes the tile
     * away from the viewer, in box px. The camera distance scales with the slot, so a phone-sized
     * slot and a stamp-sized one get the same depth of perspective. The camera looks straight down
     * the pivot, so a tile turned edge-on about it shrinks to a line and vanishes.
     *
     * [axisZ] sets the turning axis that many box px *behind* the tile instead of in its plane:
     * a cube's face turns about the cube's centre, not about itself.
     *
     * Returns a shared matrix: use it before asking for another.
     */
    fun tileMatrix3d(
        rotateX: Float = 0f,
        rotateY: Float = 0f,
        pivotX: Float = centreX,
        pivotY: Float = centreY,
        translateZ: Float = 0f,
        axisZ: Float = 0f,
    ): Matrix {
        camera.save()
        // Camera's location is in inches at 72 dpi; about three slot-sizes back keeps a flip
        // recognisably 3D without the near edge ballooning across the neighbours.
        camera.setLocation(0f, 0f, -cameraDistance / 72f)
        // Each call pre-multiplies, so the tile is moved by these in reverse: forward onto the axis,
        // turned, then back behind it and on by translateZ.
        camera.translate(0f, 0f, translateZ + axisZ)
        // Skia's 3D view has y pointing up and z into the screen: a positive rotateX takes the top
        // (+y) to +z, away; and its rotateY turns about -y, which takes the right side (+x) to +z,
        // away. Both already match the doc above, so neither is negated.
        camera.rotateX(rotateX)
        camera.rotateY(rotateY)
        if (axisZ != 0f) camera.translate(0f, 0f, -axisZ)
        camera.getMatrix(tileMatrix)
        camera.restore()
        tileMatrix.preTranslate(-pivotX, -pivotY)
        tileMatrix.postTranslate(pivotX, pivotY)
        return tileMatrix
    }

    /** A flat move/scale/turn of the whole tile. Returns a shared matrix, like [tileMatrix3d]. */
    fun tileMatrix2d(
        dx: Float = 0f,
        dy: Float = 0f,
        scale: Float = 1f,
        rotation: Float = 0f,
        pivotX: Float = centreX,
        pivotY: Float = centreY,
    ): Matrix = setMovement(tileMatrix, dx, dy, scale, rotation, pivotX, pivotY)

    /** Scale, then turn, about the pivot, then move: the one order every movement here uses. */
    private fun setMovement(
        target: Matrix,
        dx: Float,
        dy: Float,
        scale: Float,
        rotation: Float,
        pivotX: Float,
        pivotY: Float,
    ): Matrix = target.apply {
        reset()
        postScale(scale, scale, pivotX, pivotY)
        postRotate(rotation, pivotX, pivotY)
        postTranslate(dx, dy)
    }

    /**
     * Software canvases cannot draw hardware bitmaps (live video frames are hardware-backed). The
     * caller is expected to have fallen back to the poster frame already; this is the last guard
     * against a crash.
     */
    private fun canDraw(bitmap: Bitmap): Boolean =
        canvas.isHardwareAccelerated || bitmap.config != Bitmap.Config.HARDWARE

    private fun drawPlaceholder(
        opacity: Float,
        dx: Float,
        dy: Float,
        scale: Float,
        rotation: Float,
        mask: Path?,
        pivotX: Float,
        pivotY: Float,
    ) {
        fillPaint.shader = null
        fillPaint.color = PLACEHOLDER_COLOR
        fillPaint.alpha = (Color.alpha(PLACEHOLDER_COLOR) * opacity).toInt()
        var area: Path = slot.path
        if (dx != 0f || dy != 0f || scale != 1f || rotation != 0f) {
            // Its own matrix, not tileMatrix2d's shared one, so drawing a placeholder never
            // overwrites a tile matrix a transition is still holding.
            area = path().also {
                it.set(slot.path)
                it.transform(setMovement(moveMatrix, dx, dy, scale, rotation, pivotX, pivotY))
            }
            area = intersect(slot.path, area)
        }
        if (mask != null) area = intersect(area, mask)
        canvas.drawPath(area, fillPaint)
    }

    private fun intersect(a: Path, b: Path): Path = path().also { it.op(a, b, Path.Op.INTERSECT) }

    private companion object {
        val PLACEHOLDER_COLOR = Color.argb(46, 255, 255, 255)
        const val CAMERA_DISTANCE_SLOTS = 3f

        /** No built-in layout comes near this; it caps the per-frame work of a block transition. */
        const val MAX_BLOCKS = 64

        /** A lone cell is cut into at most this many blocks each way. */
        const val MAX_BLOCK_GRID = 6

        /** Cell edges are computed, not measured, so they agree to well within this. */
        const val EDGE_SLOP = 0.5f
    }
}
