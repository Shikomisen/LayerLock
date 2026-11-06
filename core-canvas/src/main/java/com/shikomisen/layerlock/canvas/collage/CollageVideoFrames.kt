package com.shikomisen.layerlock.canvas.collage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.SizeF
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.shikomisen.layerlock.canvas.AssetSource
import com.shikomisen.layerlock.canvas.VideoPlayers
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Live frames for the video items of a collage.
 *
 * A collage slot is drawn by the shared canvas renderer, through a shader clipped to the slot's
 * shape, so a video in a slot cannot be a `PlayerView` the way a video layer is: it has to arrive as
 * bitmaps. This owns the players for the videos that are on screen right now, and hands out their
 * latest frame by uri.
 *
 * Contract for hosts:
 *
 * - Call [update] with the uris to play whenever they may have changed — every draw is fine, it is
 *   cheap when nothing changed. Use `CollagePlan.liveVideoUris(scene, now)`. Players for uris no
 *   longer listed are released; `playing = false` pauses everything (screen off, host invisible).
 * - [onFrame] fires (on the main thread) each time any player produces a frame — hosts redraw then.
 * - Wrap the host's asset source with [over] so the renderer sees the frames via
 *   [AssetSource.liveFrame].
 * - [release] when the host goes away.
 *
 * Frames are hardware bitmaps; the renderer only uses them on hardware-accelerated canvases and
 * falls back to the poster frame elsewhere. A host that only ever draws on a software canvas should
 * therefore not run one at all (or pass `playing = false`): it would decode video nobody sees.
 *
 * ## Pipeline
 *
 * Per live video: ExoPlayer (no audio, see [VideoPlayers]) decodes into an [ImageReader]; each
 * decoded frame is drawn once, by a [HardwareRenderer] on the process's RenderThread, into a second,
 * small [ImageReader]; that reader's images are wrapped as hardware bitmaps and handed out. Nothing
 * is copied through the CPU.
 *
 * The extra GPU pass is what makes the frames usable, for three reasons:
 *
 * - **Rotation.** On API 21+ the decoder is told the clip's rotation (ExoPlayer always sets
 *   `MediaFormat.KEY_ROTATION`) and records it as the buffer's *transform*, leaving the pixels in
 *   stored orientation — consumers like SurfaceFlinger and TextureView apply it. A bitmap wrapped
 *   straight from the decoder's buffer has no transform (and `Image.getTransform` is hidden), so
 *   nearly every portrait phone video, stored landscape with a 90° flag, would play sideways next to
 *   its upright poster. The pass turns the picture by [androidx.media3.common.Format.rotationDegrees].
 * - **Crop.** Decoder buffers are often taller or wider than the picture (1088 rows for 1080p
 *   H.264); the crop is metadata too. The pass draws only the picture.
 * - **Size.** The decoder reader's size is only a default: decoders always set their own buffer
 *   dimensions — the stream's coded size — and never scale, so a 4K clip arrives as 4K buffers
 *   whatever the reader asks for. The pass scales down to [MAX_FRAME_EDGE] on the long edge (never
 *   up), so a frame handed to the UI costs at most ~4.7MB and usually ~2.6MB (608×1080).
 *
 * It also turns the decoder's YUV buffers into plain RGBA ones, so the slot's `BitmapShader` samples
 * an ordinary texture rather than a driver-specific external-format image.
 *
 * ## Threading
 *
 * One background [HandlerThread] per instance is the players' application thread, receives every
 * image and issues every GPU pass; players are created, paused and released only there, so none of
 * that (a release blocks until the decoder is gone) ever lands on the host's thread. [update] only
 * records what is wanted and posts a reconcile when it changed. [frame] reads a volatile field
 * through a concurrent map, so it is safe on any draw thread.
 *
 * ## Image lifetimes
 *
 * Closing an [Image] hands its buffer straight back to the producer, which may write the next frame
 * into it while a draw still samples the bitmap wrapped around it — a tear. So:
 *
 * - each shown frame stays open until [SHOWN_KEEP]` - 1` newer ones have arrived, by which time no
 *   recorded display list or in-flight GPU work still uses it;
 * - each decoded frame stays open until the pass for the next one has been issued (and on API 33+,
 *   the pass's GPU work has finished — see [awaitFence]).
 *
 * ## Battery
 *
 * No player is started while paused; paused players are released after [IDLE_RELEASE_MILLIS] (they
 * restart from the beginning, which is also the frame the poster shows). Frames are passed on at
 * most every [MIN_FRAME_INTERVAL_MILLIS], and host redraws are coalesced to the same pace however
 * many videos play, so a 60fps clip costs a 30fps redraw. At most [MAX_LIVE_PLAYERS] play at once;
 * the rest show their posters.
 *
 * A video whose frames stop getting through without anything throwing — a pass that does not
 * render, a buffer that cannot be wrapped — is given up on after [MAX_UNDELIVERED_FRAMES] in a row,
 * like one that failed: otherwise it would keep decoding, and keep [hasLivePlayers] (and with it the
 * host's frame loop) running, while only its poster ever shows.
 */
class CollageVideoFrames(context: Context) {

    private val appContext = context.applicationContext

    /** Called on the main thread whenever a new frame is available. */
    @Volatile
    var onFrame: (() -> Unit)? = null

    // What the host last asked for. Written by [update] on the host's thread, read by the worker.
    @Volatile
    private var wantedUris: Set<String> = emptySet()

    @Volatile
    private var wantedPlaying = false

    @Volatile
    private var released = false

    /** Videos that have a player, by uri. Changed only on the worker; read from any thread. */
    private val live = ConcurrentHashMap<String, LiveVideo>()

    /** Uris that failed since they last became live. Worker only; retried once they leave and return. */
    private val failed = HashSet<String>()

    private val main = Handler(Looper.getMainLooper())
    private val workerLock = Any()
    private var worker: HandlerThread? = null

    @Volatile
    private var handler: Handler? = null

    private val reconcilePending = AtomicBoolean(false)
    private val reconcileTask = Runnable {
        reconcilePending.set(false)
        safely("reconcile") { reconcile() }
    }

    /** Releases players that have stayed paused for [IDLE_RELEASE_MILLIS]. */
    private val idleTask = Runnable {
        safely("idle release") {
            if (!wantedPlaying) closeAll()
        }
    }

    private val framePending = AtomicBoolean(false)

    @Volatile
    private var lastFramePostAt = 0L

    private val frameTask = Runnable {
        framePending.set(false)
        lastFramePostAt = SystemClock.uptimeMillis()
        if (!released) onFrame?.invoke()
    }

    /** Starts, keeps or releases players so exactly [uris] are live, playing when [playing]. */
    fun update(uris: Set<String>, playing: Boolean) {
        if (!SUPPORTED || released) return
        if (playing == wantedPlaying && uris == wantedUris) return
        wantedUris = if (uris.isEmpty()) emptySet() else uris.toSet()
        wantedPlaying = playing
        // Nothing has ever played and nothing is to play yet: no thread needed.
        val handler = handler ?: (if (playing && uris.isNotEmpty()) startWorker() else null) ?: return
        if (reconcilePending.compareAndSet(false, true)) handler.post(reconcileTask)
    }

    /** The latest frame for [uri], or null if it is not playing (yet). */
    fun frame(uri: String): Bitmap? = if (released) null else live[uri]?.latest

    /**
     * Whether at least one player is producing frames right now — hosts keep a frame loop running
     * while this is true. False while everything is paused (from the [update] that pauses, before
     * the players have even heard), buffering, released after idling, or failed.
     */
    val hasLivePlayers: Boolean get() = !released && wantedPlaying && producingCount > 0

    /** How many live players are playing (ExoPlayer's `isPlaying`). Written only on the worker. */
    @Volatile
    private var producingCount = 0

    fun release() {
        val handler: Handler
        val thread: HandlerThread
        synchronized(workerLock) {
            if (released) return
            released = true
            onFrame = null
            handler = this.handler ?: return
            thread = worker ?: return
            this.handler = null
            worker = null
        }
        main.removeCallbacks(frameTask)
        handler.removeCallbacksAndMessages(null)
        handler.post {
            safely("release") { closeAll() }
            thread.quitSafely()
        }
    }

    /** [base], with this object's frames as its live frames. */
    fun over(base: AssetSource): AssetSource = object : AssetSource {
        override fun bitmap(uri: String): Bitmap? = base.bitmap(uri)
        override fun drawable(uri: String): Drawable? = base.drawable(uri)
        override fun intrinsicSize(uri: String): SizeF? = base.intrinsicSize(uri)
        override fun request(uri: String, video: Boolean, maxWidth: Int, maxHeight: Int) =
            base.request(uri, video, maxWidth, maxHeight)
        override fun liveFrame(uri: String): Bitmap? = frame(uri) ?: base.liveFrame(uri)
    }

    private fun startWorker(): Handler? = synchronized(workerLock) {
        if (released) return null
        handler ?: HandlerThread("CollageVideoFrames").let { thread ->
            thread.start()
            worker = thread
            Handler(thread.looper).also { handler = it }
        }
    }

    // -- Worker thread ----------------------------------------------------------------------------

    private fun reconcile() {
        if (released || !SUPPORTED) return
        val handler = handler ?: return
        val uris = wantedUris
        val playing = wantedPlaying

        // Players for videos that went off screen go first, freeing their decoders for new ones.
        if (live.isNotEmpty()) {
            val entries = live.entries.iterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                if (entry.key !in uris) {
                    entries.remove()
                    entry.value.close()
                }
            }
        }
        failed.retainAll(uris)

        // A paused host starts nothing: the poster already shows the first frame.
        if (playing) {
            for (uri in uris) {
                if (live.size >= MAX_LIVE_PLAYERS) break
                // containsKey, not `in`: on a ConcurrentHashMap `in` is the legacy contains(value).
                if (live.containsKey(uri) || uri in failed) continue
                val video = LiveVideo(uri, handler)
                if (video.open()) live[uri] = video else failed += uri
            }
        }
        live.values.forEach { it.setPlaying(playing) }
        countProducing()

        handler.removeCallbacks(idleTask)
        if (!playing && live.isNotEmpty()) handler.postDelayed(idleTask, IDLE_RELEASE_MILLIS)
    }

    private fun closeAll() {
        live.values.forEach { it.close() }
        live.clear()
        countProducing()
    }

    /** [video] cannot play: posters for it until its uri leaves the live set and comes back. */
    private fun fail(video: LiveVideo) {
        video.close()
        // Only if it is still the live one: a failure posted late must not take down its successor.
        if (live.remove(video.uri, video) && !released) failed += video.uri
        countProducing()
    }

    private fun countProducing() {
        producingCount = live.values.count { it.isProducing }
    }

    /** Asks the host to redraw, no more often than every [MIN_FRAME_INTERVAL_MILLIS]. */
    private fun postFrame() {
        if (released || !framePending.compareAndSet(false, true)) return
        val wait = lastFramePostAt + MIN_FRAME_INTERVAL_MILLIS - SystemClock.uptimeMillis()
        if (wait > 0L) main.postDelayed(frameTask, wait) else main.post(frameTask)
    }

    /**
     * One live video: its player, the reader the decoder writes into, and the pass that turns each
     * decoded frame into a [latest] frame. Everything but [latest] is touched only on the worker.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    @OptIn(UnstableApi::class)
    private inner class LiveVideo(val uri: String, private val handler: Handler) {

        @Volatile
        var latest: Bitmap? = null
            private set

        private var player: ExoPlayer? = null
        private var decoded: ImageReader? = null
        private var pass: FramePass? = null
        private var closed = false
        private var lastPassAt = 0L

        /**
         * Frames sent on to the pass since one was last handed out as [latest], whatever stopped
         * them: a pass that did not render, a buffer that could not be wrapped, an image that never
         * came back. [MAX_UNDELIVERED_FRAMES] in a row and the video is given up on.
         */
        private var undelivered = 0

        /** What stopped the latest of those frames, if it threw; logged when the video is given up on. */
        private var undeliveredCause: Exception? = null

        /** Decoded frames still being read by a pass, oldest first. */
        private val decodedHeld = ArrayDeque<Image>(DECODED_KEEP + 1)

        /** Shown frames a draw may still be sampling, oldest first. */
        private val shownHeld = ArrayDeque<Image>(SHOWN_KEEP + 1)

        private val transform = Matrix()
        private val crop = Rect()

        private val onDecoded = ImageReader.OnImageAvailableListener { reader ->
            safely("decoded frame") { onDecoded(reader) }
        }

        /** ExoPlayer's `isPlaying`: ready, not buffering, not paused. False once closed. */
        var isProducing = false
            private set

        private val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (closed) return
                isProducing = isPlaying
                countProducing()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "A collage video failed to play; it will show its poster", error)
                // Not from inside the player's own callback: releasing it there is asking for trouble.
                handler.post { fail(this@LiveVideo) }
            }
        }

        fun open(): Boolean = try {
            // The size is only a default: the decoder sets its own buffer dimensions (see the class
            // doc), and the reader allocates nothing until it does.
            val reader = ImageReader.newInstance(
                NOMINAL_DECODER_WIDTH,
                NOMINAL_DECODER_HEIGHT,
                ImageFormat.PRIVATE,
                DECODED_KEEP + ACQUIRE_MARGIN,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
            )
            decoded = reader
            reader.setOnImageAvailableListener(onDecoded, handler)
            // Built on the worker, so the worker is the player's application thread.
            player = VideoPlayers.build(appContext).apply {
                // Its surface is an ImageReader, not the display: no refresh-rate votes from it.
                setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                setVideoSurface(reader.surface)
                repeatMode = Player.REPEAT_MODE_ONE
                addListener(playerListener)
                setMediaItem(MediaItem.fromUri(uri))
                playWhenReady = wantedPlaying
                prepare()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not start a collage video; it will show its poster", e)
            close()
            false
        }

        fun setPlaying(playing: Boolean) {
            player?.let { if (it.playWhenReady != playing) it.playWhenReady = playing }
        }

        fun close() {
            if (closed) return
            closed = true
            isProducing = false
            // The player first: once its decoder is gone, nothing writes into either reader's
            // buffers any more, so the frame a draw may still hold stays intact until it is dropped.
            player?.let { runCatching { it.release() } }
            player = null
            closeAllImages(decodedHeld)
            decoded?.let { runCatching { it.close() } }
            decoded = null
            closeAllImages(shownHeld)
            pass?.close()
            pass = null
            latest = null
        }

        private fun onDecoded(reader: ImageReader) {
            val image = acquireLatest(reader) ?: return
            val now = SystemClock.uptimeMillis()
            // A 60fps clip is passed on at 30: half the GPU passes and host redraws, and a collage
            // slot does not need more.
            if (closed || (latest != null && now - lastPassAt < MIN_FRAME_INTERVAL_MILLIS)) {
                image.close()
                return
            }
            val drawn = try {
                draw(image)
            } catch (e: Exception) {
                image.close()
                Log.w(TAG, "Could not draw a collage video frame; it will show its poster", e)
                handler.post { fail(this@LiveVideo) }
                return
            }
            // Counted here and cleared by [onShown] once a frame is handed out, so a frame lost
            // anywhere on the way counts — including one the pass never hands back at all.
            countUndelivered()
            if (!drawn) {
                image.close()
                return
            }
            lastPassAt = now
            decodedHeld.addLast(image)
            while (decodedHeld.size > DECODED_KEEP) decodedHeld.pollFirst()?.close()
        }

        /** Counts a frame sent on to the pass; [MAX_UNDELIVERED_FRAMES] in a row unshown fail the video. */
        private fun countUndelivered() {
            if (++undelivered != MAX_UNDELIVERED_FRAMES) return
            // Posted, like every failure here: this runs inside a reader's callback, and the reader
            // goes with the video.
            handler.post {
                // Unless a frame got through in the meantime, or the video went anyway.
                if (closed || undelivered < MAX_UNDELIVERED_FRAMES) return@post
                Log.w(
                    TAG,
                    "None of $undelivered frames of a collage video could be shown; it will show its poster",
                    undeliveredCause,
                )
                fail(this@LiveVideo)
            }
        }

        /** Runs the pass for [image]. False when the frame cannot be drawn (yet) and was skipped. */
        private fun draw(image: Image): Boolean {
            // Until the player has reported the clip's format its rotation is unknown, and a frame
            // shown sideways is worse than one more frame of poster.
            val format = player?.videoFormat ?: return false
            val source = wrap(image) ?: return false

            var rotation = Math.floorMod(format.rotationDegrees, 360).takeIf { it % 90 == 0 } ?: 0
            var cropWidth = image.width
            var cropHeight = image.height
            if (format.width > 0 && format.height > 0) {
                val stored = format.width > format.height
                val decodedTurned = rotation % 180 != 0 && format.width != format.height &&
                    (cropWidth > cropHeight) != stored
                if (decodedTurned) {
                    // A decoder that turned the pixels itself, instead of leaving it to the surface as
                    // AOSP's do, hands over a picture already upright.
                    rotation = 0
                    cropWidth = minOf(cropWidth, format.height)
                    cropHeight = minOf(cropHeight, format.width)
                } else {
                    // Decoders that report no crop leave the padding in the image's size.
                    cropWidth = minOf(cropWidth, format.width)
                    cropHeight = minOf(cropHeight, format.height)
                }
            }
            val aspect = format.pixelWidthHeightRatio.takeIf { it > 0f && it.isFinite() } ?: 1f

            val pictureWidth = cropWidth * aspect
            val pictureHeight = cropHeight.toFloat()
            val turned = rotation % 180 != 0
            val shownWidth = if (turned) pictureHeight else pictureWidth
            val shownHeight = if (turned) pictureWidth else pictureHeight
            val scale = minOf(1f, MAX_FRAME_EDGE / maxOf(shownWidth, shownHeight))
            val width = (shownWidth * scale).roundToInt().coerceAtLeast(1)
            val height = (shownHeight * scale).roundToInt().coerceAtLeast(1)

            // Picture centre to output centre: squared up, turned, then scaled to fill exactly.
            transform.setTranslate(-cropWidth / 2f, -cropHeight / 2f)
            transform.postScale(aspect, 1f)
            transform.postRotate(rotation.toFloat())
            transform.postScale(width / shownWidth, height / shownHeight)
            transform.postTranslate(width / 2f, height / 2f)
            crop.set(0, 0, cropWidth, cropHeight)

            val target = pass?.takeIf { it.width == width && it.height == height } ?: run {
                // First frame, or the clip changed size: the old pass's frames go with it. The frame
                // already shown stays valid (nothing writes into a closed reader's buffers).
                closeAllImages(shownHeld)
                pass?.close()
                pass = null
                FramePass(width, height, handler, ::onShown).also { pass = it }
            }
            return target.draw(source, transform, crop)
        }

        private fun onShown(reader: ImageReader) {
            val image = acquireLatest(reader) ?: return
            // Closed here on every path but the one that hands it to [shownHeld], which closes it
            // from then on. An image left open is one fewer for the pass, and enough of them stall it.
            var kept = false
            try {
                if (closed || reader !== pass?.reader) return
                val bitmap = try {
                    wrap(image)
                } catch (e: Exception) {
                    // Already counted as undelivered when it was drawn: given up on only if it
                    // keeps happening.
                    undeliveredCause = e
                    null
                } ?: return
                shownHeld.addLast(image)
                kept = true
                latest = bitmap
                undelivered = 0
                undeliveredCause = null
                while (shownHeld.size > SHOWN_KEEP) shownHeld.pollFirst()?.close()
                postFrame()
            } finally {
                if (!kept) image.close()
            }
        }
    }

    /**
     * The GPU pass: a [HardwareRenderer] drawing one bitmap into a reader of the frame's final size.
     * Shares the process's RenderThread (and its GPU context) with the UI.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private class FramePass(
        val width: Int,
        val height: Int,
        handler: Handler,
        onShown: (ImageReader) -> Unit,
    ) {
        val reader: ImageReader = ImageReader.newInstance(
            width,
            height,
            PixelFormat.RGBA_8888,
            SHOWN_KEEP + ACQUIRE_MARGIN,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        private val node = RenderNode("CollageVideoFrame")
        private val renderer = HardwareRenderer()
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private var closed = false

        init {
            try {
                reader.setOnImageAvailableListener(
                    { safely("shown frame") { onShown(it) } },
                    handler,
                )
                node.setPosition(0, 0, width, height)
                renderer.setContentRoot(node)
                // Translucent, so the surface is always plain RGBA_8888 — the format the reader expects.
                renderer.setOpaque(false)
                renderer.setSurface(reader.surface)
                renderer.start()
            } catch (e: Exception) {
                close()
                throw e
            }
        }

        /** Draws [source]'s [crop] through [transform]. False if the frame was not rendered. */
        fun draw(source: Bitmap, transform: Matrix, crop: Rect): Boolean {
            val canvas = node.beginRecording(width, height)
            try {
                canvas.concat(transform)
                canvas.drawBitmap(source, crop, crop, paint)
            } finally {
                node.endRecording()
            }
            // Waiting for the RenderThread to finish this frame is what lets the caller hand the
            // previous decoded frame back to the decoder: its pass is certainly done by then.
            val result = renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            return result and (FAILED or HardwareRenderer.SYNC_FRAME_DROPPED) == 0
        }

        fun close() {
            if (closed) return
            closed = true
            runCatching { renderer.destroy() }
            runCatching { node.discardDisplayList() }
            runCatching { reader.close() }
        }

        private companion object {
            const val FAILED =
                HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND or HardwareRenderer.SYNC_CONTEXT_IS_STOPPED
        }
    }

    private companion object {
        const val TAG = "CollageVideoFrames"

        @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
        val SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        /** Videos playing at once per host. Each holds a hardware decoder and ~50MB of buffers. */
        const val MAX_LIVE_PLAYERS = 4

        /** Long edge of a handed-out frame. A collage slot is rarely bigger; frames are never scaled up. */
        const val MAX_FRAME_EDGE = 1080f

        /** The decoder reader's default size — unused in practice, decoders pick their own. */
        const val NOMINAL_DECODER_WIDTH = 1920
        const val NOMINAL_DECODER_HEIGHT = 1080

        /** Decoded frames kept open: the one whose pass was issued last. */
        const val DECODED_KEEP = 1

        /** Shown frames kept open: the latest, and the two before it that a draw may still sample. */
        const val SHOWN_KEEP = 3

        /** `acquireLatestImage` briefly holds two more images while it skips stale ones. */
        const val ACQUIRE_MARGIN = 2

        /** Frames are passed on, and hosts asked to redraw, at most this often (≈ 40 per second). */
        const val MIN_FRAME_INTERVAL_MILLIS = 25L

        /** How long a paused player keeps its decoder before it is released. */
        const val IDLE_RELEASE_MILLIS = 10_000L

        /**
         * Frames in a row that may go unshown, without an error, before a video is given up on:
         * one to two seconds of a 24–60fps clip. Lone ones go missing normally — before the player
         * has reported the clip's format, or when the RenderThread drops a frame.
         */
        const val MAX_UNDELIVERED_FRAMES = 45

        val FENCE_TIMEOUT: Duration = Duration.ofMillis(100)

        val SRGB: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)

        fun acquireLatest(reader: ImageReader): Image? = try {
            reader.acquireLatestImage()
        } catch (e: IllegalStateException) {
            // Every image is held, or the reader was closed under a late callback.
            null
        }

        /**
         * [image] as a hardware bitmap. The bitmap keeps its own reference to the buffer, so the
         * [HardwareBuffer] object is closed straight away rather than left to the finaliser.
         */
        @RequiresApi(Build.VERSION_CODES.Q)
        fun wrap(image: Image): Bitmap? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) awaitFence(image)
            val buffer = image.hardwareBuffer ?: return null
            return try {
                Bitmap.wrapHardwareBuffer(buffer, SRGB)
            } finally {
                buffer.close()
            }
        }

        /**
         * Waits for whoever wrote [image] to finish. Nothing downstream does: a wrapped bitmap is
         * sampled without its buffer's acquire fence. Decoders rarely leave one pending; the GPU pass
         * usually does, for a millisecond or so.
         */
        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        fun awaitFence(image: Image) {
            try {
                image.fence.use { fence -> if (fence.isValid) fence.await(FENCE_TIMEOUT) }
            } catch (e: Exception) {
                // No fence to be had: carry on, as below API 33.
            }
        }

        fun closeAllImages(images: ArrayDeque<Image>) {
            while (true) {
                val image = images.pollFirst() ?: break
                runCatching { image.close() }
            }
        }

        inline fun safely(what: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                // An exception escaping the worker's looper would take the whole process down.
                Log.w(TAG, "Collage video $what failed", e)
            }
        }
    }
}
