package com.shikomisen.layerlock.canvas

import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One notification as the lock scene may show it.
 *
 * Built by the notification listener with Android's own lock-screen rules already applied, so
 * nothing drawn from it can show more than the system lock screen would. When [hideWhileLocked] is
 * true the user has told Android not to show this notification's content while the device is locked:
 * renderers must then draw only [publicTitle]/[publicText] — what the app published as its public
 * version, often nothing — until [WidgetSnapshot.deviceUnlocked] says the user has unlocked, exactly
 * as the system lock screen reveals content after a face or fingerprint unlock.
 */
data class LockNotification(
    val key: String,
    val packageName: String,
    val appName: String,
    /** The app's launcher icon, small; shared by every notification from the same app. */
    val icon: Bitmap?,
    val title: String?,
    val text: String?,
    /** The longer form shown when the row is expanded (`EXTRA_BIG_TEXT`). */
    val expandedText: String?,
    val publicTitle: String?,
    val publicText: String?,
    /** Wall-clock time, as `Notification.when` reports it. */
    val postedAt: Long,
    val isClearable: Boolean,
    val hideWhileLocked: Boolean,
    /** Listed in the priority column, by the user's per-app choice. */
    val isPriority: Boolean,
) {
    /** Whether the full content may be drawn right now. */
    fun revealed(deviceUnlocked: Boolean): Boolean = !hideWhileLocked || deviceUnlocked
}

/** The media session the user is listening to, as the lock scene's now-playing layers show it. */
data class NowPlaying(
    val packageName: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    /** Downscaled once when the track changes, so rendering never touches a full-size bitmap. */
    val art: Bitmap?,
    /** Zero when the session does not report one (live streams, some podcasts). */
    val durationMs: Long,
    val isPlaying: Boolean,
    val positionMs: Long,
    /** `SystemClock.elapsedRealtime()` at which [positionMs] was true. */
    val positionSampledAt: Long,
    val playbackSpeed: Float,
    val canSkipPrevious: Boolean,
    val canSkipNext: Boolean,
    val canSeek: Boolean,
) {

    /**
     * Where playback is at [elapsedRealtime].
     *
     * Media sessions report position only when something changes — play, pause, seek, track — not
     * every second. Extrapolating from the last report is how the system's own media controls keep
     * their progress bars moving, and it means a moving bar costs a redraw, not an IPC round trip.
     */
    fun positionAt(elapsedRealtime: Long = SystemClock.elapsedRealtime()): Long {
        val elapsed = if (isPlaying) ((elapsedRealtime - positionSampledAt) * playbackSpeed).toLong() else 0L
        val position = (positionMs + elapsed).coerceAtLeast(0L)
        return if (durationMs > 0) position.coerceAtMost(durationMs) else position
    }

    /** "Title · Artist", as the single-line `music` widget shows it. */
    val summary: String?
        get() = listOfNotNull(title, artist).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null }
}

/**
 * Process-wide feed of the notification and media data the widget layers show.
 *
 * The notification listener publishes here; the lock scene, the live wallpaper and the editor all
 * collect from here through [WidgetDataSource.snapshots]. They share one process, so a plain
 * in-memory flow is enough — and, matching §3, nothing is ever persisted: when the listener
 * disconnects or the user turns mirroring off, it publishes empty values and the data is gone. Content
 * Android keeps private while locked is held here (the listener has it regardless) but is only ever
 * drawn per [LockNotification.revealed].
 */
object LiveWidgets {

    private val notificationsState = MutableStateFlow<List<LockNotification>>(emptyList())
    val notifications: StateFlow<List<LockNotification>> = notificationsState.asStateFlow()

    private val nowPlayingState = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = nowPlayingState.asStateFlow()

    fun publishNotifications(notifications: List<LockNotification>) {
        notificationsState.value = notifications
    }

    fun publishNowPlaying(nowPlaying: NowPlaying?) {
        nowPlayingState.value = nowPlaying
    }
}
