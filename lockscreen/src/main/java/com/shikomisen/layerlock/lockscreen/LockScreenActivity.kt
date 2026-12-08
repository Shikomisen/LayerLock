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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope

/**
 * The custom lock-screen surface (§8 Phase 3).
 *
 * The scene itself — drawing, live widgets, panel taps, always-on — is [LockScene], shared with the
 * [LockOverlayService] prototype. This class is the window around it.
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

    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }

    /** Opened from Settings to look at the scene: an ordinary Activity, never a lock surface. */
    private val isPreview by lazy { intent.getBooleanExtra(EXTRA_PREVIEW, false) }

    private val lockScene by lazy {
        LockScene(
            context = this,
            scope = lifecycleScope,
            host = object : LockScene.Host {
                /**
                 * Finishes. This used to call [KeyguardManager.requestDismissKeyguard] and stay on
                 * screen while the OS authenticated, which kept this window occluding the keyguard at
                 * the moment it unlocked — the state Nothing OS's Android 17 SystemUI can get stuck
                 * in. Finishing instead means the unlock always happens on the system's own lock
                 * screen with nothing in front of it, and this window never registers an unlock
                 * intent of its own.
                 */
                override fun dismissScene() = finish()

                override val canConfirmOwner: Boolean
                    get() = OwnerCheck.isAvailable(this@LockScreenActivity)

                override fun confirmOwner(onConfirmed: () -> Unit) =
                    OwnerCheck.request(this@LockScreenActivity, onConfirmed)

                override fun setDimmed(dimmed: Boolean) {
                    window.attributes = window.attributes.apply {
                        screenBrightness = if (dimmed) {
                            DIM_BRIGHTNESS
                        } else {
                            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        }
                    }
                }
            },
        )
    }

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

        setContent { lockScene.Content() }
    }

    override fun onStart() {
        super.onStart()
        // The keyguard can go between onCreate and here, before USER_PRESENT has been delivered.
        if (!keyguardManager.isKeyguardLocked) stayAfterUnlock()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lockScene.lastInteraction = SystemClock.uptimeMillis()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        followStatusBarSwipe(event)
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        // Recreated on every screen-on (it finishes on screen-off, see [screenReceiver]).
        lockScene.release()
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
     * Nothing holds the screen on from here (the always-on hold releases on [LockScene.unlocked]), so
     * an unlocked phone left alone times out on the system setting and Android locks it as usual.
     */
    private fun stayAfterUnlock() {
        if (lockScene.unlocked) return
        lockScene.unlocked = true
        setShowWhenLockedCompat(false)
    }

    companion object {

        private const val EXTRA_PREVIEW = "com.shikomisen.layerlock.lockscreen.PREVIEW"

        fun intent(context: Context): Intent =
            Intent(context, LockScreenActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )

        /** Opens the lock scene from inside the app, as an ordinary screen that a swipe closes. */
        fun previewIntent(context: Context): Intent = intent(context).putExtra(EXTRA_PREVIEW, true)
    }
}

/** How long the status bar stays after a swipe down brings it over the scene. */
internal const val STATUS_BAR_SHOWN_MS = 4_000L

/** How far down a swipe has to start to count as coming from the top edge, if the bar's height is unknown. */
internal const val STATUS_BAR_EDGE_DP = 48f

/** How far a swipe from the top edge has to travel to bring the status bar. */
internal const val STATUS_BAR_SWIPE_DP = 32f
