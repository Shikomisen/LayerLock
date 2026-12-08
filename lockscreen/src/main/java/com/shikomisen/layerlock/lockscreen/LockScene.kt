package com.shikomisen.layerlock.lockscreen

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shikomisen.layerlock.canvas.PanelHit
import com.shikomisen.layerlock.canvas.PanelInteraction
import com.shikomisen.layerlock.canvas.PanelScroll
import com.shikomisen.layerlock.canvas.PanelTarget
import com.shikomisen.layerlock.canvas.Panels
import com.shikomisen.layerlock.canvas.SceneAssets
import com.shikomisen.layerlock.canvas.SceneSurface
import com.shikomisen.layerlock.canvas.WidgetDataSource
import com.shikomisen.layerlock.canvas.WidgetSnapshot
import com.shikomisen.layerlock.data.AppSettings
import com.shikomisen.layerlock.data.LayerLockGraph
import com.shikomisen.layerlock.scene.Scene
import com.shikomisen.layerlock.scene.ScenePresets
import com.shikomisen.layerlock.scene.ScreenTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/**
 * The lock scene itself, shared by the two ways it is shown: [LockScreenActivity] in front of the
 * keyguard, and [LockOverlayService]'s overlay above it. It draws the scene with live widgets, keeps
 * what the user does to it during one wake — expanded rows, swipes, scrolling, curtains — and turns
 * taps into actions. What depends on the window it sits in goes through [Host].
 *
 * One per wake: both hosts make a fresh one on every screen-on and [release] it on screen-off.
 */
internal class LockScene(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
) {

    /** What differs between the Activity and the overlay. */
    interface Host {
        /**
         * Steps aside after opening a notification or app: into it if the phone is already unlocked,
         * or to the system lock screen, which unlocks into it.
         */
        fun dismissScene()

        /** Whether [confirmOwner] can reveal hidden notification content here. */
        val canConfirmOwner: Boolean

        /** Has the system confirm the owner — face, fingerprint or PIN — then calls [onConfirmed]. */
        fun confirmOwner(onConfirmed: () -> Unit)

        /** Always-on: dims the held screen to [DIM_BRIGHTNESS], or hands brightness back. */
        fun setDimmed(dimmed: Boolean)
    }

    /**
     * Whether the keyguard has gone while the scene is still up (from the start, for a preview).
     * From then on the scene sits over an unlocked device and leaves on the next swipe.
     */
    var unlocked by mutableStateOf(false)

    /** Last touch on the scene, for the always-on dimming in [HoldScreenWhileLocked]. */
    var lastInteraction by mutableLongStateOf(SystemClock.uptimeMillis())

    private val keyguardManager = context.getSystemService(KeyguardManager::class.java)

    private val widgetDataSource = WidgetDataSource(context)

    private val assets = SceneAssets(context.applicationContext, scope)

    /** Touch state of the scene's panels: expanded rows, swipes, scrolling, seeking. */
    private var panels by mutableStateOf(PanelInteraction())

    /**
     * The user confirmed it is them through [Host.confirmOwner], so notification content may be shown
     * while the device itself stays locked. Lasts for this wake only.
     */
    private var ownerConfirmed by mutableStateOf(false)

    /** The composition's scope, which has the frame clock the curtain animation runs on. */
    private var uiScope: CoroutineScope? = null

    /** One curtain animation per panel, so a second tap mid-animation reverses it cleanly. */
    private val curtainJobs = HashMap<String, Job>()

    private val sceneFlow = LayerLockGraph.sceneRepository(context).activeScene(ScreenTarget.LOCK)
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val settingsFlow = LayerLockGraph.settingsRepository(context).settings
        .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    // Live, like the clock: battery, notifications and now-playing redraw the scene as they change.
    // Collected only while started, so a stopped scene holds no battery receiver.
    private val widgetsFlow = widgetDataSource.snapshots()
        .stateIn(scope, SharingStarted.WhileSubscribed(), widgetDataSource.current())

    init {
        // Panels the user closed stay closed across wakes: start them shut, without animating.
        scope.launch {
            val closed = LayerLockGraph.settingsRepository(context).snapshot().collapsedPanels
            panels = panels.copy(collapse = panels.collapse + closed.associateWith { 1f })
        }
    }

    /** Frees the scene's decoded bitmaps; with a new scene every wake, leaking them adds up fast. */
    fun release() = assets.release()

    @Composable
    fun Content() {
        uiScope = rememberCoroutineScope()
        val scene by sceneFlow.collectAsStateWithLifecycle()
        val settings by settingsFlow.collectAsStateWithLifecycle()
        val liveWidgets by widgetsFlow.collectAsStateWithLifecycle()
        val resolved = scene ?: remember { ScenePresets.blank("lock-placeholder", "LayerLock") }

        // Private notification content appears once the user has unlocked — by face, fingerprint or
        // anything else — exactly as the system lock screen reveals it, or once they have confirmed
        // it is them by tapping a notification (see [onPanelTap]).
        val deviceLocked by rememberDeviceLocked()
        val widgets = liveWidgets.copy(deviceUnlocked = unlocked || !deviceLocked || ownerConfirmed)

        // Pocket guard (OPEN-1). While the proximity sensor reads "near" every gesture detector is
        // detached outright rather than kept around and filtered, so fabric contact has nothing to
        // accumulate against and cannot unlock, open, clear or press anything.
        val covered by rememberScreenCovered()

        // A device with no secure lock is never "locked" in this sense, but the scene showing is
        // still what always-on is for. Once the owner has revealed their notifications the hold is
        // released, so revealed content cannot sit on a screen held on indefinitely.
        val alwaysOn = settings.lockScreenAlwaysOn && !unlocked && !ownerConfirmed
        val stillLocked = deviceLocked || !keyguardManager.isDeviceSecure
        HoldScreenWhileLocked(hold = alwaysOn && stillLocked && !covered)

        var viewSize by remember { mutableStateOf(IntSize.Zero) }
        val currentScene by rememberUpdatedState(resolved)
        val currentWidgets by rememberUpdatedState(widgets)

        // A swiped-away row stays off to the side until the listener confirms it is gone.
        LaunchedEffect(widgets.notifications) {
            if (panels.swipingId != null) panels = panels.copy(swipingId = null, swipeOffset = 0f)
        }

        val gestures = remember {
            object : LockSceneGestureHandler {
                override fun hitTest(position: Offset) = Panels.hitTest(
                    scene = currentScene,
                    viewWidth = viewSize.width.toFloat(),
                    viewHeight = viewSize.height.toFloat(),
                    viewX = position.x,
                    viewY = position.y,
                    widgets = currentWidgets,
                    timeMillis = System.currentTimeMillis(),
                    interaction = panels,
                )

                override fun onTap(hit: PanelHit?) = onPanelTap(hit, currentScene, currentWidgets)

                override fun onRowSwipe(hit: PanelHit, offset: Float) {
                    panels = panels.copy(swipingId = hit.target.id, swipeOffset = offset)
                }

                override fun onRowSwipeEnd(hit: PanelHit, offset: Float) {
                    val keys = when (val target = hit.target) {
                        is PanelTarget.Notification -> if (target.clearable) listOf(target.key) else emptyList()
                        is PanelTarget.AppGroup -> target.clearableKeys
                        else -> emptyList()
                    }
                    panels = if (abs(offset) > hit.slot.width() * SWIPE_DISMISS_FRACTION && keys.isNotEmpty()) {
                        NotificationMirror.dismiss(keys)
                        panels.copy(swipeOffset = hit.slot.width() * sign(offset))
                    } else {
                        panels.copy(swipingId = null, swipeOffset = 0f)
                    }
                }

                override fun onSeek(hit: PanelHit, boxX: Float) {
                    val layer = currentScene.layers.firstOrNull { it.id == hit.layerId } ?: return
                    panels = panels.copy(seekFraction = Panels.seekFraction(layer, boxX))
                }

                override fun onSeekEnd(hit: PanelHit, boxX: Float) {
                    onSeek(hit, boxX)
                    seekTo(panels.seekFraction, currentWidgets)
                    panels = panels.copy(seekFraction = null)
                }

                override fun onScroll(hit: PanelHit, deltaY: Float) {
                    val scroll = panels.scroll ?: return
                    val layer = currentScene.layers.firstOrNull { it.id == scroll.layerId } ?: return
                    val max = Panels.maxScroll(
                        layer = layer,
                        column = scroll.column,
                        widgets = currentWidgets,
                        timeMillis = System.currentTimeMillis(),
                        interaction = panels,
                    )
                    // Finger down → content down, as in any list.
                    panels = panels.copy(scroll = scroll.copy(offset = (scroll.offset - deltaY).coerceIn(0f, max)))
                }

                override fun onCancel() {
                    panels = panels.copy(swipingId = null, swipeOffset = 0f, seekFraction = null)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewSize = it }
                .then(if (covered) Modifier else Modifier.lockSceneGestures(gestures)),
        ) {
            SceneSurface(
                scene = resolved,
                assets = assets,
                modifier = Modifier.fillMaxSize(),
                widgets = widgets,
                // Nothing is visible against a pocket lining, so a covered wake falls back to the
                // poster frame instead of holding a live decoder. Passing the state rather than only
                // sampling it at create also covers the phone going into a pocket while the scene is
                // already up.
                playVideo = !covered,
                panels = panels,
            )

            UnlockHint(
                text = if (unlocked) "Swipe up from the bottom to open" else "Swipe up from the bottom to unlock",
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    /**
     * What a tap on the scene does.
     *
     * - A notification expands on the first tap and opens on the second. Opening sends the app's
     *   own tap action and then steps aside, so the user unlocks on the system lock screen as usual
     *   and lands in the app.
     * - An app group's row opens it to list its notifications, or closes it again; a notification
     *   listed inside an open group opens on the first tap — the group was the expansion.
     * - Either row, while its content is hidden because the device is locked, first asks the system
     *   to confirm the owner ([Host.confirmOwner]); once confirmed it expands with its content
     *   showing, and so does everything else until the screen next turns off.
     * - Media buttons act on the session the player is showing; a tap on the bar seeks there.
     * - "+ N more" opens that column as a scrollable list; "Show less" puts it back. Opening an app
     *   group that no longer fits does the same straight away, scrolled to the group, and closing
     *   the group closes that list again.
     * - A tap anywhere else collapses whatever is expanded and closes a scrolling list.
     */
    private fun onPanelTap(hit: PanelHit?, scene: Scene, widgets: WidgetSnapshot) {
        val target = hit?.target
        if (target == null) {
            panels = panels.copy(expandedId = null, expandedGroupId = null, scroll = null)
            return
        }
        when (target) {
            is PanelTarget.More -> panels = panels.copy(scroll = PanelScroll(hit.layerId, target.column), expandedId = null)
            is PanelTarget.Less -> panels = panels.copy(scroll = null, expandedId = null)
            is PanelTarget.ScrollArea -> Unit

            is PanelTarget.Notification -> when {
                // Inside an open group, or already expanded: open it.
                target.nested || panels.expandedId == target.id ->
                    if (NotificationMirror.open(context, target.key)) host.dismissScene()
                hiddenUntilConfirmed(widgets, listOf(target.key)) -> confirmOwnerThen { expand(target.id) }
                else -> expand(target.id)
            }

            is PanelTarget.AppGroup -> when {
                panels.expandedGroupId == target.id -> panels = Panels.closeAppGroup(panels)
                hiddenUntilConfirmed(widgets, target.keys) ->
                    confirmOwnerThen { expandGroup(scene, hit.layerId, target.id, widgets) }
                else -> expandGroup(scene, hit.layerId, target.id, widgets)
            }

            PanelTarget.Toggle -> toggleCurtain(hit.layerId)
            PanelTarget.OpenPlayer -> if (MediaMirror.NowPlayingControls.openApp(context)) host.dismissScene()

            PanelTarget.Previous -> MediaMirror.NowPlayingControls.previous()
            PanelTarget.PlayPause -> MediaMirror.NowPlayingControls.playPause()
            PanelTarget.Next -> MediaMirror.NowPlayingControls.next()
            PanelTarget.Progress -> {
                val layer = scene.layers.firstOrNull { it.id == hit.layerId }
                if (layer != null) seekTo(Panels.seekFraction(layer, hit.boxX), widgets)
            }
        }
    }

    private fun expand(id: String) {
        panels = panels.copy(expandedId = id)
    }

    /** Opens an app group — as a scrolling list straight away if it no longer fits its column. */
    private fun expandGroup(scene: Scene, layerId: String, id: String, widgets: WidgetSnapshot) {
        val layer = scene.layers.firstOrNull { it.id == layerId }
        panels = if (layer == null) {
            panels.copy(expandedGroupId = id)
        } else {
            Panels.openAppGroup(layer, id, widgets, System.currentTimeMillis(), panels)
        }
    }

    /**
     * Closes a panel like a curtain drawn to the left, or opens it again, and remembers which so the
     * next wake shows it the same way.
     */
    private fun toggleCurtain(layerId: String) {
        val from = panels.collapseOf(layerId)
        val closing = from < 0.5f
        val to = if (closing) 1f else 0f
        scope.launch {
            LayerLockGraph.settingsRepository(context).setPanelCollapsed(layerId, closing)
        }

        curtainJobs.remove(layerId)?.cancel()
        val animationScope = uiScope
        if (animationScope == null) {
            panels = panels.copy(collapse = panels.collapse + (layerId to to))
            return
        }
        curtainJobs[layerId] = animationScope.launch {
            animate(from, to, animationSpec = tween(CURTAIN_MS, easing = FastOutSlowInEasing)) { value, _ ->
                panels = panels.copy(collapse = panels.collapse + (layerId to value))
            }
        }
    }

    /** Whether any of [keys] is showing "Contents hidden" right now and the owner could reveal it. */
    private fun hiddenUntilConfirmed(widgets: WidgetSnapshot, keys: Collection<String>): Boolean =
        !widgets.deviceUnlocked &&
            widgets.notifications.any { it.key in keys && it.hideWhileLocked } &&
            host.canConfirmOwner

    private fun confirmOwnerThen(then: () -> Unit) {
        host.confirmOwner {
            ownerConfirmed = true
            then()
        }
    }

    private fun seekTo(fraction: Float?, widgets: WidgetSnapshot) {
        val duration = widgets.media?.durationMs ?: return
        if (fraction == null || duration <= 0) return
        MediaMirror.NowPlayingControls.seekTo((fraction * duration).toLong())
    }

    /**
     * The optional always-on lock scene ([AppSettings.lockScreenAlwaysOn]).
     *
     * While [hold] is true the screen is kept on, and dims after [DIM_AFTER_MS] without a touch; video
     * keeps playing while dimmed. The caller only holds while it is safe to: not once the device is
     * unlocked or trusted — an unlocked phone must never sit on a table indefinitely, so releasing
     * hands back to the system screen timeout, after which Android locks as usual — and not while the
     * proximity sensor reads covered, so a pocket never keeps the screen on (OPEN-1).
     */
    @Composable
    private fun HoldScreenWhileLocked(hold: Boolean) {
        val view = LocalView.current
        DisposableEffect(view, hold) {
            view.keepScreenOn = hold
            onDispose { view.keepScreenOn = false }
        }

        var dimmed by remember { mutableStateOf(false) }
        LaunchedEffect(hold, lastInteraction) {
            dimmed = false
            if (hold) {
                delay(DIM_AFTER_MS)
                dimmed = true
            }
        }
        DisposableEffect(dimmed) {
            host.setDimmed(dimmed)
            onDispose { }
        }
    }
}

/** Always-on: window brightness while dimmed, on the 0–1 scale of `screenBrightness`. */
internal const val DIM_BRIGHTNESS = 0.1f

/** Always-on: how long without a touch before the held screen dims. */
private const val DIM_AFTER_MS = 30_000L

/** How far a notification row has to be dragged sideways, as a share of its width, to clear it. */
private const val SWIPE_DISMISS_FRACTION = 0.35f

/** How long a panel's curtain takes to close or open. */
private const val CURTAIN_MS = 320

/**
 * Whether the device still needs authentication to get in — false once face, fingerprint or Smart
 * Lock has cleared it, even while the keyguard is still drawn, and false on a device with no secure
 * lock at all. Apps get no callback for that change, so it is polled while the scene is shown; the
 * scene goes on screen-off, so it never runs in the background.
 */
@Composable
private fun rememberDeviceLocked(): State<Boolean> {
    val context = LocalContext.current
    return produceState(initialValue = true) {
        val keyguardManager = context.getSystemService(KeyguardManager::class.java)
        while (isActive) {
            value = keyguardManager.isDeviceLocked
            delay(DEVICE_LOCKED_POLL_MS)
        }
    }
}

private const val DEVICE_LOCKED_POLL_MS = 1_000L

@Composable
private fun UnlockHint(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = Color.White.copy(alpha = 0.75f),
        )
    }
}
