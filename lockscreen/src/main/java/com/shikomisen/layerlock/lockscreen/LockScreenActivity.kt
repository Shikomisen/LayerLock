package com.shikomisen.layerlock.lockscreen

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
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
 * The custom lock-screen surface (§8 Phase 3).
 *
 * ## What this does and does not do
 *
 * This Activity draws *in front of* the keyguard using `setShowWhenLocked(true)` — the same public,
 * non-privileged mechanism an incoming-call screen uses. It is only ever the visual layer shown
 * *before* any unlock decision.
 *
 * It does not replace, weaken, or observe device security. It has no unlock gesture of its own: the
 * user leaves it with the system's bottom-edge gesture, as they would leave any app, and the system
 * lock screen underneath does all of the unlocking — Android's own PIN, pattern, password or
 * biometric prompt. This app never sees, stores, or handles any credential, never even asks for the
 * keyguard to be dismissed, and there is no code path here that could — which is exactly why the
 * older Device Admin "disable keyguard" plus `SYSTEM_ALERT_WINDOW` overlay approach is avoided
 * entirely (§3, §10). That combination is what credential-phishing malware uses, and Play reviews it
 * accordingly.
 *
 * ## Pocket suppression (OPEN-1)
 *
 * Opening a notification hands over to the system lock screen too, so a tap fired by accident is not
 * a harmless misread: subsequent blind contact can reach the OS keypad as wrong attempts and trip a
 * real lockout. Every gesture is therefore gated on [rememberScreenCovered] (see
 * [lockSceneGestures]). The system's own bottom-edge gesture is outside any app's reach, exactly as
 * it is on the stock lock screen.
 *
 * That gate is about *what the user is taken to be asking for*, and changes nothing above: the
 * handoff and `setShowWhenLocked` are untouched, and a device with no proximity sensor behaves
 * exactly as it did before.
 *
 * ## Lifetime around the unlock (OPEN-4)
 *
 * `noHistory` alone does not end this Activity on time: a stop caused by the screen going to sleep is
 * not navigation, so the instance used to survive as the top task and be resumed over the *unlocked*
 * device after the next face unlock. A full-screen `showWhenLocked` window there hides the status bar
 * and is reported to SystemUI as occluding the keyguard, which flips the launcher's gestures into
 * their locked mode — swipe-up only goes home, no recents or quick-switch. So it finishes on
 * screen-off, and [LockScreenService] creates a fresh instance on every wake that finds the keyguard
 * locked.
 *
 * The keyguard can still go away while the scene is up: Nothing OS's SystemUI unlocks on a face match
 * while the keyguard is occluded, whatever the bypass setting. Rather than vanishing underneath that
 * exit, the scene stays up as an ordinary Activity ([stayAfterUnlock]) until the user leaves it, so
 * the unlocked phone opens with one bottom-edge swipe from the scene the user was looking at.
 */
class LockScreenActivity : ComponentActivity() {

    private val widgetDataSource by lazy { WidgetDataSource(this) }

    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }

    private var assets: SceneAssets? = null

    /** Opened from Settings to look at the scene: an ordinary Activity, never a lock surface. */
    private val isPreview by lazy { intent.getBooleanExtra(EXTRA_PREVIEW, false) }

    /**
     * Whether the keyguard has gone while the scene is still up (from the start, for a preview).
     * From then on this is an ordinary Activity over an unlocked device that leaves on the next swipe.
     */
    private var unlocked by mutableStateOf(false)

    /** Last touch on this window, for the always-on dimming in [HoldScreenWhileLocked]. */
    private var lastInteraction by mutableLongStateOf(SystemClock.uptimeMillis())

    /** Touch state of the scene's panels: expanded rows, swipes, scrolling, seeking. */
    private var panels by mutableStateOf(PanelInteraction())

    /**
     * The user confirmed it is them through [OwnerCheck], so notification content may be shown while
     * the device itself stays locked. Lives as long as this Activity — which finishes on screen-off,
     * so the next wake starts hidden again.
     */
    private var ownerConfirmed by mutableStateOf(false)

    /** The composition's scope, which has the frame clock the curtain animation runs on. */
    private var uiScope: CoroutineScope? = null

    /** One curtain animation per panel, so a second tap mid-animation reverses it cleanly. */
    private val curtainJobs = HashMap<String, Job>()

    private val insetsController by lazy { WindowCompat.getInsetsController(window, window.decorView) }

    /** Where the swipe [followStatusBarSwipe] is following began, or NaN when there is none. */
    private var statusBarSwipeFromY = Float.NaN

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> finish()
                // Unlocked by any route — face, fingerprint, Smart Lock.
                Intent.ACTION_USER_PRESENT -> stayAfterUnlock()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (isPreview || !keyguardManager.isKeyguardLocked) {
            // A preview, or the service's start lost the race against a fast face unlock: either way
            // there is no keyguard to draw in front of, so never become a lock-screen window at all.
            stayAfterUnlock()
        } else {
            setShowWhenLockedCompat(true)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideStatusBarUntilSwiped()
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
        )

        // Held as a field so onDestroy can free it. This Activity is recreated on every screen-on
        // (it finishes on screen-off, see [screenReceiver]), so leaking a scene's worth of decoded
        // bitmaps per wake adds up fast.
        val assets = SceneAssets(applicationContext, lifecycleScope).also { this.assets = it }
        val sceneFlow = LayerLockGraph.sceneRepository(this).activeScene(ScreenTarget.LOCK)
            .stateIn(lifecycleScope, SharingStarted.Eagerly, null)
        val settingsFlow = LayerLockGraph.settingsRepository(this).settings
            .stateIn(lifecycleScope, SharingStarted.Eagerly, AppSettings())
        // Live, like the clock: battery, notifications and now-playing redraw the scene as they
        // change. Collected only while started, so a stopped scene holds no battery receiver.
        val widgetsFlow = widgetDataSource.snapshots()
            .stateIn(lifecycleScope, SharingStarted.WhileSubscribed(), widgetDataSource.current())

        // Panels the user closed stay closed across wakes: start them shut, without animating.
        lifecycleScope.launch {
            val closed = LayerLockGraph.settingsRepository(this@LockScreenActivity).snapshot().collapsedPanels
            panels = panels.copy(collapse = panels.collapse + closed.associateWith { 1f })
        }

        setContent {
            uiScope = rememberCoroutineScope()
            val scene by sceneFlow.collectAsStateWithLifecycle()
            val settings by settingsFlow.collectAsStateWithLifecycle()
            val liveWidgets by widgetsFlow.collectAsStateWithLifecycle()
            val resolved = scene ?: remember { ScenePresets.blank("lock-placeholder", "LayerLock") }

            // Private notification content appears once the user has unlocked — by face,
            // fingerprint or anything else — exactly as the system lock screen reveals it, or once
            // they have confirmed it is them by tapping a notification (see [onPanelTap]).
            val deviceLocked by rememberDeviceLocked()
            val widgets = liveWidgets.copy(deviceUnlocked = unlocked || !deviceLocked || ownerConfirmed)

            // Pocket guard (OPEN-1). While the proximity sensor reads "near" every gesture detector
            // is detached outright rather than kept around and filtered, so fabric contact has
            // nothing to accumulate against and cannot unlock, open, clear or press anything.
            val covered by rememberScreenCovered()

            // A device with no secure lock is never "locked" in this sense, but the scene showing
            // is still what always-on is for. Once the owner has revealed their notifications the
            // hold is released, so revealed content cannot sit on a screen held on indefinitely.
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
                    // Nothing is visible against a pocket lining, so a covered wake falls back to
                    // the poster frame instead of holding a live decoder. Passing the state rather
                    // than only sampling it at create also covers the phone going into a pocket
                    // while the scene is already up.
                    playVideo = !covered,
                    panels = panels,
                )

                UnlockHint(
                    text = if (unlocked) "Swipe up from the bottom to open" else "Swipe up from the bottom to unlock",
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // The keyguard can go between onCreate and here, before USER_PRESENT has been delivered.
        if (!keyguardManager.isKeyguardLocked) stayAfterUnlock()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastInteraction = SystemClock.uptimeMillis()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        followStatusBarSwipe(event)
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        assets?.release()
        assets = null
        super.onDestroy()
    }

    /**
     * The scene owns the top of the screen: the status bar is hidden, and a swipe down from the top
     * edge brings the real one — time, signal, battery — back for [STATUS_BAR_SHOWN_MS] before it
     * tucks away again. A second swipe, on the bar, pulls the shade down as it does anywhere else.
     * Only the status bar: the navigation bar stays, since its bottom-edge gesture is how the user
     * leaves.
     *
     * Two Nothing OS quirks while this window occludes the keyguard decide how:
     * - A bar the system reveals *transiently* — the theme's legacy fullscreen flag, or
     *   `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` — is drawn as an empty grey strip.
     * - Under [WindowInsetsControllerCompat.BEHAVIOR_DEFAULT] the bar is drawn in full, but the same
     *   swipe also pulls the whole notification shade down over the scene.
     *
     * So the swipe stays transient, which keeps the shade where it is, and [followStatusBarSwipe]
     * answers it by showing the bar properly: that ends the transient reveal, and a bar shown that
     * way is drawn in full.
     */
    private fun hideStatusBarUntilSwiped() {
        val controller = insetsController
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())

        val hideAgain = Runnable { controller.hide(WindowInsetsCompat.Type.statusBars()) }
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, insets ->
            if (insets.isVisible(WindowInsetsCompat.Type.statusBars())) {
                view.removeCallbacks(hideAgain)
                view.postDelayed(hideAgain, STATUS_BAR_SHOWN_MS)
            }
            ViewCompat.onApplyWindowInsets(view, insets)
        }
    }

    /**
     * Shows the status bar for a swipe down that starts on the top edge, where the hidden bar would
     * be. The swipe also goes on to the scene as usual.
     */
    private fun followStatusBarSwipe(event: MotionEvent) {
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val edge = ViewCompat.getRootWindowInsets(window.decorView)
                    ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())?.top
                    ?.takeIf { it > 0 }?.toFloat()
                    ?: (STATUS_BAR_EDGE_DP * density)
                statusBarSwipeFromY = if (event.y <= edge) event.y else Float.NaN
            }
            // Any comparison with NaN is false, so this is a no-op while no swipe is being followed.
            MotionEvent.ACTION_MOVE -> if (event.y - statusBarSwipeFromY > STATUS_BAR_SWIPE_DP * density) {
                statusBarSwipeFromY = Float.NaN
                insetsController.show(WindowInsetsCompat.Type.statusBars())
            }
        }
    }

    private fun setShowWhenLockedCompat(show: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(show)
        } else {
            @Suppress("DEPRECATION")
            val flag = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            if (show) window.addFlags(flag) else window.clearFlags(flag)
        }
    }

    /**
     * Keeps the scene up after the keyguard has gone, until the user leaves it (OPEN-4).
     *
     * The window stops being a lock-screen surface first. Dropping `showWhenLocked` means the window
     * manager no longer reports it as occluding a keyguard that is not there, and the scene stays as
     * the Activity the keyguard's exit reveals instead of finishing underneath it — the moment SystemUI
     * kept logging "Keyguard exit without a corresponding app to show".
     *
     * Nothing holds the screen on from here ([HoldScreenWhileLocked] releases on [unlocked]), so an
     * unlocked phone left alone times out on the system setting and Android locks it as usual.
     */
    private fun stayAfterUnlock() {
        if (unlocked) return
        unlocked = true
        setShowWhenLockedCompat(false)
    }

    /**
     * Steps aside after opening a notification: into the app if the phone is already unlocked, or to
     * the system lock screen, which unlocks into it.
     *
     * This used to call [KeyguardManager.requestDismissKeyguard] and stay on screen while the OS
     * authenticated, which kept this window occluding the keyguard at the moment it unlocked — the
     * state Nothing OS's Android 17 SystemUI can get stuck in. Finishing instead means the unlock
     * always happens on the system's own lock screen with nothing in front of it, and this window
     * never registers an unlock intent of its own.
     */
    private fun dismissScene() {
        finish()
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
     *   to confirm the owner ([OwnerCheck] — face, fingerprint or PIN); once confirmed it expands
     *   with its content showing, and so does everything else until the screen next turns off.
     * - Media buttons act on the session the player is showing; a tap on the bar seeks there.
     * - "+ N more" opens that column as a scrollable list; "Show less" puts it back.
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
                    if (NotificationMirror.open(this, target.key)) dismissScene()
                hiddenUntilConfirmed(widgets, listOf(target.key)) -> confirmOwnerThen { expand(target.id) }
                else -> expand(target.id)
            }

            is PanelTarget.AppGroup -> when {
                panels.expandedGroupId == target.id -> panels = panels.copy(expandedGroupId = null)
                hiddenUntilConfirmed(widgets, target.keys) -> confirmOwnerThen { expandGroup(target.id) }
                else -> expandGroup(target.id)
            }

            PanelTarget.Toggle -> toggleCurtain(hit.layerId)
            PanelTarget.OpenPlayer -> if (MediaMirror.NowPlayingControls.openApp(this)) dismissScene()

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

    private fun expandGroup(id: String) {
        panels = panels.copy(expandedGroupId = id)
    }

    /**
     * Closes a panel like a curtain drawn to the left, or opens it again, and remembers which so the
     * next wake shows it the same way.
     */
    private fun toggleCurtain(layerId: String) {
        val from = panels.collapseOf(layerId)
        val closing = from < 0.5f
        val to = if (closing) 1f else 0f
        lifecycleScope.launch {
            LayerLockGraph.settingsRepository(this@LockScreenActivity).setPanelCollapsed(layerId, closing)
        }

        curtainJobs.remove(layerId)?.cancel()
        val scope = uiScope
        if (scope == null) {
            panels = panels.copy(collapse = panels.collapse + (layerId to to))
            return
        }
        curtainJobs[layerId] = scope.launch {
            animate(from, to, animationSpec = tween(CURTAIN_MS, easing = FastOutSlowInEasing)) { value, _ ->
                panels = panels.copy(collapse = panels.collapse + (layerId to value))
            }
        }
    }

    /** Whether any of [keys] is showing "Contents hidden" right now and the owner could reveal it. */
    private fun hiddenUntilConfirmed(widgets: WidgetSnapshot, keys: Collection<String>): Boolean =
        !widgets.deviceUnlocked &&
            widgets.notifications.any { it.key in keys && it.hideWhileLocked } &&
            OwnerCheck.isAvailable(this)

    private fun confirmOwnerThen(then: () -> Unit) {
        OwnerCheck.request(this) {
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
            window.attributes = window.attributes.apply {
                screenBrightness = if (dimmed) {
                    DIM_BRIGHTNESS
                } else {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
            onDispose { }
        }
    }

    companion object {

        private const val EXTRA_PREVIEW = "com.shikomisen.layerlock.lockscreen.PREVIEW"

        /** Always-on: how long without a touch before the held screen dims. */
        private const val DIM_AFTER_MS = 30_000L

        /** Always-on: window brightness while dimmed, on the 0–1 scale of `screenBrightness`. */
        private const val DIM_BRIGHTNESS = 0.1f

        fun intent(context: Context): Intent =
            Intent(context, LockScreenActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )

        /** Opens the lock scene from inside the app, as an ordinary screen that a swipe closes. */
        fun previewIntent(context: Context): Intent = intent(context).putExtra(EXTRA_PREVIEW, true)
    }
}

/**
 * Whether the device still needs authentication to get in — false once face, fingerprint or Smart
 * Lock has cleared it, even while the keyguard is still drawn, and false on a device with no secure
 * lock at all. Apps get no callback for that change, so it is polled while the scene is shown; the
 * Activity finishes on screen-off, so it never runs in the background.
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

/** How far a notification row has to be dragged sideways, as a share of its width, to clear it. */
private const val SWIPE_DISMISS_FRACTION = 0.35f

/** How long a panel's curtain takes to close or open. */
private const val CURTAIN_MS = 320

/** How long the status bar stays after a swipe down brings it over the scene. */
private const val STATUS_BAR_SHOWN_MS = 4_000L

/** How far down a swipe has to start to count as coming from the top edge, if the bar's height is unknown. */
private const val STATUS_BAR_EDGE_DP = 48f

/** How far a swipe from the top edge has to travel to bring the status bar. */
private const val STATUS_BAR_SWIPE_DP = 32f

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
