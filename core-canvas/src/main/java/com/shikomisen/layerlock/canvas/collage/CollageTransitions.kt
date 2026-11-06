package com.shikomisen.layerlock.canvas.collage

import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
import com.shikomisen.layerlock.scene.CollageTransition
import com.shikomisen.layerlock.scene.CollageTransition.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws one slot part-way through a transition.
 *
 * Conventions every transition follows:
 *
 * - `t` runs 0 → 1 over the transition. At 0 the slot must look exactly like [from] settled, and at
 *   1 exactly like [to] settled, so there is no jump at either end. Each transition gets there
 *   continuously on its own; [draw] also draws the exact ends as the plain settled photo, which
 *   only spares the last hair of rounding (a 3D matrix that is the identity to within float error).
 * - Everything goes through [SlotPainter], so it stays inside the slot's shape. Content movement
 *   (photo moves in a fixed slot) and tile movement (the whole tile moves) are different calls; see
 *   the painter's doc.
 * - No allocation per frame: masks come from `painter.path()`, rects from `painter.rect()`. No
 *   lambdas, iterators or varargs in a draw either: they allocate too.
 * - [seed] varies per change (it is the event number mixed with the layer's seed), for transitions
 *   with a random element — tile dissolve order, glitch offsets. The same `seed` and `t` must always
 *   draw the same thing.
 * - Patterns that reveal the new photo in place (blinds, tiles) build one mask and draw it once;
 *   pieces that move each need their own draw, and are capped so a frame stays cheap. Once pieces
 *   have settled they join one shared mask, which is also what keeps hairline seams from showing
 *   the old photo between neighbours that are both in place.
 * - A mask edge never sits exactly on the slot's own edge: outer edges are pushed a pixel past it,
 *   so the slot's anti-aliasing alone decides how its edge looks.
 */
object CollageTransitions {

    fun draw(
        painter: SlotPainter,
        transition: CollageTransition,
        t: Float,
        from: SlotMedia,
        to: SlotMedia,
        seed: Long,
    ) {
        val p = t.coerceIn(0f, 1f)
        if (p <= 0f) {
            painter.drawMedia(from)
            return
        }
        if (p >= 1f) {
            painter.drawMedia(to)
            return
        }
        // No `else`: the compiler checks that every transition is handled.
        when (transition) {
            CUT -> painter.drawMedia(if (p < 0.5f) from else to)
            CROSSFADE -> crossfade(painter, p, from, to)
            FADE_BLACK -> fadeThrough(painter, p, from, to, Color.BLACK)
            FADE_WHITE -> fadeThrough(painter, p, from, to, Color.WHITE)
            DRIFT -> drift(painter, p, from, to, seed)

            PUSH_LEFT -> push(painter, p, from, to, -1f, 0f)
            PUSH_RIGHT -> push(painter, p, from, to, 1f, 0f)
            PUSH_UP -> push(painter, p, from, to, 0f, -1f)
            PUSH_DOWN -> push(painter, p, from, to, 0f, 1f)

            COVER_LEFT -> cover(painter, p, from, to, -1f, 0f)
            COVER_RIGHT -> cover(painter, p, from, to, 1f, 0f)
            COVER_UP -> cover(painter, p, from, to, 0f, -1f)
            COVER_DOWN -> cover(painter, p, from, to, 0f, 1f)

            UNCOVER_LEFT -> uncover(painter, p, from, to, -1f, 0f)
            UNCOVER_RIGHT -> uncover(painter, p, from, to, 1f, 0f)
            UNCOVER_UP -> uncover(painter, p, from, to, 0f, -1f)
            UNCOVER_DOWN -> uncover(painter, p, from, to, 0f, 1f)

            WIPE_LEFT -> wipe(painter, p, from, to, -1f, 0f)
            WIPE_RIGHT -> wipe(painter, p, from, to, 1f, 0f)
            WIPE_UP -> wipe(painter, p, from, to, 0f, -1f)
            WIPE_DOWN -> wipe(painter, p, from, to, 0f, 1f)
            WIPE_DIAGONAL -> wipeDiagonal(painter, p, from, to)
            CLOCK_WIPE -> clockWipe(painter, p, from, to)

            IRIS_IN -> irisIn(painter, p, from, to)
            IRIS_OUT -> irisOut(painter, p, from, to)
            DIAMOND -> diamond(painter, p, from, to)
            BARN_DOORS -> barnDoors(painter, p, from, to)
            SPLIT_OPEN -> splitOpen(painter, p, from, to)

            BLINDS_HORIZONTAL -> blinds(painter, p, from, to, horizontal = true)
            BLINDS_VERTICAL -> blinds(painter, p, from, to, horizontal = false)
            CHECKERBOARD -> checkerboard(painter, p, from, to)
            DISSOLVE_TILES -> dissolveTiles(painter, p, from, to, seed)
            STRIPS -> strips(painter, p, from, to)

            ZOOM_IN -> zoomIn(painter, p, from, to)
            ZOOM_OUT -> zoomOut(painter, p, from, to)
            SPIN -> spin(painter, p, from, to)
            BOUNCE_IN -> bounceIn(painter, p, from, to)
            ELASTIC -> elastic(painter, p, from, to)
            ROLL -> roll(painter, p, from, to)
            SHRINK_GROW -> shrinkGrow(painter, p, from, to)

            FLIP_HORIZONTAL -> flip(painter, p, from, to, horizontal = true)
            FLIP_VERTICAL -> flip(painter, p, from, to, horizontal = false)
            CUBE_LEFT -> cube(painter, p, from, to, horizontal = true)
            CUBE_UP -> cube(painter, p, from, to, horizontal = false)
            DOOR -> door(painter, p, from, to)

            BLOCK_DROP -> blockDrop(painter, p, from, to)
            BLOCK_BUILD -> blockBuild(painter, p, from, to, seed)

            GLITCH -> glitch(painter, p, from, to, seed)
        }
    }

    // -- Basic --------------------------------------------------------------------------------

    private fun crossfade(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val e = Easing.inOutSine(t)
        painter.drawMedia(from)
        painter.drawMedia(to, alpha = e)
    }

    /** Out to a flat colour over the first half, in from it over the second. */
    private fun fadeThrough(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, color: Int) {
        if (t < 0.5f) {
            painter.drawMedia(from)
            painter.fill(color, alpha = Easing.inOutSine(t * 2f))
        } else {
            painter.drawMedia(to)
            painter.fill(color, alpha = 1f - Easing.inOutSine((t - 0.5f) * 2f))
        }
    }

    /**
     * A crossfade on a slow glide: both photos drift about 8% of the slot in one direction, picked
     * per change, while the new one fades in over the old. Each is zoomed just enough to keep
     * covering the slot as it moves, so no edge ever comes into view. The old photo stays opaque
     * underneath; fading it as well would let the gap colour flicker through mid-way.
     */
    private fun drift(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, seed: Long) {
        val e = Easing.inOutSine(t)
        val rest = 1f - e
        val angle = unitHash(seed, SALT_DRIFT) * TWO_PI
        val glideX = cos(angle) * DRIFT_DISTANCE * painter.width
        val glideY = sin(angle) * DRIFT_DISTANCE * painter.height
        // Zoomed by twice the drift, the photo overhangs each side by the drift itself.
        painter.drawMedia(from, dx = glideX * e, dy = glideY * e, scale = 1f + 2f * DRIFT_DISTANCE * e)
        painter.drawMedia(
            to,
            alpha = e,
            dx = -glideX * rest,
            dy = -glideY * rest,
            scale = 1f + 2f * DRIFT_DISTANCE * rest,
        )
    }

    // -- Slides -------------------------------------------------------------------------------

    /** Both photos move together in direction ([dirX], [dirY]): the old one out, the new one in. */
    private fun push(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, dirX: Float, dirY: Float) {
        val e = Easing.inOutCubic(t)
        val w = painter.width
        val h = painter.height
        painter.drawMedia(from, dx = dirX * w * e, dy = dirY * h * e)
        painter.drawMedia(to, dx = -dirX * w * (1f - e), dy = -dirY * h * (1f - e))
    }

    /** The new photo slides in over the old one, which stays still. */
    private fun cover(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, dirX: Float, dirY: Float) {
        val e = Easing.outCubic(t)
        painter.drawMedia(from)
        painter.drawMedia(to, dx = -dirX * painter.width * (1f - e), dy = -dirY * painter.height * (1f - e))
    }

    /** The old photo slides away, uncovering the new one, which stays still. */
    private fun uncover(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, dirX: Float, dirY: Float) {
        val e = Easing.inCubic(t)
        painter.drawMedia(to)
        painter.drawMedia(from, dx = dirX * painter.width * e, dy = dirY * painter.height * e)
    }

    // -- Wipes --------------------------------------------------------------------------------

    /** A hard edge sweeps across in direction ([dirX], [dirY]), revealing the new photo behind it. */
    private fun wipe(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, dirX: Float, dirY: Float) {
        val e = Easing.inOutCubic(t)
        val b = painter.bounds
        painter.drawMedia(from)
        val mask: Path = painter.path()
        when {
            dirX > 0f -> mask.addRect(b.left, b.top, b.left + b.width() * e, b.bottom, Path.Direction.CW)
            dirX < 0f -> mask.addRect(b.right - b.width() * e, b.top, b.right, b.bottom, Path.Direction.CW)
            dirY > 0f -> mask.addRect(b.left, b.top, b.right, b.top + b.height() * e, Path.Direction.CW)
            else -> mask.addRect(b.left, b.bottom - b.height() * e, b.right, b.bottom, Path.Direction.CW)
        }
        painter.drawMedia(to, mask = mask)
    }

    /**
     * A hard edge running across the slot's other diagonal sweeps from the top-left corner to the
     * bottom-right. It is placed in fractions of the slot's width and height, so it runs corner to
     * corner however tall or wide the slot is.
     */
    private fun wipeDiagonal(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val b = painter.bounds
        val w = painter.width
        val h = painter.height
        // The edge is u + v = reach, u and v being the fractions across and down; the far corner
        // is at 2. The mask is a big triangle with that edge as its long side and its other corners
        // well outside the slot.
        val reach = 2f * OVERSHOOT * Easing.inOutCubic(t)
        val mask = painter.path()
        mask.moveTo(b.left - 2f * w, b.top - 2f * h)
        mask.lineTo(b.left + (reach + 2f) * w, b.top - 2f * h)
        mask.lineTo(b.left - 2f * w, b.top + (reach + 2f) * h)
        mask.close()
        painter.drawMedia(from)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * A hand sweeps clockwise from 12 o'clock, the new photo filling in behind it. The sector is a
     * polygon on a circle as big as the slot's whole diagonal: at 45° a step, its flat sides still
     * pass well outside the slot, so they never show.
     */
    private fun clockWipe(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val sweep = 360f * Easing.inOutSine(t)
        val radius = hypot(painter.width, painter.height)
        val cx = painter.centreX
        val cy = painter.centreY
        val mask = painter.path()
        mask.moveTo(cx, cy)
        var angle = 0f
        while (true) {
            // Clockwise from straight up, in y-down screen coordinates.
            val radians = (minOf(angle, sweep) - 90f) * DEG
            mask.lineTo(cx + radius * cos(radians), cy + radius * sin(radians))
            if (angle >= sweep) break
            angle += CLOCK_STEP_DEGREES
        }
        mask.close()
        painter.drawMedia(from)
        painter.drawMedia(to, mask = mask)
    }

    // -- Shapes -------------------------------------------------------------------------------

    /** A circle opens from the centre, the new photo inside it. */
    private fun irisIn(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val radius = halfDiagonal(painter) * OVERSHOOT * Easing.inOutCubic(t)
        painter.drawMedia(from)
        if (radius <= 0f) return
        val mask = painter.path()
        mask.addCircle(painter.centreX, painter.centreY, radius, Path.Direction.CW)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * The old photo shrinks away inside a closing circle. Drawn as the new photo everywhere
     * *outside* the circle, over the old one, rather than the old photo inside it over the new: that
     * way nothing of the new photo is drawn at all at the start.
     */
    private fun irisOut(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val radius = halfDiagonal(painter) * OVERSHOOT * (1f - Easing.inOutCubic(t))
        val b = painter.bounds
        painter.drawMedia(from)
        val mask = painter.path()
        // A rect wide enough to hold the whole circle, with the circle wound the other way: a hole.
        val margin = radius + 1f
        mask.addRect(b.left - margin, b.top - margin, b.right + margin, b.bottom + margin, Path.Direction.CW)
        if (radius > 0f) mask.addCircle(painter.centreX, painter.centreY, radius, Path.Direction.CCW)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * A diamond grows from the centre, the new photo inside it. Its points reach along the slot's
     * own axes, so it stretches with the slot and reaches all four corners together.
     */
    private fun diamond(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        // In half-sizes from the centre: |u| + |v| ≤ reach, and the slot's corners are at 2.
        val reach = 2f * OVERSHOOT * Easing.inOutCubic(t)
        painter.drawMedia(from)
        if (reach <= 0f) return
        val cx = painter.centreX
        val cy = painter.centreY
        val halfWidth = painter.width / 2f * reach
        val halfHeight = painter.height / 2f * reach
        val mask = painter.path()
        mask.moveTo(cx, cy - halfHeight)
        mask.lineTo(cx + halfWidth, cy)
        mask.lineTo(cx, cy + halfHeight)
        mask.lineTo(cx - halfWidth, cy)
        mask.close()
        painter.drawMedia(to, mask = mask)
    }

    /** Two doors part from a vertical seam down the middle, the new photo in the widening gap. */
    private fun barnDoors(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val open = painter.width / 2f * OVERSHOOT * Easing.inOutCubic(t)
        val b = painter.bounds
        painter.drawMedia(from)
        if (open <= 0f) return
        val mask = painter.path()
        mask.addRect(painter.centreX - open, b.top - 1f, painter.centreX + open, b.bottom + 1f, Path.Direction.CW)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * The old photo cracks down the middle and its two halves slide apart, each carrying its own
     * half of the picture, uncovering the new photo behind. A wide slot splits left and right, a
     * tall one top and bottom, so the halves always travel along the longer side.
     */
    private fun splitOpen(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val e = Easing.inOutCubic(t)
        val b = painter.bounds
        painter.drawMedia(to)
        val first = painter.path()
        val second = painter.path()
        if (painter.width >= painter.height) {
            val shift = painter.width / 2f * e
            first.addRect(b.left - shift - 1f, b.top - 1f, painter.centreX - shift, b.bottom + 1f, Path.Direction.CW)
            second.addRect(painter.centreX + shift, b.top - 1f, b.right + shift + 1f, b.bottom + 1f, Path.Direction.CW)
            painter.drawMedia(from, dx = -shift, mask = first)
            painter.drawMedia(from, dx = shift, mask = second)
        } else {
            val shift = painter.height / 2f * e
            first.addRect(b.left - 1f, b.top - shift - 1f, b.right + 1f, painter.centreY - shift, Path.Direction.CW)
            second.addRect(b.left - 1f, painter.centreY + shift, b.right + 1f, b.bottom + shift + 1f, Path.Direction.CW)
            painter.drawMedia(from, dy = -shift, mask = first)
            painter.drawMedia(from, dy = shift, mask = second)
        }
    }

    // -- Patterns -----------------------------------------------------------------------------

    /**
     * Venetian blinds: the slot is cut into bands, and each band fills with the new photo from its
     * top edge down ([horizontal]) or from its left edge across, the bands starting one after
     * another so the motion ripples through them.
     */
    private fun blinds(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, horizontal: Boolean) {
        val b = painter.bounds
        val start = if (horizontal) b.top else b.left
        val length = if (horizontal) painter.height else painter.width
        val count = bandCount(painter, length)
        val mask = painter.path()
        for (i in 0 until count) {
            val grow = Easing.inOutSine(stagger(t, i, count, BLINDS_SPREAD))
            if (grow <= 0f) continue
            val near = division(start, length, i, count)
            val far = near + (division(start, length, i + 1, count) - near) * grow
            if (horizontal) {
                mask.addRect(b.left - 1f, near, b.right + 1f, far, Path.Direction.CW)
            } else {
                mask.addRect(near, b.top - 1f, far, b.bottom + 1f, Path.Direction.CW)
            }
        }
        painter.drawMedia(from)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * A checkerboard in two passes: the "white" squares fill with the new photo, then the "black"
     * ones. Each square wipes in from its left edge, and the columns start one after another, so
     * each pass sweeps across the slot.
     */
    private fun checkerboard(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val b = painter.bounds
        val side = maxOf(painter.width, painter.height) / CHECKER_SQUARES_ALONG_LONGER_SIDE
        val columns = gridCount(painter.width, side)
        val rows = gridCount(painter.height, side)
        val firstPass = (t / CHECKER_PASS).coerceIn(0f, 1f)
        val secondPass = ((t - (1f - CHECKER_PASS)) / CHECKER_PASS).coerceIn(0f, 1f)
        val mask = painter.path()
        for (row in 0 until rows) {
            val top = division(b.top, painter.height, row, rows)
            val bottom = division(b.top, painter.height, row + 1, rows)
            for (column in 0 until columns) {
                val pass = if ((row + column) % 2 == 0) firstPass else secondPass
                val reveal = Easing.inOutSine(stagger(pass, column, columns, CHECKER_SWEEP))
                if (reveal <= 0f) continue
                val left = division(b.left, painter.width, column, columns)
                val right = division(b.left, painter.width, column + 1, columns)
                mask.addRect(left, top, left + (right - left) * reveal, bottom, Path.Direction.CW)
            }
        }
        painter.drawMedia(from)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * The slot breaks into small square tiles that turn into the new photo one at a time, in a
     * random order per change, each growing quickly out from its own centre.
     */
    private fun dissolveTiles(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, seed: Long) {
        val b = painter.bounds
        val side = maxOf(painter.width, painter.height) / TILES_ALONG_LONGER_SIDE
        val columns = gridCount(painter.width, side)
        val rows = gridCount(painter.height, side)
        val mask = painter.path()
        for (row in 0 until rows) {
            val top = division(b.top, painter.height, row, rows)
            val bottom = division(b.top, painter.height, row + 1, rows)
            for (column in 0 until columns) {
                val start = unitHash(seed, SALT_TILES + row * columns + column) * (1f - TILE_POP)
                val grow = Easing.outCubic(((t - start) / TILE_POP).coerceIn(0f, 1f))
                if (grow <= 0f) continue
                val left = division(b.left, painter.width, column, columns)
                val right = division(b.left, painter.width, column + 1, columns)
                val cx = (left + right) / 2f
                val cy = (top + bottom) / 2f
                val halfWidth = (right - left) / 2f * grow
                val halfHeight = (bottom - top) / 2f * grow
                mask.addRect(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight, Path.Direction.CW)
            }
        }
        painter.drawMedia(from)
        painter.drawMedia(to, mask = mask)
    }

    /**
     * The new photo arrives as vertical strips, each sliding down from above the slot with its own
     * slice of the picture, left to right one after another.
     */
    private fun strips(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val b = painter.bounds
        val count = bandCount(painter, painter.width)
        painter.drawMedia(from)

        val landed = painter.path()
        var anyLanded = false
        for (i in 0 until count) {
            if (stagger(t, i, count, STRIP_SPREAD) < 1f) continue
            landed.addRect(
                division(b.left, painter.width, i, count),
                b.top - 1f,
                division(b.left, painter.width, i + 1, count),
                b.bottom + 1f,
                Path.Direction.CW,
            )
            anyLanded = true
        }
        if (anyLanded) painter.drawMedia(to, mask = landed)

        for (i in 0 until count) {
            val local = stagger(t, i, count, STRIP_SPREAD)
            if (local <= 0f || local >= 1f) continue
            val dy = -(1f - Easing.outCubic(local)) * painter.height
            val strip = painter.path()
            strip.addRect(
                division(b.left, painter.width, i, count),
                b.top + dy - 1f,
                division(b.left, painter.width, i + 1, count),
                b.bottom + dy + 1f,
                Path.Direction.CW,
            )
            painter.drawMedia(to, dy = dy, mask = strip)
        }
    }

    // -- Motion -------------------------------------------------------------------------------

    /**
     * The new photo flies in from far away: it grows from a third of the slot to full size while
     * fading in, and the old photo eases forward a little behind it, as if the camera were moving
     * in.
     */
    private fun zoomIn(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        painter.drawMedia(from, scale = 1f + ZOOM_IN_PUSH * Easing.inOutSine(t))
        painter.drawMedia(
            to,
            alpha = Easing.outQuad((t * 2f).coerceAtMost(1f)),
            scale = ZOOM_IN_START + (1f - ZOOM_IN_START) * Easing.outCubic(t),
        )
    }

    /**
     * The old photo rushes past the viewer: it swells to 1.6× while fading out, uncovering the new
     * one, which settles back from slightly enlarged.
     */
    private fun zoomOut(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val e = Easing.inOutSine(t)
        painter.drawMedia(to, scale = 1f + ZOOM_OUT_SETTLE * (1f - Easing.outCubic(t)))
        painter.drawMedia(from, alpha = 1f - e, scale = 1f + (ZOOM_OUT_END - 1f) * e)
    }

    /**
     * The whole tile spins away to nothing, and the new one spins back out of nothing, one full
     * clockwise turn over the two. Whatever lies behind the slot shows for the moment in between.
     */
    private fun spin(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        if (t < 0.5f) {
            val e = Easing.inQuad(t * 2f)
            tile(painter, from, scale = 1f - e, rotation = SPIN_DEGREES * e)
        } else {
            val e = Easing.outQuad((t - 0.5f) * 2f)
            tile(painter, to, scale = e, rotation = -SPIN_DEGREES * (1f - e))
        }
    }

    /** The new photo drops in from above and bounces on the bottom edge before settling. */
    private fun bounceIn(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        painter.drawMedia(from)
        painter.drawMedia(to, dy = -(1f - Easing.outBounce(t)) * painter.height)
    }

    /** The new photo springs in from the right, overshoots and wobbles back into place. */
    private fun elastic(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        painter.drawMedia(from)
        painter.drawMedia(to, dx = (1f - Easing.outElastic(t)) * painter.width)
    }

    /**
     * The new photo swings into place about the slot's bottom-left corner, like a card turned
     * down onto the table, starting a quarter turn back, outside the slot to the left.
     */
    private fun roll(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val e = Easing.outBack(t, ROLL_OVERSHOOT)
        val b = painter.bounds
        painter.drawMedia(from)
        painter.drawMedia(to, rotation = -90f * (1f - e), pivotX = b.left, pivotY = b.bottom)
    }

    /**
     * The whole tile shrinks to nothing, then the new one grows from nothing. Whatever lies behind
     * the slot shows for the moment in between.
     */
    private fun shrinkGrow(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        if (t < 0.5f) {
            tile(painter, from, scale = 1f - Easing.inQuad(t * 2f), rotation = 0f)
        } else {
            tile(painter, to, scale = Easing.outQuad((t - 0.5f) * 2f), rotation = 0f)
        }
    }

    /** [media] as a whole tile, scaled and turned about the slot's centre; too small to see is skipped. */
    private fun tile(painter: SlotPainter, media: SlotMedia, scale: Float, rotation: Float) {
        if (scale <= MIN_VISIBLE_SCALE) return
        painter.withTile(painter.tileMatrix2d(scale = scale, rotation = rotation)) {
            painter.drawMedia(media)
        }
    }

    // -- 3D -----------------------------------------------------------------------------------

    /**
     * The tile turns over like a card: the old photo on the front for the first half turn, the new
     * one on the back for the second. The tile shrinks slightly away from the viewer mid-turn, which
     * is what sells it as a physical card rather than a squash.
     */
    private fun flip(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, horizontal: Boolean) {
        val e = Easing.inOutCubic(t)
        val angle = 180f * e
        val depth = sin(PI_F * e) * maxOf(painter.width, painter.height) * 0.25f
        val showingBack = angle > 90f
        val faceAngle = if (showingBack) angle - 180f else angle
        val matrix = if (horizontal) {
            painter.tileMatrix3d(rotateY = faceAngle, translateZ = depth)
        } else {
            painter.tileMatrix3d(rotateX = faceAngle, translateZ = depth)
        }
        painter.withTile(matrix) {
            painter.drawMedia(if (showingBack) to else from)
        }
    }

    /**
     * The slot is the front of a cube that turns a quarter: the old photo rolls away to the left
     * (or up, when not [horizontal]) and the new one comes round from the side, the two faces
     * joined along their shared edge, each darkening as it turns from the light.
     *
     * A real cube's silhouette is wider than its face mid-turn (√2 at 45°), and its near edge comes
     * towards the viewer, which would spill over the neighbouring slots. So the cube is pulled back
     * as it turns, by exactly enough to keep it inside the slot's box. With the camera D away and
     * faces of side s turned by φ, the outer edges stay inside when the pull-back is at least
     * `(sin φ + cos φ − 1)·D − (s/2)·(1 − |sin φ − cos φ|)`. Using `sin φ·cos φ` in place of
     * `1 − |sin φ − cos φ|` (it is `(1 − x²)/2` against `1 − x`, so never larger, and it has no kink
     * at 45°) gives a smooth pull-back that is still always enough, and is 0 at both ends. The near
     * edge's own limit, `(s/2)(sin φ + cos φ − 1)`, is always smaller with the camera three
     * slot-sizes back.
     */
    private fun cube(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, horizontal: Boolean) {
        val e = Easing.inOutCubic(t)
        val turn = 90f * e
        val s = sin(turn * DEG)
        val c = cos(turn * DEG)
        val half = (if (horizontal) painter.width else painter.height) / 2f
        val pullBack = ((s + c - 1f) * painter.cameraDistance - half * s * c).coerceAtLeast(0f)
        // Horizontally the old face's right side comes forward as it goes left (a negative turn);
        // vertically its top goes back as it goes up (positive). The new face is always a quarter
        // turn behind it.
        val fromAngle = if (horizontal) -turn else turn
        val toAngle = if (horizontal) 90f - turn else turn - 90f
        // The farther face first. Each face is also seen from behind for its last few degrees,
        // which only ever lies under the other face, so drawing that one second covers it.
        if (e < 0.5f) {
            cubeFace(painter, to, toAngle, horizontal, pullBack, half, CUBE_SHADE * c)
            cubeFace(painter, from, fromAngle, horizontal, pullBack, half, CUBE_SHADE * s)
        } else {
            cubeFace(painter, from, fromAngle, horizontal, pullBack, half, CUBE_SHADE * s)
            cubeFace(painter, to, toAngle, horizontal, pullBack, half, CUBE_SHADE * c)
        }
    }

    private fun cubeFace(
        painter: SlotPainter,
        media: SlotMedia,
        angle: Float,
        horizontal: Boolean,
        pullBack: Float,
        half: Float,
        shade: Float,
    ) {
        val matrix = if (horizontal) {
            painter.tileMatrix3d(rotateY = angle, translateZ = pullBack, axisZ = half)
        } else {
            painter.tileMatrix3d(rotateX = angle, translateZ = pullBack, axisZ = half)
        }
        painter.withTile(matrix) {
            painter.drawMedia(media)
            painter.fill(Color.BLACK, alpha = shade)
        }
    }

    /**
     * The old photo swings open like a door hinged on its left edge, turning away from the viewer
     * (so it shrinks into the slot rather than looming over the neighbours) and darkening as it
     * turns, until it is edge-on and gone. The new photo behind starts in the door's shadow and
     * brightens as the door opens.
     */
    private fun door(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val e = Easing.inOutSine(t)
        val swing = 90f * e
        painter.drawMedia(to)
        painter.fill(Color.BLACK, alpha = DOOR_ROOM_SHADE * (1f - e))
        // The camera looks straight down the hinge, so at 90° the door is exactly a line.
        painter.withTile(painter.tileMatrix3d(rotateY = swing, pivotX = painter.bounds.left)) {
            painter.drawMedia(from)
            painter.fill(Color.BLACK, alpha = DOOR_SHADE * sin(swing * DEG))
        }
    }

    // -- Blocks -------------------------------------------------------------------------------

    /**
     * Tetris: the new photo arrives as blocks (the slot's cells, or a small grid for a one-cell
     * slot), each carrying its own piece of the picture, dropping in from above the slot. The
     * bottom row lands first and the rows stack up from there, left to right along each row.
     * Blocks fall through the cells above their own, clipped to the slot.
     */
    private fun blockDrop(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia) {
        val b = painter.bounds
        val count = painter.blockCount()
        val block = painter.rect()
        var lastKey = 0f
        for (i in 0 until count) lastKey = maxOf(lastKey, dropOrder(painter.block(i, block), b))

        painter.drawMedia(from)
        val landed = painter.path()
        var landedCount = 0
        for (i in 0 until count) {
            val key = dropOrder(painter.block(i, block), b)
            if (blockProgress(t, key, lastKey, BLOCK_FALL) < 1f) continue
            landed.addRect(block, Path.Direction.CW)
            landedCount++
        }
        // Once all are down, the whole slot: the slot's rounded inside corners can reach a little
        // past the cells' blocks, and must not keep showing the old photo to the end.
        if (landedCount == count) {
            painter.drawMedia(to)
            return
        }
        if (landedCount > 0) painter.drawMedia(to, mask = landed)

        for (i in 0 until count) {
            val key = dropOrder(painter.block(i, block), b)
            val local = blockProgress(t, key, lastKey, BLOCK_FALL)
            if (local <= 0f || local >= 1f) continue
            // From resting with its bottom on the slot's top edge, accelerating like anything dropped.
            val dy = -(block.bottom - b.top) * (1f - local * local)
            val piece = painter.path()
            piece.addRect(block.left, block.top + dy, block.right, block.bottom + dy, Path.Direction.CW)
            painter.drawMedia(to, dy = dy, mask = piece)
        }
    }

    /** 0 for the bottom-left block, rising mostly by row and a little along each row. */
    private fun dropOrder(block: RectF, b: RectF): Float {
        val fromBottom = ((b.bottom - block.bottom) / b.height().coerceAtLeast(1f)).coerceAtLeast(0f)
        val fromLeft = ((block.left - b.left) / b.width().coerceAtLeast(1f)).coerceAtLeast(0f)
        return fromBottom * DROP_ROW_WEIGHT + fromLeft * (1f - DROP_ROW_WEIGHT)
    }

    /**
     * A block's 0..1 progress, given its place in the order ([key] out of [lastKey]): starts are
     * spread so the last block finishes at [BLOCK_END], each block taking [duration].
     */
    private fun blockProgress(t: Float, key: Float, lastKey: Float, duration: Float): Float {
        val start = if (lastKey > 0f) key / lastKey * (BLOCK_END - duration) else 0f
        return ((t - start) / duration).coerceIn(0f, 1f)
    }

    /**
     * The new photo builds up block by block (the slot's cells, or a small grid for a one-cell
     * slot) in a random order per change, each block popping out of its own centre with a little
     * overshoot.
     */
    private fun blockBuild(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, seed: Long) {
        val count = painter.blockCount()
        val block = painter.rect()
        painter.drawMedia(from)

        val built = painter.path()
        var builtCount = 0
        for (i in 0 until count) {
            if (buildProgress(t, i, count, seed) < 1f) continue
            built.addRect(painter.block(i, block), Path.Direction.CW)
            builtCount++
        }
        // As for the drop: once all are in, the whole slot.
        if (builtCount == count) {
            painter.drawMedia(to)
            return
        }
        if (builtCount > 0) painter.drawMedia(to, mask = built)

        // Popping blocks last, so one overshooting its cell lies over its settled neighbours.
        for (i in 0 until count) {
            val local = buildProgress(t, i, count, seed)
            if (local <= 0f || local >= 1f) continue
            val scale = Easing.outBack(local)
            if (scale <= MIN_VISIBLE_SCALE) continue
            painter.block(i, block)
            val cx = block.centerX()
            val cy = block.centerY()
            val halfWidth = block.width() / 2f * scale
            val halfHeight = block.height() / 2f * scale
            val piece = painter.path()
            piece.addRect(cx - halfWidth, cy - halfHeight, cx + halfWidth, cy + halfHeight, Path.Direction.CW)
            painter.drawMedia(to, scale = scale, pivotX = cx, pivotY = cy, mask = piece)
        }
    }

    /**
     * Block [index]'s 0..1 progress when the blocks pop in a seeded shuffle: its rank among all the
     * blocks' hashes spaces the starts evenly, which random start times alone would not.
     * Recomputing the others' hashes is cheaper than any array, and the count is capped.
     */
    private fun buildProgress(t: Float, index: Int, count: Int, seed: Long): Float {
        val key = unitHash(seed, SALT_BUILD + index)
        var rank = 0
        for (j in 0 until count) {
            val other = unitHash(seed, SALT_BUILD + j)
            if (other < key || (other == key && j < index)) rank++
        }
        return blockProgress(t, rank.toFloat(), (count - 1).toFloat(), BLOCK_POP)
    }

    // -- Effects ------------------------------------------------------------------------------

    /**
     * A corrupted signal: horizontal slices of the picture jump sideways by random amounts, in
     * steps like dropped frames, building up to a hard switch at the halfway point and dying away
     * after it. Around the switch some slices already (or still) show the other photo, and cyan and
     * magenta bars flash across, like a signal losing its colour sync.
     */
    private fun glitch(painter: SlotPainter, t: Float, from: SlotMedia, to: SlotMedia, seed: Long) {
        val before = t < 0.5f
        val shown = if (before) from else to
        val other = if (before) to else from
        painter.drawMedia(shown)

        val strength = sin(PI_F * t).let { it * it }
        if (strength < GLITCH_THRESHOLD) return
        val b = painter.bounds
        val step = (t * GLITCH_STEPS).toLong()
        val nearSwitch = abs(t - 0.5f) < GLITCH_SWAP_WINDOW
        val slices = GLITCH_MIN_SLICES + (unitHash(seed, glitchSalt(step, 0)) * (GLITCH_MAX_SLICES - GLITCH_MIN_SLICES + 1)).toInt()
        for (i in 1..slices) {
            val top = b.top + unitHash(seed, glitchSalt(step, 4 * i)) * b.height()
            val height = b.height() * (GLITCH_SLICE_MIN + GLITCH_SLICE_RANGE * unitHash(seed, glitchSalt(step, 4 * i + 1)))
            val shift = (unitHash(seed, glitchSalt(step, 4 * i + 2)) * 2f - 1f) * GLITCH_SHIFT * painter.width * strength
            val swapped = nearSwitch && unitHash(seed, glitchSalt(step, 4 * i + 3)) < 0.5f
            val mask = painter.path()
            mask.addRect(b.left - 1f, top, b.right + 1f, top + height, Path.Direction.CW)
            painter.drawMedia(if (swapped) other else shown, dx = shift, mask = mask)
        }

        val flash = 1f - abs(t - 0.5f) / GLITCH_FLASH_WINDOW
        if (flash <= 0f) return
        for (k in 0 until 2) {
            val top = b.top + unitHash(seed, glitchSalt(step, GLITCH_FLASH_SALT + 2 * k)) * b.height()
            val height = b.height() * (GLITCH_SLICE_MIN + GLITCH_SLICE_RANGE * unitHash(seed, glitchSalt(step, GLITCH_FLASH_SALT + 2 * k + 1)))
            val mask = painter.path()
            mask.addRect(b.left - 1f, top, b.right + 1f, top + height, Path.Direction.CW)
            painter.fill(if (k == 0) Color.CYAN else Color.MAGENTA, alpha = GLITCH_FLASH_ALPHA * flash, mask = mask)
        }
    }

    private fun glitchSalt(step: Long, index: Int): Long = SALT_GLITCH + step * 256L + index

    // -- Shared -------------------------------------------------------------------------------

    /**
     * Piece [index] of [count]'s own 0..1 progress, with the pieces' starts spread evenly over the
     * first [spread] of [t] and each taking the rest, so the last one finishes exactly at 1.
     */
    private fun stagger(t: Float, index: Int, count: Int, spread: Float): Float {
        val start = if (count > 1) spread * index / (count - 1) else 0f
        return ((t - start) / (1f - spread)).coerceIn(0f, 1f)
    }

    /**
     * Edge [index] of [count] equal parts of [start]..[start] + [length]. The two outer edges are
     * pushed a pixel past the slot, so a mask never has an edge exactly on the slot's own.
     * Neighbouring parts compute their shared edge with the same expression, so they meet exactly
     * and a mask made of them has no seams.
     */
    private fun division(start: Float, length: Float, index: Int, count: Int): Float = when (index) {
        0 -> start - 1f
        count -> start + length + 1f
        else -> start + length * index / count
    }

    /**
     * How many bands to cut [length] into: about eight along the slot's longer side, so bands are
     * a similar thickness in every slot, within a sensible range.
     */
    private fun bandCount(painter: SlotPainter, length: Float): Int {
        val longer = maxOf(painter.width, painter.height).coerceAtLeast(1f)
        return Math.round(BANDS_ALONG_LONGER_SIDE * length / longer).coerceIn(MIN_BANDS, MAX_BANDS)
    }

    /** How many squares of about [side] fit along [length], within 2..[MAX_GRID]; at most 64 a slot. */
    private fun gridCount(length: Float, side: Float): Int =
        Math.round(length / side.coerceAtLeast(1f)).coerceIn(2, MAX_GRID)

    private fun halfDiagonal(painter: SlotPainter): Float = hypot(painter.width, painter.height) / 2f

    /**
     * A 0..1 hash of [seed] and [salt] (SplitMix64's finaliser). [CollageTimeline.unitHash] does the
     * same job, but its varargs would allocate an array on every call of every frame.
     */
    private fun unitHash(seed: Long, salt: Long): Float {
        var h = seed + salt * GOLDEN_GAMMA
        h = (h xor (h ushr 30)) * MIX_1
        h = (h xor (h ushr 27)) * MIX_2
        h = h xor (h ushr 31)
        return (h ushr 40).toFloat() / (1L shl 24).toFloat()
    }

    private const val PI_F = 3.1415927f
    private const val TWO_PI = 6.2831855f
    private const val DEG = 0.017453292f

    /** Masks that grow to cover the slot end a little past it, so the far corner is surely covered. */
    private const val OVERSHOOT = 1.02f

    private const val DRIFT_DISTANCE = 0.08f
    private const val CLOCK_STEP_DEGREES = 45f

    private const val BANDS_ALONG_LONGER_SIDE = 8f
    private const val MIN_BANDS = 3
    private const val MAX_BANDS = 12
    private const val BLINDS_SPREAD = 0.3f
    private const val STRIP_SPREAD = 0.5f

    /** Grid patterns are capped at 8 × 8 = 64 squares. */
    private const val MAX_GRID = 8
    private const val CHECKER_SQUARES_ALONG_LONGER_SIDE = 6f

    /** Each checkerboard pass lasts this much of the transition; the two overlap a little. */
    private const val CHECKER_PASS = 0.55f
    private const val CHECKER_SWEEP = 0.4f
    private const val TILES_ALONG_LONGER_SIDE = 8f
    private const val TILE_POP = 0.25f

    private const val ZOOM_IN_START = 0.3f
    private const val ZOOM_IN_PUSH = 0.2f
    private const val ZOOM_OUT_END = 1.6f
    private const val ZOOM_OUT_SETTLE = 0.15f
    private const val SPIN_DEGREES = 180f
    private const val ROLL_OVERSHOOT = 1f
    private const val MIN_VISIBLE_SCALE = 0.002f

    private const val CUBE_SHADE = 0.45f
    private const val DOOR_SHADE = 0.4f
    private const val DOOR_ROOM_SHADE = 0.3f

    /** Block transitions finish a little early: see [blockDrop] for why the end is drawn whole. */
    private const val BLOCK_END = 0.96f
    private const val BLOCK_FALL = 0.4f
    private const val BLOCK_POP = 0.3f
    private const val DROP_ROW_WEIGHT = 0.85f

    private const val GLITCH_STEPS = 16f
    private const val GLITCH_THRESHOLD = 0.04f
    private const val GLITCH_MIN_SLICES = 3
    private const val GLITCH_MAX_SLICES = 7
    private const val GLITCH_SLICE_MIN = 0.03f
    private const val GLITCH_SLICE_RANGE = 0.12f
    private const val GLITCH_SHIFT = 0.18f
    private const val GLITCH_SWAP_WINDOW = 0.18f
    private const val GLITCH_FLASH_WINDOW = 0.14f
    private const val GLITCH_FLASH_ALPHA = 0.4f
    private const val GLITCH_FLASH_SALT = 200

    private const val SALT_DRIFT = 0x7A11_0001L
    private const val SALT_TILES = 0x7A11_1000L
    private const val SALT_BUILD = 0x7A11_2000L
    private const val SALT_GLITCH = 0x7A12_0000L

    private const val GOLDEN_GAMMA = -0x61C8_8646_80B5_83EBL
    private const val MIX_1 = -0x40A7_B892_E31B_1A47L
    private const val MIX_2 = -0x6B2F_B644_ECCE_EE15L
}

/** Easing curves, `t` in 0..1 → 0..1. */
object Easing {
    fun linear(t: Float): Float = t
    fun inQuad(t: Float): Float = t * t
    fun outQuad(t: Float): Float = 1f - (1f - t) * (1f - t)
    fun inCubic(t: Float): Float = t * t * t
    fun outCubic(t: Float): Float = 1f - (1f - t).let { it * it * it }
    fun inOutCubic(t: Float): Float =
        if (t < 0.5f) 4f * t * t * t else 1f - (-2f * t + 2f).let { it * it * it } / 2f
    fun inOutSine(t: Float): Float = (-(kotlin.math.cos(Math.PI * t) - 1) / 2).toFloat()

    /** Overshoots past 1 and settles back — a slide that lands with some weight. */
    fun outBack(t: Float, overshoot: Float = 1.70158f): Float {
        val c3 = overshoot + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + overshoot * u * u
    }

    /** A ball dropped onto the floor. */
    fun outBounce(t: Float): Float {
        val n1 = 7.5625f
        val d1 = 2.75f
        return when {
            t < 1f / d1 -> n1 * t * t
            t < 2f / d1 -> (t - 1.5f / d1).let { n1 * it * it + 0.75f }
            t < 2.5f / d1 -> (t - 2.25f / d1).let { n1 * it * it + 0.9375f }
            else -> (t - 2.625f / d1).let { n1 * it * it + 0.984375f }
        }
    }

    /** A spring released past its rest point. */
    fun outElastic(t: Float): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        val c4 = (2.0 * Math.PI / 3.0)
        return (Math.pow(2.0, -10.0 * t) * kotlin.math.sin((t * 10.0 - 0.75) * c4) + 1.0).toFloat()
    }
}
