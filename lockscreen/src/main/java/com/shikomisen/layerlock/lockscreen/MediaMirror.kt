package com.shikomisen.layerlock.lockscreen

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.graphics.scale
import com.shikomisen.layerlock.canvas.LiveWidgets
import com.shikomisen.layerlock.canvas.NowPlaying
import kotlin.math.max

/**
 * Follows the media session the user is listening to and publishes it to [LiveWidgets].
 *
 * Reading the session itself, rather than the text of its notification, is what Android's own media
 * controls do: it is the only source of track position and duration (for a progress bar), artwork,
 * and transport controls. Access comes with notification-listener access — `getActiveSessions`
 * accepts the listener's component as proof — so this asks for nothing new.
 *
 * Main-thread only: every callback is delivered on the main looper.
 */
internal class MediaMirror(
    context: Context,
    private val listenerComponent: ComponentName,
) {

    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private var controller: MediaController? = null

    /** Artwork scaling is done once per artwork bitmap, not once per playback-state change. */
    private var artSource: Bitmap? = null
    private var artScaled: Bitmap? = null

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        select(controllers.orEmpty())
    }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            // Pausing this session can make another, still-playing one the right thing to show.
            if (state?.state != PlaybackState.STATE_PLAYING) select(activeSessions()) else publish()
        }

        override fun onSessionDestroyed() = select(activeSessions())
    }

    fun start() {
        runCatching { manager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, handler) }
        select(activeSessions())
    }

    fun stop() {
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(callback)
        controller = null
        NowPlayingControls.controller = null
        artSource = null
        artScaled = null
        LiveWidgets.publishNowPlaying(null)
    }

    private fun activeSessions(): List<MediaController> =
        runCatching { manager.getActiveSessions(listenerComponent) }.getOrDefault(emptyList())

    /** Prefers whatever is playing; otherwise the most recent session that has a track loaded. */
    private fun select(controllers: List<MediaController>) {
        val chosen = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull { it.metadata != null }
        if (chosen?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = chosen
            chosen?.registerCallback(callback, handler)
        }
        NowPlayingControls.controller = chosen
        publish()
    }

    private fun publish() {
        LiveWidgets.publishNowPlaying(controller?.let(::nowPlaying))
    }

    private fun nowPlaying(controller: MediaController): NowPlaying? {
        val metadata = controller.metadata
        val state = controller.playbackState
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val idle = state == null || state.state in IDLE_STATES
        // A session left behind by a closed player is not "now playing".
        if (title.isNullOrBlank() && idle) return null

        val actions = state?.actions ?: 0L
        return NowPlaying(
            packageName = controller.packageName,
            title = title,
            artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            art = art(metadata),
            durationMs = max(0L, metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L),
            isPlaying = state?.state == PlaybackState.STATE_PLAYING,
            positionMs = max(0L, state?.position ?: 0L),
            positionSampledAt = state?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
            playbackSpeed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
            canSkipPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
            canSkipNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            canSeek = actions and PlaybackState.ACTION_SEEK_TO != 0L,
        )
    }

    private fun art(metadata: MediaMetadata?): Bitmap? {
        val source = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (source !== artSource) {
            artSource = source
            artScaled = source?.let(::downscale)
        }
        return artScaled
    }

    private fun downscale(bitmap: Bitmap): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= ART_MAX_PX) return bitmap
        val scale = ART_MAX_PX.toFloat() / longest
        return bitmap.scale(
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
        )
    }

    /**
     * Transport controls for whichever session [MediaMirror] is showing, so the lock scene's player
     * always acts on the track it displays. Main thread only, like [MediaMirror].
     */
    object NowPlayingControls {

        internal var controller: MediaController? = null

        fun playPause() {
            val controller = controller ?: return
            if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) {
                controller.transportControls.pause()
            } else {
                controller.transportControls.play()
            }
        }

        fun previous() {
            controller?.transportControls?.skipToPrevious()
        }

        fun next() {
            controller?.transportControls?.skipToNext()
        }

        fun seekTo(positionMs: Long) {
            controller?.transportControls?.seekTo(positionMs.coerceAtLeast(0L))
        }

        /**
         * Opens the app that is playing: the screen its session points at (usually the player), or
         * failing that the app's launcher screen.
         */
        fun openApp(context: Context): Boolean {
            val controller = controller ?: return false
            controller.sessionActivity?.let { return Launches.send(context, it) }
            val launch = context.packageManager.getLaunchIntentForPackage(controller.packageName) ?: return false
            return runCatching {
                context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), Launches.fromVisibleScene())
            }.isSuccess
        }
    }

    private companion object {
        /** Plenty for a lock-screen player at any sensible size. */
        const val ART_MAX_PX = 384

        val IDLE_STATES = setOf(
            PlaybackState.STATE_NONE,
            PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_ERROR,
        )
    }
}
