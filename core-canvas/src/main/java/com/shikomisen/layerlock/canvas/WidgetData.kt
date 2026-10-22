package com.shikomisen.layerlock.canvas

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.shikomisen.layerlock.scene.WidgetKind
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A point-in-time reading of everything the data-driven widget layers can display. */
data class WidgetSnapshot(
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val weather: Weather? = null,
    val steps: Int? = null,
    val nextEvent: String? = null,
    /** Already filtered to what Android's own lock screen would show. See [LockNotification]. */
    val notifications: List<LockNotification> = emptyList(),
    val media: NowPlaying? = null,
    /**
     * Whether the user has unlocked, so private notification content may be drawn. Off unless the
     * host knows better: the lock scene sets it from the keyguard, the editor (inside the unlocked
     * app) sets it on.
     */
    val deviceUnlocked: Boolean = false,
) {
    data class Weather(val temperatureC: Float, val condition: String)

    val notificationCount: Int get() = notifications.size

    val nowPlaying: String? get() = media?.summary
}

/**
 * Supplies live values to `widget` layers.
 *
 * Battery is read directly from the platform, which needs no permission: `ACTION_BATTERY_CHANGED` is
 * sticky, so it holds the current value the moment a receiver registers. Notifications and
 * now-playing come from the opt-in notification listener (§3) by way of [LiveWidgets].
 *
 * The remaining sources are deliberately left as seams rather than stubbed with fake data: steps
 * needs activity-recognition consent, calendar needs a runtime permission, and weather needs a
 * network provider with its own key and privacy-policy implications. Each renders as an em dash
 * until wired up, so the layer is still placeable in the editor without inventing numbers.
 */
class WidgetDataSource(context: Context) {

    private val context = context.applicationContext

    private val externalSnapshot = MutableStateFlow(WidgetSnapshot())

    /** For providers the app configures (weather, steps, calendar). */
    fun update(transform: (WidgetSnapshot) -> WidgetSnapshot) {
        externalSnapshot.value = transform(externalSnapshot.value)
    }

    /** A one-off reading, for surfaces that render once: exports and home-screen widgets. */
    fun current(): WidgetSnapshot = compose(
        external = externalSnapshot.value,
        battery = BatteryReading.from(
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)),
        ),
        notifications = LiveWidgets.notifications.value,
        media = LiveWidgets.nowPlaying.value,
    )

    /**
     * A reading that updates itself, for surfaces that stay on screen: the lock scene, the live
     * wallpaper and the editor preview.
     *
     * It emits again whenever the battery level or charging state changes, a notification arrives or
     * clears, or the media session changes — the same way the clock updates on its own. The battery
     * receiver exists only while this is being collected, so a host that stops collecting when it is
     * not visible costs nothing in the background.
     */
    fun snapshots(): Flow<WidgetSnapshot> = combine(
        externalSnapshot,
        batteryReadings(),
        LiveWidgets.notifications,
        LiveWidgets.nowPlaying,
    ) { external, battery, notifications, media ->
        compose(external, battery, notifications, media)
    }

    private fun batteryReadings(): Flow<BatteryReading> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(BatteryReading.from(intent))
            }
        }
        // Sticky: registering hands back the current value straight away.
        val current = context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        trySend(BatteryReading.from(current))
        awaitClose { context.unregisterReceiver(receiver) }
    }
        // The broadcast also fires on voltage and temperature changes, which no layer shows.
        .distinctUntilChanged()

    private fun compose(
        external: WidgetSnapshot,
        battery: BatteryReading,
        notifications: List<LockNotification>,
        media: NowPlaying?,
    ) = external.copy(
        batteryPercent = battery.percent,
        isCharging = battery.isCharging,
        notifications = notifications,
        media = media,
    )

    private data class BatteryReading(val percent: Int?, val isCharging: Boolean) {
        companion object {
            fun from(intent: Intent?): BatteryReading {
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                return BatteryReading(
                    percent = if (level >= 0 && scale > 0) level * 100 / scale else null,
                    isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL,
                )
            }
        }
    }
}

/** Renders a widget layer's value as the text the canvas draws. */
object WidgetText {

    private const val UNAVAILABLE = "—"

    fun value(kind: WidgetKind, snapshot: WidgetSnapshot): String = when (kind) {
        WidgetKind.BATTERY -> snapshot.batteryPercent?.let { "$it%" } ?: UNAVAILABLE
        WidgetKind.WEATHER -> snapshot.weather
            ?.let { "${it.temperatureC.toInt()}° ${it.condition}" }
            ?: UNAVAILABLE

        WidgetKind.STEPS -> snapshot.steps?.let { "%,d".format(it) } ?: UNAVAILABLE
        WidgetKind.NEXT_EVENT -> snapshot.nextEvent ?: UNAVAILABLE
        WidgetKind.MUSIC -> snapshot.nowPlaying ?: UNAVAILABLE
        WidgetKind.NOTIFICATIONS -> snapshot.notificationCount.toString()
    }

    fun label(kind: WidgetKind): String = when (kind) {
        WidgetKind.BATTERY -> "Battery"
        WidgetKind.WEATHER -> "Weather"
        WidgetKind.STEPS -> "Steps"
        WidgetKind.NEXT_EVENT -> "Next up"
        WidgetKind.MUSIC -> "Now playing"
        WidgetKind.NOTIFICATIONS -> "Notifications"
    }

    /** A single glyph stands in for an icon set, keeping the renderer free of drawable lookups. */
    fun icon(kind: WidgetKind, snapshot: WidgetSnapshot): String = when (kind) {
        WidgetKind.BATTERY -> if (snapshot.isCharging) "⚡" else "▮"
        WidgetKind.WEATHER -> "☁"
        WidgetKind.STEPS -> "▲"
        WidgetKind.NEXT_EVENT -> "◷"
        WidgetKind.MUSIC -> "♪"
        WidgetKind.NOTIFICATIONS -> "●"
    }
}
