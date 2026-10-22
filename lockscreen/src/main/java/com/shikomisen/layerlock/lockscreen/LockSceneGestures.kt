package com.shikomisen.layerlock.lockscreen

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import com.shikomisen.layerlock.canvas.PanelHit
import com.shikomisen.layerlock.canvas.PanelTarget
import kotlin.math.abs

/** What the lock scene does with each kind of gesture. Distances are in the hit panel's own px. */
internal interface LockSceneGestureHandler {
    /** The panel slot under a touch, or null for the scene itself. */
    fun hitTest(position: Offset): PanelHit?

    fun onTap(hit: PanelHit?)

    fun onRowSwipe(hit: PanelHit, offset: Float)

    fun onRowSwipeEnd(hit: PanelHit, offset: Float)

    fun onSeek(hit: PanelHit, boxX: Float)

    fun onSeekEnd(hit: PanelHit, boxX: Float)

    /** A vertical drag inside a scrolling column; [deltaY] is how far the finger moved down. */
    fun onScroll(hit: PanelHit, deltaY: Float)

    /** The gesture was taken away mid-drag: drop any half-swiped row or scrub without acting on it. */
    fun onCancel()
}

/**
 * Every touch on the lock scene, routed by where it starts and which way it first moves.
 *
 * One detector rather than several stacked ones, because they would compete for the same pointer:
 * - a tap → [LockSceneGestureHandler.onTap] (expand a row, open it, press a media button);
 * - a sideways drag that starts on a notification row → swipe that row away;
 * - any drag that starts on the progress bar → scrub;
 * - a vertical drag inside a notification column opened as a scrollable list → scroll it;
 * - anything else → nothing.
 *
 * There is deliberately no unlock swipe. Leaving the lock scene is the system's own bottom-edge
 * gesture, the same one that leaves any app: it goes to the system lock screen to unlock, or straight
 * home once the user has already unlocked. An in-app swipe could only ever be a worse copy — an upward
 * drag from mid-screen is far more often a stray thumb than a request to leave, and in a pocket
 * (OPEN-1) contact anywhere on the glass must not count as one.
 *
 * The caller detaches this entirely while the proximity sensor reads covered, so none of it is
 * reachable from a pocket.
 */
internal fun Modifier.lockSceneGestures(handler: LockSceneGestureHandler): Modifier = pointerInput(handler) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val hit = handler.hitTest(down.position)
        val slop = viewConfiguration.touchSlop
        var mode = Mode.UNDECIDED
        var travel = Offset.Zero
        var lifted = false
        var scrolled = 0f

        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                lifted = true
                when (mode) {
                    Mode.UNDECIDED -> handler.onTap(hit)
                    Mode.ROW_SWIPE -> hit?.let { handler.onRowSwipeEnd(it, travel.x / it.viewPxPerBoxPx) }
                    Mode.SEEK -> hit?.let { handler.onSeekEnd(it, it.boxX + travel.x / it.viewPxPerBoxPx) }
                    Mode.SCROLL, Mode.IGNORED -> Unit
                }
                break
            }

            travel += change.positionChange()
            if (mode == Mode.UNDECIDED && travel.getDistance() > slop) {
                val target = hit?.target
                mode = when {
                    target is PanelTarget.Progress -> Mode.SEEK
                    hit?.scrollColumn != null && abs(travel.y) >= abs(travel.x) -> Mode.SCROLL
                    (target is PanelTarget.Notification || target is PanelTarget.AppGroup) &&
                        abs(travel.x) > abs(travel.y) -> Mode.ROW_SWIPE
                    else -> Mode.IGNORED
                }
            }

            when (mode) {
                Mode.ROW_SWIPE -> hit?.let {
                    handler.onRowSwipe(it, travel.x / it.viewPxPerBoxPx)
                    change.consume()
                }

                Mode.SEEK -> hit?.let {
                    handler.onSeek(it, it.boxX + travel.x / it.viewPxPerBoxPx)
                    change.consume()
                }

                Mode.SCROLL -> hit?.let {
                    // Incremental, so the column follows the finger from wherever the drag began.
                    val total = travel.y / it.viewPxPerBoxPx
                    handler.onScroll(it, total - scrolled)
                    scrolled = total
                    change.consume()
                }

                Mode.UNDECIDED, Mode.IGNORED -> Unit
            }
        }

        // A gesture that ended without a lift must not leave a row half swiped or a scrub half done.
        if (!lifted && (mode == Mode.ROW_SWIPE || mode == Mode.SEEK)) handler.onCancel()
    }
}

private enum class Mode { UNDECIDED, ROW_SWIPE, SEEK, SCROLL, IGNORED }
