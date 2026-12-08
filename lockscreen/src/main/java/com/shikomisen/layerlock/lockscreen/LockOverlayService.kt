package com.shikomisen.layerlock.lockscreen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.shikomisen.layerlock.data.LayerLockGraph
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * PROTOTYPE (OPEN-4): the lock scene as an accessibility overlay drawn *above* the keyguard, instead
 * of [LockScreenActivity] occluding it.
 *
 * Nothing OS's SystemUI can get stuck — an empty grey status bar, no recents or quick switch — when
 * face unlock completes while a `showWhenLocked` Activity occludes the keyguard (docs/ISSUES.md,
 * OPEN-4). An accessibility overlay is a window over the keyguard, not an Activity in front of it, so
 * the keyguard is never occluded: face unlock, fingerprint and the status bar behave exactly as on the
 * stock lock screen underneath, and the scene stays on top until the user swipes up from the bottom.
 *
 * While this service is switched on in Settings > Accessibility, [LockScreenService] leaves each wake
 * to it instead of starting [LockScreenActivity].
 */
class LockOverlayService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    private val scope = MainScope()

    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }

    /** The app's own on/off switch for the lock scene, which this service follows like [LockScreenService]. */
    private val lockScreenEnabled by lazy {
        LayerLockGraph.settingsRepository(this).settings
            .map { it.lockScreenEnabled }
            .stateIn(scope, SharingStarted.Eagerly, false)
    }

    private var overlay: LockOverlay? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> showOnceLocked()
                Intent.ACTION_SCREEN_OFF -> {
                    handler.removeCallbacksAndMessages(null)
                    hide()
                }
                // Unlocked underneath by any route — face, fingerprint, Smart Lock. The scene stays
                // until the user swipes it away.
                Intent.ACTION_USER_PRESENT -> overlay?.onUnlocked()
            }
        }
    }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }

    /** Steps aside for a call — ringing, in a call, or a VoIP call — whose screen would open underneath. */
    private val callListener by lazy {
        AudioManager.OnModeChangedListener { mode -> if (mode != AudioManager.MODE_NORMAL) hide() }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        lockScreenEnabled.value // Starts following the setting before the first wake needs it.
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.addOnModeChangedListener(mainExecutor, callListener)
        }
    }

    /**
     * Steps aside for anything else that comes up over the lock screen — an alarm, the camera, a call
     * screen — which would otherwise open underneath the scene. While the keyguard is up, the only
     * windows that can come to the front are SystemUI's own and those allowed to show over it.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || overlay == null) return
        val source = event.packageName?.toString() ?: return
        if (source == packageName || source == SYSTEM_UI_PACKAGE) return
        if (keyguardManager.isKeyguardLocked) hide()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.removeOnModeChangedListener(callListener)
        }
        hide()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        hide()
        scope.cancel()
        super.onDestroy()
    }

    /** Waits briefly for the keyguard, as [LockScreenService] does: `SCREEN_ON` can arrive first. */
    private fun showOnceLocked(attempt: Int = 0) {
        if (!lockScreenEnabled.value) return
        // A call woke the screen: its own screen is what the user needs.
        if (audioManager.mode != AudioManager.MODE_NORMAL) return
        if (keyguardManager.isKeyguardLocked) {
            show()
            return
        }
        if (attempt < KEYGUARD_ATTEMPTS) {
            handler.postDelayed({ showOnceLocked(attempt + 1) }, KEYGUARD_RETRY_MS)
        }
    }

    private fun show() {
        if (overlay != null) return
        val next = LockOverlay(this, onDone = ::hide)
        overlay = next
        // A refused window leaves the stock keyguard showing, which is still a working lock screen.
        runCatching { next.attach() }.onFailure { hide() }
    }

    private fun hide() {
        overlay?.detach()
        overlay = null
    }

    companion object {
        /** Whether the overlay is handling wakes, so [LockScreenService] must not start the Activity too. */
        @Volatile
        var connected = false
            private set

        private const val KEYGUARD_ATTEMPTS = 10
        private const val KEYGUARD_RETRY_MS = 150L

        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }
}

/**
 * One showing of the scene: the overlay window, and the lifecycle a [ComposeView] needs outside an
 * Activity. Used once — attached on wake, detached for good when the user leaves or the screen goes
 * off ([onDone]).
 */
private class LockOverlay(
    private val service: AccessibilityService,
    private val onDone: () -> Unit,
) : SavedStateRegistryOwner, LockScene.Host {

    private val lifecycleRegistry = LifecycleRegistry(this)

    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    // From the service's own context, so the window manager adds the overlay with its token.
    private val windowManager = service.getSystemService(WindowManager::class.java)

    private val keyguardManager = service.getSystemService(KeyguardManager::class.java)

    private val handler = Handler(Looper.getMainLooper())

    private val params = layoutParams()

    private val lockScene = LockScene(context = service, scope = lifecycleScope, host = this)

    private var root: OverlayFrame? = null

    private var content: ComposeView? = null

    /** Whether the window currently starts below the status bar, uncovering it ([showStatusBar]). */
    private var statusBarShown = false

    fun attach() {
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED

        val scene = ComposeView(service).apply { setContent { lockScene.Content() } }
        val frame = OverlayFrame(
            context = service,
            topEdge = ::statusBarHeight,
            bottomEdge = ::bottomGestureHeight,
            onTouch = { lockScene.lastInteraction = SystemClock.uptimeMillis() },
            onSwipeUp = onDone,
            onSwipeDown = ::showStatusBar,
            // A swipe up the system claimed is the user leaving, and once the phone is unlocked
            // underneath any system gesture is: the scene must never stay over a phone that has
            // gone home or back beneath it.
            onSystemGesture = { fromBottomEdge ->
                if (fromBottomEdge || !keyguardManager.isKeyguardLocked) onDone()
            },
            // With the status bar uncovered, a touch outside the window is one on the bar: most likely
            // the shade being pulled down, which opens underneath this window. Step aside for it.
            onOutsideTouch = { if (statusBarShown) onDone() },
        ).apply {
            setViewTreeLifecycleOwner(this@LockOverlay)
            setViewTreeSavedStateRegistryOwner(this@LockOverlay)
            addView(scene)
        }
        root = frame
        content = scene
        windowManager.addView(frame, params)
    }

    fun detach() {
        handler.removeCallbacksAndMessages(null)
        root?.let { runCatching { windowManager.removeViewImmediate(it) } }
        root = null
        content = null
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        lockScene.release()
    }

    fun onUnlocked() {
        lockScene.unlocked = true
    }

    override fun dismissScene() = onDone()

    override val canConfirmOwner: Boolean get() = keyguardManager.isDeviceSecure

    /**
     * Steps aside for good, so the owner unlocks on the system lock screen underneath — face,
     * fingerprint or PIN, all the system's own. [OwnerCheck]'s prompt cannot be used here: SystemUI
     * draws it below this window. [onConfirmed] is never called.
     *
     * The scene used to come back once the device unlocked, but an unlock there usually goes straight
     * into the phone — face unlock that skips the lock screen, or a notification opened from it — and
     * the scene then covered whatever the user had just opened.
     */
    override fun confirmOwner(onConfirmed: () -> Unit) = onDone()

    override fun setDimmed(dimmed: Boolean) {
        params.screenBrightness = if (dimmed) DIM_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        updateLayout()
    }

    /**
     * Uncovers the status bar for [STATUS_BAR_SHOWN_MS] after a swipe down from the top edge, matching
     * [LockScreenActivity]. The window shrinks to start below the bar while the scene inside keeps its
     * full-screen size and position, so nothing in it moves. The bar underneath is the keyguard's own,
     * or the app's once the phone has unlocked.
     */
    private fun showStatusBar() {
        val frame = root ?: return
        val scene = content ?: return
        handler.removeCallbacks(coverStatusBar)
        handler.postDelayed(coverStatusBar, STATUS_BAR_SHOWN_MS)
        if (statusBarShown) return
        val bar = statusBarHeight()

        statusBarShown = true
        scene.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, frame.height)
        scene.translationY = -bar.toFloat()
        params.y = bar
        params.height = frame.height - bar
        updateLayout()
    }

    private val coverStatusBar = Runnable {
        if (!statusBarShown) return@Runnable
        statusBarShown = false
        content?.apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            translationY = 0f
        }
        params.y = 0
        params.height = WindowManager.LayoutParams.MATCH_PARENT
        updateLayout()
    }

    /**
     * The status bar's height. This window sits above the system bars, so its own insets leave them
     * out; the window metrics give them as an app window would see them.
     */
    private fun statusBarHeight(): Int {
        val fromMetrics = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        } else {
            0
        }
        return fromMetrics.takeIf { it > 0 } ?: (STATUS_BAR_EDGE_DP * service.resources.displayMetrics.density).toInt()
    }

    /** The bottom gesture area's height, read the same way as [statusBarHeight]. */
    private fun bottomGestureHeight(): Int {
        val fromMetrics = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.windowInsets
                .getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom
        } else {
            0
        }
        // Never thinner than BOTTOM_EDGE_DP: a swipe that starts just above a thin gesture strip is
        // still the user reaching for the bottom.
        return maxOf(fromMetrics, (BOTTOM_EDGE_DP * service.resources.displayMetrics.density).toInt())
    }

    private fun updateLayout() {
        // Before the window is added, or after it has gone, there is nothing to update.
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    /** Full screen over everything, the status and navigation bars included. */
    private fun layoutParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        // Not focusable: keys and the keyboard stay with the keyguard underneath. Watching outside
        // touches, which only happen while [showStatusBar] has uncovered the bar.
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.OPAQUE,
    ).apply {
        title = "LayerLock lock scene"
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private companion object {
        /** The least height of the bottom edge a swipe up has to start from. */
        const val BOTTOM_EDGE_DP = 32f
    }
}

/**
 * The overlay's root. Watches every touch on its way to the scene for the edge swipes the window
 * handles itself — up from the bottom to leave, down from the top for the status bar — for a gesture
 * the system takes over ([onSystemGesture]), and for a touch outside the window.
 */
private class OverlayFrame(
    context: Context,
    private val topEdge: () -> Int,
    private val bottomEdge: () -> Int,
    private val onTouch: () -> Unit,
    private val onSwipeUp: () -> Unit,
    private val onSwipeDown: () -> Unit,
    private val onSystemGesture: (fromBottomEdge: Boolean) -> Unit,
    private val onOutsideTouch: () -> Unit,
) : FrameLayout(context) {

    /** Where the swipe up being followed began, or NaN when there is none. */
    private var upFromY = Float.NaN

    /** Where the swipe down being followed began, or NaN when there is none. */
    private var downFromY = Float.NaN

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            onOutsideTouch()
            return false
        }
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Once per gesture, like Activity.onUserInteraction.
                onTouch()
                upFromY = if (event.y >= height - bottomEdge()) event.y else Float.NaN
                downFromY = if (event.y <= topEdge()) event.y else Float.NaN
            }
            // Any comparison with NaN is false, so nothing happens while no swipe is being followed.
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (upFromY - event.y > SWIPE_UP_DP * density) {
                    upFromY = Float.NaN
                    // Not mid-dispatch: this removes the window the event is being delivered to.
                    post(onSwipeUp)
                }
                if (event.y - downFromY > STATUS_BAR_SWIPE_DP * density) {
                    downFromY = Float.NaN
                    post(onSwipeDown)
                }
            }
            // The system has taken the gesture over, usually well before a swipe up reaches
            // SWIPE_UP_DP: the launcher's home gesture once the phone is unlocked underneath, or the
            // back gesture.
            MotionEvent.ACTION_CANCEL -> {
                val fromBottomEdge = !upFromY.isNaN()
                upFromY = Float.NaN
                downFromY = Float.NaN
                post { onSystemGesture(fromBottomEdge) }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private companion object {
        const val SWIPE_UP_DP = 48f
    }
}
