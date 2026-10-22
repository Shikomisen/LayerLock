package com.shikomisen.layerlock.lockscreen

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.shikomisen.layerlock.canvas.SceneAssets
import com.shikomisen.layerlock.canvas.SceneSurface
import com.shikomisen.layerlock.canvas.WidgetDataSource
import com.shikomisen.layerlock.data.AppSettings
import com.shikomisen.layerlock.data.LayerLockGraph
import com.shikomisen.layerlock.scene.ScenePresets
import com.shikomisen.layerlock.scene.ScreenTarget
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive

/**
 * The custom lock-screen surface (§8 Phase 3).
 *
 * ## What this does and does not do
 *
 * This Activity draws *in front of* the keyguard using `setShowWhenLocked(true)` — the same public,
 * non-privileged mechanism an incoming-call screen uses. It is only ever the visual layer shown
 * *before* any unlock decision.
 *
 * It does not replace, weaken, or observe device security. When the user swipes up on a locked
 * device, this Activity simply steps aside ([dismissScene]) and the system lock screen underneath
 * does all of the unlocking — Android's own PIN, pattern, password or biometric prompt. This app
 * never sees, stores, or handles any credential, never even asks for the keyguard to be dismissed,
 * and there is no code path here that could — which is exactly why the older Device Admin "disable
 * keyguard" plus `SYSTEM_ALERT_WINDOW` overlay approach is avoided entirely (§3, §10). That
 * combination is what credential-phishing malware uses, and Play reviews it accordingly.
 *
 * ## Pocket suppression (OPEN-1)
 *
 * Because a swipe reveals the system lock screen, one fired by accident is not a harmless misread:
 * subsequent blind contact can reach the OS keypad as wrong attempts and trip a real lockout. The
 * unlock gesture is therefore gated on [rememberScreenCovered] and needs a deliberate amount of
 * travel ([UNLOCK_DRAG_THRESHOLD]) before it fires at all.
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
 * exit, the scene stays up as an ordinary Activity ([stayAfterUnlock]) until the user swipes, so the
 * unlocked phone opens on one swipe from the scene the user was looking at.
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

        setContent {
            val scene by sceneFlow.collectAsStateWithLifecycle()
            val settings by settingsFlow.collectAsStateWithLifecycle()
            val widgets = remember { widgetDataSource.current() }
            val resolved = scene ?: remember { ScenePresets.blank("lock-placeholder", "LayerLock") }

            // Pocket guard (OPEN-1). While the proximity sensor reads "near" the unlock gesture
            // detector is detached outright rather than kept around and filtered, so fabric contact
            // has nothing to accumulate against and cannot reach dismissScene().
            val covered by rememberScreenCovered()

            val alwaysOn = settings.lockScreenAlwaysOn && !unlocked
            val stillLocked by rememberStillLocked(enabled = alwaysOn)
            HoldScreenWhileLocked(hold = alwaysOn && stillLocked && !covered)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (covered) Modifier else Modifier.unlockSwipe(::dismissScene)),
            ) {
                SceneSurface(
                    scene = resolved,
                    assets = assets,
                    modifier = Modifier.fillMaxSize(),
                    widgets = widgets.copy(
                        notificationCount = NotificationMirror.count,
                        nowPlaying = NotificationMirror.nowPlaying,
                    ),
                    // Nothing is visible against a pocket lining, so a covered wake falls back to
                    // the poster frame instead of holding a live decoder. Passing the state rather
                    // than only sampling it at create also covers the phone going into a pocket
                    // while the scene is already up.
                    playVideo = !covered,
                )

                UnlockHint(
                    text = if (unlocked) "Swipe up to open" else "Swipe up to unlock",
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

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        assets?.release()
        assets = null
        super.onDestroy()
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
     * Keeps the scene up after the keyguard has gone, until the user swipes (OPEN-4).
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
     * The swipe: opens the phone if it is already unlocked, or steps aside for the system lock screen.
     *
     * On a locked device this used to call [KeyguardManager.requestDismissKeyguard] and stay on
     * screen while the OS authenticated, which kept this window occluding the keyguard at the moment
     * it unlocked — the state Nothing OS's Android 17 SystemUI can get stuck in. Finishing instead
     * means a swipe-initiated unlock always happens on the system's own lock screen with nothing in
     * front of it, and this window never registers an unlock intent of its own.
     */
    private fun dismissScene() {
        finish()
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
 * Lock has cleared it, even while the keyguard is still drawn, and always true on a device with no
 * secure lock (there is nothing to protect, so the keyguard showing is what counts). Apps get no
 * callback for that change, so it is polled, and only while [enabled].
 */
@Composable
private fun rememberStillLocked(enabled: Boolean): State<Boolean> {
    val context = LocalContext.current
    return produceState(initialValue = true, enabled) {
        if (!enabled) return@produceState
        val keyguardManager = context.getSystemService(KeyguardManager::class.java)
        while (isActive) {
            value = !keyguardManager.isDeviceSecure || keyguardManager.isDeviceLocked
            delay(STILL_LOCKED_POLL_MS)
        }
    }
}

private const val STILL_LOCKED_POLL_MS = 1_000L

/**
 * How far up a single gesture has to travel, in pixels, before it counts as a deliberate unlock
 * swipe.
 *
 * This is measured *cumulatively over one gesture*, which is the part that matters. The previous
 * `-18f` was compared against a single drag event's delta, so it was really a velocity test in
 * disguise: it fired on any one frame that happened to move 18px, which a brush against fabric
 * easily does, while a slow but perfectly deliberate swipe on a 120Hz panel might never produce
 * that much in a single frame. Accumulating the gesture makes the number mean what it reads as —
 * total travel — so a firm value rejects incidental contact without making a real swipe harder.
 *
 * 100px is roughly 8mm on a typical modern panel: a clear, intentional flick, still short enough to
 * trigger well before the thumb runs out of screen. Expressing it in dp would be more consistent
 * across densities and is worth doing if device testing shows it feeling different across the §11
 * matrix.
 */
private const val UNLOCK_DRAG_THRESHOLD = -100f

/**
 * The upward-swipe gesture that dismisses the scene.
 *
 * Applied conditionally, so that while the proximity sensor reads "near" this is simply absent from
 * the modifier chain — detaching it also cancels any gesture already in flight, which is what makes
 * a phone going into a pocket mid-swipe safe rather than merely unlikely to fire.
 */
private fun Modifier.unlockSwipe(onUnlock: () -> Unit): Modifier = pointerInput(Unit) {
    var travelled = 0f
    var requested = false

    detectVerticalDragGestures(
        onDragStart = {
            travelled = 0f
            requested = false
        },
    ) { _, dragAmount ->
        travelled += dragAmount
        // Once per gesture: every further event past the threshold would otherwise call onUnlock
        // again on an Activity that is already finishing.
        if (!requested && travelled < UNLOCK_DRAG_THRESHOLD) {
            requested = true
            onUnlock()
        }
    }
}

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
