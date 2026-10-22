package com.shikomisen.layerlock.lockscreen

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import androidx.core.os.BundleCompat
import com.shikomisen.layerlock.canvas.LiveWidgets
import com.shikomisen.layerlock.canvas.LockNotification
import com.shikomisen.layerlock.data.LayerLockGraph
import com.shikomisen.layerlock.data.NotificationAppPref
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Notification data mirrored onto the custom lock screen.
 *
 * Notification content is among the most sensitive data an app can be granted, so nothing is
 * persisted, nothing leaves the device, and nothing is retained after the listener disconnects or the
 * user turns mirroring off. What is published to [LiveWidgets] is exactly what Android's own lock
 * screen would show — see [lockScreenView] — so the custom lock screen can never become a way around
 * the user's own privacy settings.
 */
object NotificationMirror {

    private const val TAG = "LayerLockNotifications"

    /** App labels and icons, looked up once per package: apps rarely change either. */
    private val appNames = HashMap<String, String>()
    private val appIcons = HashMap<String, Bitmap?>()

    /** The connected listener, for clearing notifications; null while disconnected. */
    private var listener: WeakReference<NotificationListenerService>? = null

    /** The notifications last published, by key, so a tap can reach the real one. Main thread only. */
    private val published = HashMap<String, StatusBarNotification>()

    /**
     * Sends the notification's own tap action, as tapping it in the shade would.
     *
     * Called from the lock scene, which then steps aside: an app launched this way starts behind the
     * keyguard and is what the user lands on once they unlock, with no unlock request from this app.
     */
    fun open(context: Context, key: String): Boolean {
        val sbn = published[key] ?: return false
        val intent = sbn.notification.contentIntent ?: return false
        val sent = Launches.send(context, intent)
        if (sent && sbn.notification.flags and Notification.FLAG_AUTO_CANCEL != 0) dismiss(listOf(key))
        return sent
    }

    /** Clears notifications, as swiping them away in the shade would. Unclearable ones are ignored. */
    fun dismiss(keys: Collection<String>) {
        val service = listener?.get() ?: return
        val clearable = keys.filter { published[it]?.isClearable == true }
        if (clearable.isNotEmpty()) runCatching { service.cancelNotifications(clearable.toTypedArray()) }
    }

    /** Whether the user has granted notification access. Never assume — always check. */
    fun isListenerEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ).orEmpty()
        val component = ComponentName(context, LayerLockNotificationListener::class.java)
        return enabled.split(':').any { it.equals(component.flattenToString(), ignoreCase = true) }
    }

    /** The system settings screen where access is granted. Shown only after an in-app rationale. */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

    internal fun publish(service: NotificationListenerService, apps: Map<String, NotificationAppPref>) {
        listener = WeakReference(service)
        val view = runCatching { lockScreenView(service, apps) }.getOrDefault(emptyList())
        published.clear()
        view.forEach { (sbn, _) -> published[sbn.key] = sbn }
        LiveWidgets.publishNotifications(view.map { it.second })
    }

    internal fun clear() {
        listener = null
        published.clear()
        LiveWidgets.publishNotifications(emptyList())
    }

    /**
     * The active notifications Android's own lock screen would show, newest first, with content
     * redacted where Android would redact it.
     *
     * The rules, in the order the system applies them:
     * - "Notifications on lock screen" off → nothing.
     * - Hidden by Do Not Disturb from the notification list → skipped.
     * - Silent (`IMPORTANCE_LOW`) only if the user shows silent notifications on the lock screen;
     *   `IMPORTANCE_MIN` never.
     * - `VISIBILITY_SECRET`, from the app or the user's per-channel override → skipped.
     * - `VISIBILITY_PRIVATE` while "sensitive content" is off → app name plus the app's public
     *   version only, until the user unlocks ([LockNotification.hideWhileLocked]).
     *
     * Also left out, because they are not notifications a person reads: this app's own foreground
     * notice, media sessions (the now-playing layers show those), a group's summary when its children
     * are shown individually, and ongoing status notices (USB debugging, background services) other
     * than calls, alarms, timers and navigation. Then the user's own per-app choices apply: apps
     * switched off in [apps] are dropped, and priority apps are marked for the left-hand column.
     */
    private fun lockScreenView(
        service: NotificationListenerService,
        apps: Map<String, NotificationAppPref>,
    ): List<Pair<StatusBarNotification, LockNotification>> {
        val resolver = service.contentResolver
        if (!resolver.secureFlag(LOCK_SCREEN_SHOW_NOTIFICATIONS, default = true)) return emptyList()
        // Defaults are the privacy-preserving choice in case a value cannot be read.
        val allowPrivate = resolver.secureFlag(LOCK_SCREEN_ALLOW_PRIVATE, default = false)
        val showSilent = resolver.secureFlag(LOCK_SCREEN_SHOW_SILENT, default = false)

        val active = service.activeNotifications.orEmpty()
        val ranking = service.currentRanking
        val groupsWithChildren = active
            .filterNot { it.notification.isGroupSummary() }
            .mapTo(HashSet()) { it.groupKey }

        return active.mapNotNull { sbn ->
            val notification = sbn.notification
            val rank = NotificationListenerService.Ranking().takeIf { ranking.getRanking(sbn.key, it) }
            val app = apps[sbn.packageName] ?: NotificationAppPref()

            val importance = rank?.importance ?: NotificationManager.IMPORTANCE_DEFAULT
            val shown = app.show &&
                sbn.packageName != service.packageName &&
                !notification.isMedia() &&
                !(notification.isGroupSummary() && sbn.groupKey in groupsWithChildren) &&
                (sbn.isClearable || notification.category in ONGOING_WORTH_SHOWING) &&
                (importance >= NotificationManager.IMPORTANCE_DEFAULT ||
                    (importance == NotificationManager.IMPORTANCE_LOW && showSilent)) &&
                !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && rank?.isSuspended == true) &&
                ((rank?.suppressedVisualEffects ?: 0) and
                    NotificationManager.Policy.SUPPRESSED_EFFECT_NOTIFICATION_LIST) == 0
            if (!shown) return@mapNotNull null

            // The user's per-channel lock-screen choice wins over the app's; apps can only read it
            // from Android 12, and before that the app's own setting is what there is.
            val userOverride = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                rank?.lockscreenVisibilityOverride
            } else {
                null
            }
            val visibility = userOverride
                ?.takeIf { it != NotificationListenerService.Ranking.VISIBILITY_NO_OVERRIDE }
                ?: notification.visibility
            if (visibility == Notification.VISIBILITY_SECRET) return@mapNotNull null

            val public = notification.publicVersion?.extras
            sbn to LockNotification(
                key = sbn.key,
                packageName = sbn.packageName,
                appName = appName(service, sbn),
                icon = appIcon(service, sbn),
                title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                text = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                expandedText = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
                publicTitle = public?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                publicText = public?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                postedAt = notification.`when`.takeIf { it > 0 } ?: sbn.postTime,
                isClearable = sbn.isClearable,
                hideWhileLocked = visibility == Notification.VISIBILITY_PRIVATE && !allowPrivate,
                isPriority = app.priority,
            )
        }.sortedByDescending { it.second.postedAt }
    }

    /** Logged once per connection, so it is visible what the privacy rules were applied with. */
    internal fun logLockScreenSettings(context: Context) {
        val resolver = context.contentResolver
        Log.i(
            TAG,
            "Lock screen rules: show=${resolver.secureValue(LOCK_SCREEN_SHOW_NOTIFICATIONS)} " +
                "privateContent=${resolver.secureValue(LOCK_SCREEN_ALLOW_PRIVATE)} " +
                "silent=${resolver.secureValue(LOCK_SCREEN_SHOW_SILENT)}",
        )
    }

    private fun appName(context: Context, sbn: StatusBarNotification): String =
        appNames.getOrPut(sbn.packageName) {
            appInfo(context, sbn)?.let { context.packageManager.getApplicationLabel(it).toString() }
                ?: sbn.packageName
        }

    private fun appIcon(context: Context, sbn: StatusBarNotification): Bitmap? =
        appIcons.getOrPut(sbn.packageName) {
            appInfo(context, sbn)?.let { info ->
                runCatching {
                    context.packageManager.getApplicationIcon(info).toBitmap(ICON_PX, ICON_PX)
                }.getOrNull()
            }
        }

    /**
     * The system stamps the poster's ApplicationInfo into every notification, which avoids needing
     * package visibility (QUERY_ALL_PACKAGES) just to read a label and an icon.
     */
    private fun appInfo(context: Context, sbn: StatusBarNotification): ApplicationInfo? =
        BundleCompat.getParcelable(sbn.notification.extras, EXTRA_APP_INFO, ApplicationInfo::class.java)
            ?: runCatching { context.packageManager.getApplicationInfo(sbn.packageName, 0) }.getOrNull()

    private fun Notification.isMedia(): Boolean =
        category == Notification.CATEGORY_TRANSPORT || extras.containsKey(Notification.EXTRA_MEDIA_SESSION)

    private fun Notification.isGroupSummary(): Boolean = flags and Notification.FLAG_GROUP_SUMMARY != 0

    private fun ContentResolver.secureValue(key: String): String =
        runCatching { Settings.Secure.getString(this, key) ?: "unset" }.getOrElse { "unreadable" }

    private fun ContentResolver.secureFlag(key: String, default: Boolean): Boolean =
        runCatching { Settings.Secure.getString(this, key)?.toIntOrNull() }.getOrNull()
            ?.let { it != 0 }
            ?: default

    // Settings.Secure keys behind Android's lock-screen notification options. Not public constants,
    // but they are what the system's own lock screen reads.
    private const val LOCK_SCREEN_SHOW_NOTIFICATIONS = "lock_screen_show_notifications"
    private const val LOCK_SCREEN_ALLOW_PRIVATE = "lock_screen_allow_private_notifications"
    private const val LOCK_SCREEN_SHOW_SILENT = "lock_screen_show_silent_notifications"

    /** `Notification.EXTRA_BUILDER_APPLICATION_INFO`, which is hidden API but always populated. */
    private const val EXTRA_APP_INFO = "android.appInfo"

    /** Comfortably sharp for a list-row icon at any sensible font size. */
    private const val ICON_PX = 96

    private val ONGOING_WORTH_SHOWING = setOf(
        Notification.CATEGORY_CALL,
        Notification.CATEGORY_ALARM,
        Notification.CATEGORY_STOPWATCH,
        Notification.CATEGORY_NAVIGATION,
    )
}

/**
 * Optional notification listener.
 *
 * This is entirely opt-in and the app is fully usable without it — which matters, because §10 calls
 * for a clear in-app rationale *before* the system prompt, and Google reviews this permission
 * closely. The service does nothing until the user has granted access, and publishes nothing while
 * the "Mirror notifications" setting is off, even with access still granted.
 */
class LayerLockNotificationListener : NotificationListenerService() {

    private var scope: CoroutineScope? = null
    private var media: MediaMirror? = null
    private var mirroring = false
    private var apps: Map<String, NotificationAppPref> = emptyMap()

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationMirror.logLockScreenSettings(this)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { this.scope = it }
        scope.launch {
            LayerLockGraph.settingsRepository(this@LayerLockNotificationListener).settings
                .map { it.notificationMirroringEnabled to it.notificationApps }
                .distinctUntilChanged()
                .collect { (enabled, apps) ->
                    this@LayerLockNotificationListener.apps = apps
                    setMirroring(enabled)
                }
        }
    }

    override fun onListenerDisconnected() {
        scope?.cancel()
        scope = null
        setMirroring(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) = republish()

    override fun onNotificationRemoved(sbn: StatusBarNotification?) = republish()

    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) = republish()

    private fun setMirroring(enabled: Boolean) {
        mirroring = enabled
        if (enabled) {
            republish()
            if (media == null) {
                media = MediaMirror(this, ComponentName(this, LayerLockNotificationListener::class.java))
                    .also { it.start() }
            }
        } else {
            media?.stop()
            media = null
            NotificationMirror.clear()
        }
    }

    private fun republish() {
        if (mirroring) NotificationMirror.publish(this, apps)
    }
}
