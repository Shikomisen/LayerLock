package com.shikomisen.layerlock.canvas

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadataRetriever
import android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.SizeF
import androidx.annotation.MainThread
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import coil.ImageLoader
import coil.decode.BitmapFactoryDecoder
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Precision
import coil.size.Scale
import coil.size.Size
import coil.size.pxOrElse
import coil.transform.Transformation
import com.shikomisen.layerlock.canvas.collage.CollagePlan
import com.shikomisen.layerlock.scene.BackgroundType
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.CutoutLayer
import com.shikomisen.layerlock.scene.GifLayer
import com.shikomisen.layerlock.scene.ImageLayer
import com.shikomisen.layerlock.scene.Scene
import com.shikomisen.layerlock.scene.VideoLayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Read-only view of decoded media, as the renderer sees it.
 *
 * The renderer is synchronous — it has to be, since it runs inside `lockCanvas`/`unlockCanvasAndPost`
 * on the wallpaper surface — so decoding never happens during a draw. Anything not yet loaded simply
 * returns null and the renderer draws a placeholder for that layer.
 */
interface AssetSource {
    fun bitmap(uri: String): Bitmap?

    /** Animated GIF drawables, which advance themselves between draws. */
    fun drawable(uri: String): Drawable?

    fun intrinsicSize(uri: String): SizeF?

    /**
     * Asks for [uri] to be decoded at about [maxWidth] x [maxHeight], for media a renderer finds it
     * needs mid-draw rather than up front: a collage only decodes the photos it is showing or about
     * to show. Non-blocking, deduplicated, and a no-op for sources that cannot decode.
     *
     * @param video true for a video, whose poster frame is what gets decoded.
     */
    fun request(uri: String, video: Boolean, maxWidth: Int, maxHeight: Int) {}

    /**
     * The latest live frame of a video the host is playing for a collage, or null when it is not
     * playing one (the renderer then uses the poster from [bitmap]). May be hardware-backed.
     */
    fun liveFrame(uri: String): Bitmap? = null

    companion object {
        val Empty: AssetSource = object : AssetSource {
            override fun bitmap(uri: String): Bitmap? = null
            override fun drawable(uri: String): Drawable? = null
            override fun intrinsicSize(uri: String): SizeF? = null
        }
    }
}

/**
 * Decodes and caches the media a scene references.
 *
 * Images are downsampled to the canvas size on decode: a 48-megapixel photo drawn into a 1080-wide
 * canvas costs the same on screen either way, but the full-resolution decode is what actually pushes
 * a wallpaper process over its memory limit.
 */
class SceneAssets(
    context: Context,
    private val scope: CoroutineScope,
    /**
     * Scales the size collage photos are decoded at. 1 for hosts that draw full-screen; the scene
     * library, whose rows are thumbnails a fraction of the screen tall, decodes far smaller. A
     * collage can hold dozens of photos per scene and the library shows every scene at once, so this
     * is what keeps a library of collages from costing hundreds of megabytes.
     */
    private val collageDecodeScale: Float = 1f,
) : AssetSource {

    private val appContext = context.applicationContext

    /**
     * Bumped on the main thread each time an asset finishes decoding.
     *
     * Exposed as Compose state so a draw that reads it is invalidated automatically when media
     * arrives — the editor gets a repaint without the renderer knowing Compose exists.
     */
    private val _generation = mutableIntStateOf(0)
    val generation: State<Int> get() = _generation

    /** Non-Compose hosts (the wallpaper engine) use this to request a redraw instead. */
    @Volatile
    var onAssetLoaded: (() -> Unit)? = null

    private val bitmaps = ConcurrentHashMap<String, Bitmap>()
    private val drawables = ConcurrentHashMap<String, Drawable>()
    private val sizes = ConcurrentHashMap<String, SizeF>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()

    private val imageLoader: ImageLoader = sharedImageLoader(appContext)

    override fun bitmap(uri: String): Bitmap? = bitmaps[uri]?.takeUnless { it.isRecycled }

    override fun drawable(uri: String): Drawable? = drawables[uri]

    override fun intrinsicSize(uri: String): SizeF? = sizes[uri]

    /**
     * Whether every media source the scene references has resolved one way or the other; for a
     * collage, the photos it shows right now.
     */
    fun isSettled(scene: Scene): Boolean =
        sourcesOf(scene).all { (uri, _) -> isResolved(uri) } &&
            collageNeeds(scene, System.currentTimeMillis()).all { isResolved(it.uri) }

    private fun isResolved(uri: String): Boolean =
        bitmaps.containsKey(uri) || drawables.containsKey(uri) || failed.contains(uri)

    /** Kicks off decoding for everything [scene] references. Safe to call on every scene change. */
    fun prepare(scene: Scene) {
        val maxWidth = scene.canvas.width
        val maxHeight = scene.canvas.height
        val sources = sourcesOf(scene)
        // Cumulative: one SceneAssets can serve many scenes (the library's rows), and a photo one
        // scene uses as a plain layer must not be evicted because another scene's collage also
        // shows it.
        pinned = pinned + sources.map { it.first }
        sources.forEach { (uri, kind) -> load(uri, kind, maxWidth, maxHeight) }
        collageNeeds(scene, System.currentTimeMillis()).forEach { need ->
            request(need.uri, need.video, need.maxWidth, need.maxHeight)
        }
    }

    // -- Collage media ------------------------------------------------------------------------
    //
    // A collage can hold dozens of photos, far more than fit in memory decoded at once, so its
    // photos are not loaded up front like other media. The renderer requests the handful it needs
    // (on screen, mid-transition, next up) as it draws, and once their total size passes
    // [collageBudgetBytes] the least recently requested are dropped, except the ones in use: any
    // requested within [COLLAGE_IN_USE_MILLIS] of the newest request. Bitmaps are dropped, never
    // recycled: a draw on another thread may still hold one, and the garbage collector knows when
    // it is free.
    //
    // The in-use window is what stops thrashing. If what the current draws need exceeds the budget,
    // a byte cap alone would evict photos still on screen, whose reload redraws everything, which
    // requests them again, which evicts others — a decode loop. Over budget with everything in use,
    // the cache simply stays over budget until some of it stops being requested.
    //
    // The window is measured back from the newest request, not from now, because hosts stop
    // drawing while a collage holds still, for anything from 5 seconds to 10 minutes. Nothing is
    // requested during a hold, so measured from now, the photos on screen would age out of the
    // window mid-hold, and a decode finishing then (a slow video poster, say) would evict them for
    // the next draw to find gone. The newest request came from the latest draw, and what that draw
    // asked for is what is on screen, however long ago it was. While draws keep coming, the window
    // moves with them, so photos the collage has moved on from still age out.

    /** Uris ever prepared as ordinary layer/background media. Never evicted. */
    @Volatile
    private var pinned: Set<String> = emptySet()

    private class CollageEntry(var bytes: Long = 0L, var requestedAt: Long = 0L)

    /** Collage-requested uris, least recently requested first. Guarded by itself. */
    private val collageLru = LinkedHashMap<String, CollageEntry>(32, 0.75f, true)
    private var collageBytes = 0L

    /** Uptime of the newest [request], which the in-use window is measured back from. Guarded by [collageLru]. */
    private var lastRequestAt = 0L

    private val collageBudgetBytes: Long =
        (Runtime.getRuntime().maxMemory() / 5).coerceIn(32L shl 20, 160L shl 20)

    override fun request(uri: String, video: Boolean, maxWidth: Int, maxHeight: Int) {
        val now = SystemClock.uptimeMillis()
        synchronized(collageLru) {
            // A get on an access-ordered map is what marks the entry recently used.
            (collageLru[uri] ?: CollageEntry().also { collageLru[uri] = it }).requestedAt = now
            lastRequestAt = now
        }
        if (isResolved(uri)) return
        val width = (maxWidth * collageDecodeScale).toInt().coerceAtLeast(MIN_COLLAGE_DECODE_PX)
        val height = (maxHeight * collageDecodeScale).toInt().coerceAtLeast(MIN_COLLAGE_DECODE_PX)
        load(uri, if (video) MediaKind.VIDEO else MediaKind.IMAGE, width, height, collage = true)
    }

    private fun recordCollageLoad(uri: String) {
        val bytes = bitmaps[uri]?.allocationByteCount?.toLong() ?: 0L
        synchronized(collageLru) {
            val entry = collageLru[uri] ?: CollageEntry(requestedAt = SystemClock.uptimeMillis()).also {
                collageLru[uri] = it
            }
            collageBytes += bytes - entry.bytes
            entry.bytes = bytes
            trimCollage()
        }
    }

    /**
     * Drops the least recently requested collage photos not in use until the total fits the budget.
     * Called with [collageLru] held.
     */
    private fun trimCollage() {
        if (collageBytes <= collageBudgetBytes) return
        // Back from the newest request, not from now, so a long hold cannot age out what is on
        // screen (see the section comment).
        val inUseSince = lastRequestAt - COLLAGE_IN_USE_MILLIS
        val iterator = collageLru.entries.iterator()
        while (collageBytes > collageBudgetBytes && iterator.hasNext()) {
            val (uri, entry) = iterator.next()
            // Access order means everything after the first in-use entry is in use too.
            if (entry.requestedAt >= inUseSince) break
            if (uri in pinned || entry.bytes == 0L) continue
            iterator.remove()
            collageBytes -= entry.bytes
            bitmaps.remove(uri)
            sizes.remove(uri)
        }
    }

    private class CollageNeed(val uri: String, val video: Boolean, val maxWidth: Int, val maxHeight: Int)

    private fun collageNeeds(scene: Scene, timeMillis: Long): List<CollageNeed> =
        CollagePlan.collagesOf(scene).flatMap { layer ->
            val plan = CollagePlan.of(layer)
            plan.urisNeeded(timeMillis).map { (uri, kind) ->
                CollageNeed(uri, kind == CollageMediaKind.VIDEO, plan.decodeWidth, plan.decodeHeight)
            }
        }

    private fun sourcesOf(scene: Scene): List<Pair<String, MediaKind>> = buildList {
        scene.background.sourceUri?.let { uri ->
            when (scene.background.type) {
                BackgroundType.IMAGE -> add(uri to MediaKind.IMAGE)
                BackgroundType.VIDEO -> add(uri to MediaKind.VIDEO)
                else -> Unit
            }
        }
        scene.layers.forEach { layer ->
            when (layer) {
                is ImageLayer -> add(layer.sourceUri to MediaKind.IMAGE)
                is GifLayer -> add(layer.sourceUri to MediaKind.GIF)
                is VideoLayer -> add(layer.sourceUri to MediaKind.VIDEO)
                is CutoutLayer -> add((layer.cutoutUri ?: layer.sourceUri) to MediaKind.IMAGE)
                else -> Unit
            }
        }
    }

    private fun load(uri: String, kind: MediaKind, maxWidth: Int, maxHeight: Int, collage: Boolean = false) {
        if (isResolved(uri)) return
        if (!inFlight.add(uri)) return

        scope.launch {
            val loaded = runCatching {
                when (kind) {
                    MediaKind.VIDEO -> loadVideoPoster(uri, maxWidth, maxHeight)
                    MediaKind.GIF -> loadAnimated(uri, maxWidth, maxHeight)
                    // Collage slots crop to fill, so the decode must cover the slot on both axes.
                    MediaKind.IMAGE -> loadStill(uri, maxWidth, maxHeight, fill = collage)
                }
            }.getOrDefault(false)

            inFlight.remove(uri)
            if (loaded && collage) recordCollageLoad(uri)
            if (!loaded) {
                failed.add(uri)
            } else {
                withContext(Dispatchers.Main) {
                    _generation.intValue++
                    onAssetLoaded?.invoke()
                }
            }
        }
    }

    private suspend fun loadStill(uri: String, maxWidth: Int, maxHeight: Int, fill: Boolean = false): Boolean {
        val result = imageLoader.execute(imageRequest(uri, maxWidth, maxHeight, fill))
        val bitmap = (result as? SuccessResult)?.drawable?.let { it as? BitmapDrawable }?.bitmap
            ?: return false
        bitmaps[uri] = bitmap
        sizes[uri] = SizeF(bitmap.width.toFloat(), bitmap.height.toFloat())
        return true
    }

    private suspend fun loadAnimated(uri: String, maxWidth: Int, maxHeight: Int): Boolean {
        val result = imageLoader.execute(imageRequest(uri, maxWidth, maxHeight))
        val drawable = (result as? SuccessResult)?.drawable ?: return false

        // A still GIF (single frame) decodes to a plain bitmap; treat it as an image.
        if (drawable is BitmapDrawable) {
            bitmaps[uri] = drawable.bitmap
            sizes[uri] = SizeF(drawable.bitmap.width.toFloat(), drawable.bitmap.height.toFloat())
            return true
        }

        withContext(Dispatchers.Main) {
            drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
            // Published here, on the main thread, with the start decided in the same step: a
            // [setAnimationsRunning] between the two could otherwise miss this drawable, and leave
            // it stopped when it should run, or running when it should not.
            drawables[uri] = drawable
            if (animationsRunning) (drawable as? Animatable)?.start()
        }
        sizes[uri] = SizeF(drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        return true
    }

    /**
     * Video layers are drawn live by the surface that owns them (an ExoPlayer texture in the editor
     * and lock screen, a GL quad in the wallpaper engine). The poster frame decoded here is what the
     * shared canvas renderer falls back to — which is also exactly what a PNG export needs.
     */
    private suspend fun loadVideoPoster(
        uri: String,
        maxWidth: Int,
        maxHeight: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(appContext, Uri.parse(uri))
            // getFrameAtTime decodes at the video's native resolution — a 4K source costs ~33MB for
            // a frame that gets drawn into a 1080-wide canvas. Everything else here is downsampled
            // on decode (see the class doc); posters were the one path that was not.
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(0, OPTION_CLOSEST_SYNC, maxWidth, maxHeight)
            } else {
                retriever.getFrameAtTime(0)
            } ?: return@withContext false
            bitmaps[uri] = frame
            sizes[uri] = SizeF(frame.width.toFloat(), frame.height.toFloat())
            true
        } catch (e: Exception) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun imageRequest(uri: String, maxWidth: Int, maxHeight: Int, fill: Boolean = false): ImageRequest =
        ImageRequest.Builder(appContext)
            .data(uri)
            // Hardware bitmaps cannot be read back, and both PNG export and the GL uploader need to.
            .allowHardware(false)
            .size(Size(maxWidth, maxHeight))
            .scale(if (fill) Scale.FILL else Scale.FIT)
            .apply {
                if (!fill) return@apply
                // Collage photos are stills, but the photo picker's "images" include animated GIFs,
                // which the shared loader's animated decoders would turn into a drawable that
                // [loadStill] cannot use. The plain decoder gives the first frame instead.
                decoderFactory(BitmapFactoryDecoder.Factory())
                // An explicit size otherwise means EXACT, which scales a photo *up* to fill the
                // slot: a 640x480 screenshot in a full-screen slot became 3200x2400. Inexact only
                // ever scales down; the slot's draw makes up the rest at no memory cost.
                precision(Precision.INEXACT)
                // Filling bounds only the side the slot fits; this bounds the side it crops.
                transformations(CollageDecodeCap)
            }
            .build()

    /** Whether animated GIFs should be running. Read and written on the main thread only. */
    private var animationsRunning = true

    /**
     * Stops every animated GIF, or starts them all again. While stopped, GIFs decoded from then on
     * start stopped too, and start once this is called with true. Running by default.
     *
     * For the wallpaper engine, while it is invisible or in battery saver's static mode. Not
     * drawing is not enough to stop a GIF there: on a hardware canvas, drawing an
     * `AnimatedImageDrawable` hands its animation to the RenderThread, which from then on redraws
     * it at the GIF's own frame rate with no main-thread involvement. Only [Animatable.stop] ends
     * that.
     */
    @MainThread
    fun setAnimationsRunning(running: Boolean) {
        animationsRunning = running
        drawables.values.forEach { drawable ->
            val animatable = drawable as? Animatable ?: return@forEach
            if (running) animatable.start() else animatable.stop()
        }
    }

    @MainThread
    fun release() {
        drawables.values.forEach { (it as? Animatable)?.stop() }
        drawables.clear()
        bitmaps.clear()
        sizes.clear()
        inFlight.clear()
        failed.clear()
        pinned = emptySet()
        synchronized(collageLru) {
            collageLru.clear()
            collageBytes = 0L
            lastRequestAt = 0L
        }
    }

    private enum class MediaKind { IMAGE, GIF, VIDEO }

    companion object {

        /**
         * A collage photo requested within this long of the newest request is in use and never
         * evicted. Being measured from the newest request rather than from now, it need not outlast
         * a hold (see the collage section comment). It only has to be comfortably longer than the
         * gap between draws during a transition, so a photo the last few frames asked for stays
         * even if the very latest did not, and short enough that photos the collage has moved on
         * from become evictable a few seconds into drawing again.
         */
        private const val COLLAGE_IN_USE_MILLIS = 4_000L

        private const val MIN_COLLAGE_DECODE_PX = 32

        /**
         * A collage still may keep this many times its slot's requested pixels.
         *
         * Decoded to fill, a photo's fitted side matches the slot, so its pixel count is the slot's
         * times how far its shape is from the slot's. Up to 2x, which covers a 4:3 or 16:9 photo
         * in a square slot, it keeps every pixel. Further off, it is shrunk until it fits. A 4:3
         * photo in a full-screen portrait slot (3x off) keeps 82% of the slot's resolution, at
         * 21MB instead of 31MB. What is shrunk is mostly overhang the slot crops away anyway.
         */
        private const val COLLAGE_PIXEL_CAP_FACTOR = 2L

        /**
         * The pixel cap never drops below a 1080p frame, about 8MB. Coil's fill decode keeps a
         * normally shaped photo near slot size, so small slots rarely reach this at all. Below
         * it, shrinking would save little memory, cost a copy of the whole bitmap, and lose the
         * detail a Ken Burns zoom draws on.
         */
        private const val MIN_COLLAGE_PIXEL_CAP = 1920L * 1080L

        /**
         * A collage still's longest edge, whatever its pixel count. The editor and lock screen draw
         * on hardware canvases, where each photo is its own GPU texture, and a bitmap past the GPU's
         * maximum texture size is not drawn at all. 4096 is within practically every Android GPU's
         * limit. Slots are at most 2400px, so only photos far from their slot's shape (panoramas)
         * ever reach it.
         */
        private const val MAX_COLLAGE_EDGE_PX = 4096

        /**
         * Scales a decoded collage still down to [COLLAGE_PIXEL_CAP_FACTOR] times its slot's pixels
         * (at least [MIN_COLLAGE_PIXEL_CAP]) and [MAX_COLLAGE_EDGE_PX] on its longest edge.
         *
         * Filling a slot bounds only the side the slot fits. The side it crops has no limit of
         * its own, so without this a photo far wider or taller than its slot keeps every pixel of
         * the overhang: a 12000x2000 panorama decodes at full size, 96MB, past what a GPU can hold
         * as one texture (capped, it is about 4096x682, 11MB). The scale is uniform, so the photo keeps
         * its shape and the slot crops it the same way.
         *
         * This is a Coil transformation, not a step after [loadStill]'s decode, because Coil's
         * memory cache stores what a request returns. Shrunk afterwards, the full-size decode would
         * stay in that cache beside the copy, and every host showing the collage would make its own
         * copy. As a transformation, the cache holds only the capped bitmap, and hosts asking for
         * the same size share it.
         */
        private object CollageDecodeCap : Transformation {
            override val cacheKey: String = "com.shikomisen.layerlock.CollageDecodeCap(2x,1080p,4096)"

            override suspend fun transform(input: Bitmap, size: Size): Bitmap {
                val requestedPixels = size.width.pxOrElse { input.width }.toLong() *
                    size.height.pxOrElse { input.height }
                val maxPixels = maxOf(COLLAGE_PIXEL_CAP_FACTOR * requestedPixels, MIN_COLLAGE_PIXEL_CAP)
                val scale = minOf(
                    sqrt(maxPixels.toDouble() / (input.width.toLong() * input.height)),
                    MAX_COLLAGE_EDGE_PX.toDouble() / maxOf(input.width, input.height),
                )
                if (scale >= 1.0) return input
                // Rounded down, so the result is within both caps. Filtered, because a nearest-pixel
                // shrink aliases fine detail. It keeps the decode's ARGB_8888 (hardware bitmaps are
                // off for these requests), so export and the GL uploader can still read it back.
                return Bitmap.createScaledBitmap(
                    input,
                    (input.width * scale).toInt().coerceAtLeast(1),
                    (input.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            }
        }

        /**
         * One [ImageLoader] for the whole process.
         *
         * This must never become per-instance again. A Coil `ImageLoader` sizes its bitmap memory
         * cache at a *percentage of the heap* (~25%), so every extra instance claims another quarter
         * of the budget for itself. [SceneAssets] is constructed per editor ViewModel, per library
         * ViewModel, per lock-screen Activity, per wallpaper engine and once per widget update — four
         * live instances was enough to exhaust a 256MB heap on its own, which is what turned every
         * unrelated allocation in the app into an OutOfMemoryError.
         */
        @Volatile
        private var shared: ImageLoader? = null

        private fun sharedImageLoader(appContext: Context): ImageLoader =
            shared ?: synchronized(this) {
                shared ?: ImageLoader.Builder(appContext)
                    .components {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            add(ImageDecoderDecoder.Factory())
                        } else {
                            add(GifDecoder.Factory())
                        }
                    }
                    .build()
                    .also { shared = it }
            }
    }
}
