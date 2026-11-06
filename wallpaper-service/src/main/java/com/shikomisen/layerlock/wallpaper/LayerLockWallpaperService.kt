package com.shikomisen.layerlock.wallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.PorterDuff
import android.graphics.RenderNode
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import com.shikomisen.layerlock.canvas.AssetSource
import com.shikomisen.layerlock.canvas.ClockFormatter
import com.shikomisen.layerlock.canvas.SceneAssets
import com.shikomisen.layerlock.canvas.SceneCanvasRenderer
import com.shikomisen.layerlock.canvas.VideoPlayers
import com.shikomisen.layerlock.canvas.WidgetDataSource
import com.shikomisen.layerlock.canvas.WidgetSnapshot
import com.shikomisen.layerlock.canvas.collage.CollagePlan
import com.shikomisen.layerlock.canvas.collage.CollageVideoFrames
import com.shikomisen.layerlock.data.AppSettings
import com.shikomisen.layerlock.data.LayerLockGraph
import com.shikomisen.layerlock.scene.BackgroundType
import com.shikomisen.layerlock.scene.ClockLayer
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.CollageTransition
import com.shikomisen.layerlock.scene.GifLayer
import com.shikomisen.layerlock.scene.Scene
import com.shikomisen.layerlock.scene.ScenePresets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The live wallpaper (§8 Phase 2).
 *
 * Wraps the same [SceneCanvasRenderer] the editor uses — no second renderer, no drift between what
 * the user designed and what their home screen shows.
 */
class LayerLockWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = SceneWallpaperEngine()

    /**
     * Rendering engine for one wallpaper surface.
     *
     * The single most important thing this class does is **stop drawing**. Live wallpapers are the
     * top battery-complaint category in this app class (§11/§12), and the fix is not micro-optimising
     * the draw call — it is not making it at all. So: nothing is drawn while the surface is invisible,
     * a static scene is drawn once and then left alone, and a scene whose only moving part is a clock
     * sleeps until the minute actually changes rather than running a frame loop.
     *
     * Collages follow the same rule. Which photo is where is a pure function of the time, so through
     * the hold between changes the engine sleeps until the next transition starts
     * ([CollagePlan.millisUntilNextChange]), and runs a frame loop only while a slot is actually
     * mid-transition or a collage video is actually playing. The one exception is a collage with Ken
     * Burns on: its photos drift continuously, so it is a frame loop (at `maxFps`) for as long as the
     * home screen is visible. That is why it is off by default and labelled as costing battery.
     */
    private inner class SceneWallpaperEngine : Engine() {

        private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        private val handler = Handler(Looper.getMainLooper())
        private val renderer = SceneCanvasRenderer()
        private val widgetDataSource = WidgetDataSource(this@LayerLockWallpaperService)
        private val assets = SceneAssets(this@LayerLockWallpaperService, scope)

        private var scene: Scene? = null

        /** [scene] as it is drawn: the same, except in static mode (see [staticCuts]). */
        private var drawnScene: Scene? = null
        private var settings = AppSettings()
        private var widgets = WidgetSnapshot()
        private var widgetsJob: Job? = null

        private var isVisible = false

        /**
         * Between onSurfaceCreated and onSurfaceDestroyed. Visibility and the surface's size outlive
         * the surface itself, and a draw attempted on a destroyed one does not just fail: both lock
         * paths sleep in `BaseSurfaceHolder`'s retry throttle (up to 100ms each) on the main thread.
         */
        private var surfaceAlive = false
        private var surfaceWidth = 0
        private var surfaceHeight = 0

        /**
         * Whether the scene flow has produced a value yet (`null` counts).
         *
         * Nothing may be drawn before it has. `lockCanvas` connects the surface's BufferQueue to the
         * CPU producer, and `eglCreateWindowSurface` on an already-connected surface fails — which
         * latches [glUnavailable] for the rest of the session and silently downgrades a video
         * wallpaper to its poster frame. The scene arrives asynchronously, so drawing a placeholder
         * first is exactly how a video scene loses GL before it ever gets to ask for it.
         */
        private var sceneLoaded = false

        private var gl: GlWallpaperRenderer? = null
        private var glUnavailable = false
        private var player: ExoPlayer? = null
        private var videoSize = VideoSize.UNKNOWN

        private var overlayBitmap: Bitmap? = null
        private var overlayKey: String? = null

        /** Uptime of the last overlay render, for the rate cap in [drawWithGl]. */
        private var overlayRenderedAt = 0L

        /**
         * The canvas producer this engine's surface is committed to, and the [Surface] object it was
         * committed on. See [CanvasProducer] for why it can never change back.
         */
        private var canvasProducer: CanvasProducer? = null
        private var canvasProducerSurface: Surface? = null

        /** Whether this scene's "collage on the software canvas" note has been logged yet. */
        private var softwareCollageLogged = false

        /**
         * API 29+: this engine's own HWUI renderer onto the wallpaper surface, which every canvas
         * scene is drawn through. Unlike `lockCanvas`/`lockHardwareCanvas`, which commit the surface
         * to their producer for the engine's life (see [CanvasProducer]), a [HardwareRenderer] can
         * be *destroyed*, which disconnects it — so the surface can always be handed to the GL video
         * path afterwards. Without it, switching the home scene from a collage (or any canvas scene)
         * to a video background left the video as a still poster until the wallpaper was re-applied.
         */
        private var surfaceRenderer: Any? = null
        private var surfaceRendererRoot: Any? = null
        private var surfaceRendererSurface: Surface? = null

        /** Set if the renderer could not be used on this surface; the lock paths take over. */
        private var surfaceRendererFailed = false

        /** Whether a skipped frame (see [drawWithSurfaceRenderer]) has been logged on this engine. */
        private var sceneRenderErrorLogged = false

        /**
         * Live frames for the scene's collage videos. Exists only while they can actually be seen:
         * the scene has collage video, static mode is off, and the surface is on the hardware canvas
         * — the only canvas that can draw the hardware bitmaps the frames arrive as. The GL path's
         * overlay is a software bitmap, so collage videos over a video background show posters.
         */
        private var collageVideo: CollageVideoFrames? = null

        /** [assets] with [collageVideo]'s frames as live frames, made once per [collageVideo]. */
        private var liveAssets: AssetSource? = null

        /** The uris [collageVideo] was last told to play, so visibility changes can pause the same set. */
        private var playingCollageUris: Set<String> = emptySet()

        /**
         * In static mode, the end of the transition window the pending draw was scheduled for (see
         * [frameTime]); [NO_TIME] otherwise.
         */
        private var staticCutAt = NO_TIME

        /** Uptime at which [drawRunnable] is due, or [NOT_SCHEDULED]. See [scheduleDraw]. */
        private var drawDueAt = NOT_SCHEDULED

        /** Uptime of the last draw, so collage video frames can be held to [AppSettings.maxFps]. */
        private var lastDrawAt = 0L

        private val drawRunnable = Runnable {
            drawDueAt = NOT_SCHEDULED
            drawFrame()
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(false)
            assets.onAssetLoaded = { requestDraw() }

            val sceneRepository = LayerLockGraph.sceneRepository(this@LayerLockWallpaperService)
            val settingsRepository = LayerLockGraph.settingsRepository(this@LayerLockWallpaperService)

            scope.launch {
                combine(sceneRepository.library, settingsRepository.settings) { library, appSettings ->
                    // The home surface is what a wallpaper actually paints; the lock scene is the
                    // fallback so a user who only configured a lock scene still sees it.
                    (library.activeHomeScene ?: library.activeLockScene) to appSettings
                }.collect { (activeScene, appSettings) ->
                    onSceneChanged(activeScene, appSettings)
                }
            }
        }

        private fun onSceneChanged(newScene: Scene?, newSettings: AppSettings) {
            val previous = scene
            sceneLoaded = true
            scene = newScene
            drawnScene = newScene?.let { if (newSettings.staticMode) staticCuts(it) else it }
            settings = newSettings
            setAnimating(isVisible)
            widgets = widgetDataSource.current()
            overlayKey = null
            staticCutAt = NO_TIME
            softwareCollageLogged = false

            newScene?.let { assets.prepare(it) }

            // Players for clips the new scene does not show — or static mode does not play — go now,
            // not at the next draw, which may be hours away if the wallpaper is out of sight.
            if (newScene == null || newSettings.staticMode || !hasCollageVideo(newScene)) {
                releaseCollageVideo()
            }

            val backgroundChanged = previous?.background?.sourceUri != newScene?.background?.sourceUri ||
                previous?.background?.type != newScene?.background?.type
            if (backgroundChanged || newSettings.staticMode) {
                teardownVideo()
            }
            if (backgroundChanged) {
                // A different background earns a fresh GL attempt. Latching [glUnavailable] exists to
                // stop a broken GL stack being retried every frame, not to condemn the rest of the
                // session over one failure — which is how a transient failure turned into "video
                // never works again until the wallpaper is re-applied".
                glUnavailable = false
            }
            setUpSurfaceIfNeeded()
            requestDraw()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            isVisible = visible
            widgetsJob?.cancel()
            widgetsJob = null
            if (visible) {
                // Live widget data only while someone can see it: the battery receiver, and the
                // redraws a change triggers, end with the collection.
                widgetsJob = scope.launch {
                    widgetDataSource.snapshots().collect { snapshot ->
                        widgets = snapshot
                        requestDraw()
                    }
                }
                player?.play()
                setAnimating(true)
                // No collage-video update here: the set from the last draw may be hours stale (or
                // from the previous scene) and would start players for clips no longer on screen.
                // The draw below syncs the right set straight away.
                requestDraw()
            } else {
                // Everything stops: no frame callbacks, no decoding, no wake-ups.
                cancelScheduledDraw()
                player?.pause()
                setAnimating(false)
                // Paused, not released: the same clips are back on screen the moment the home
                // screen is, and the next draw releases any that are not.
                collageVideo?.update(playingCollageUris, playing = false)
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            surfaceAlive = true
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            surfaceAlive = true
            surfaceWidth = width
            surfaceHeight = height
            gl?.resize(width, height)
            // Rebuilt on the next draw, against whatever Surface the holder has now.
            releaseSurfaceRenderer()
            surfaceRendererFailed = false
            releaseOverlayBitmap()
            setUpSurfaceIfNeeded()
            requestDraw()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            surfaceAlive = false
            cancelScheduledDraw()
            releaseCollageVideo()
            releaseSurfaceRenderer()
            surfaceRendererFailed = false
            teardownVideo()
            // A fresh surface deserves a fresh attempt: the usual reason GL failed is a property of
            // the surface we are now discarding, not of the device.
            glUnavailable = false
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            cancelScheduledDraw()
            releaseCollageVideo()
            releaseSurfaceRenderer()
            teardownVideo()
            assets.release()
            releaseOverlayBitmap()
            scope.cancel()
            super.onDestroy()
        }

        // -- Video ----------------------------------------------------------------------------

        private fun usesVideoBackground(): Boolean {
            val current = scene ?: return false
            return !settings.staticMode &&
                current.background.type == BackgroundType.VIDEO &&
                !current.background.sourceUri.isNullOrBlank() &&
                !glUnavailable
        }

        private fun setUpSurfaceIfNeeded() {
            if (!usesVideoBackground()) {
                val current = scene
                // Why a video scene fell back to the static canvas is otherwise invisible from
                // outside the process, and it has several independent causes.
                Log.i(
                    TAG,
                    "No video path: staticMode=${settings.staticMode} " +
                        "type=${current?.background?.type} " +
                        "hasUri=${!current?.background?.sourceUri.isNullOrBlank()} " +
                        "glUnavailable=$glUnavailable",
                )
                teardownVideo()
                return
            }
            if (gl?.isReady == true || surfaceWidth <= 0 || surfaceHeight <= 0) {
                Log.i(TAG, "Video setup deferred: ready=${gl?.isReady} size=${surfaceWidth}x$surfaceHeight")
                return
            }

            // Our HWUI renderer may hold the surface; destroying it disconnects, so GL can connect.
            releaseSurfaceRenderer()
            val renderer = GlWallpaperRenderer(surfaceHolder.surface, surfaceWidth, surfaceHeight)
            if (!renderer.initialise()) {
                // One failure is enough — fall back to the canvas path for the rest of this session
                // rather than retrying a broken GL stack on every frame.
                glUnavailable = true
                gl = null
                return
            }
            gl = renderer
            Log.i(TAG, "GL video path active at ${surfaceWidth}x$surfaceHeight")

            val texture = renderer.surfaceTexture ?: return
            texture.setDefaultBufferSize(surfaceWidth, surfaceHeight)
            texture.setOnFrameAvailableListener { handler.post { drawFrame() } }

            val source = scene?.background?.sourceUri ?: return
            // A wallpaper that makes noise is a bug, not a feature — and so is one that decodes audio
            // nobody hears. Built without audio, so no decoder or AudioTrack exists for it at all.
            player = VideoPlayers.build(this@LayerLockWallpaperService, withAudio = false).apply {
                setMediaItem(MediaItem.fromUri(source))
                repeatMode = if (scene?.background?.loop != false) {
                    Player.REPEAT_MODE_ONE
                } else {
                    Player.REPEAT_MODE_OFF
                }
                setVideoSurface(Surface(texture))
                addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(size: VideoSize) {
                        // Qualified: inside `apply` on the player, the bare name would resolve to
                        // the player's own read-only videoSize.
                        this@SceneWallpaperEngine.videoSize = size
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        // While the clip plays, its frames drive repaints (see [scheduleNextFrame]).
                        // When it stops — a clip that does not loop has ended, or it is buffering —
                        // nothing else would: the clock and a collage mid-transition would freeze on
                        // the last video frame. One draw hands the scheduling back to the timer.
                        if (!isPlaying) requestDraw()
                    }
                })
                prepare()
                playWhenReady = isVisible
            }
        }

        private fun teardownVideo() {
            player?.release()
            player = null
            gl?.release()
            gl = null
            videoSize = VideoSize.UNKNOWN
        }

        // -- Drawing --------------------------------------------------------------------------

        private fun requestDraw() {
            if (!isVisible) return
            scheduleDraw(0L)
        }

        /**
         * Runs [drawRunnable] in [delayMillis], unless it is already due sooner.
         *
         * Keeping the earlier of the two is what lets several sources ask for draws — the frame loop,
         * collage video frames, asset loads — without any of them pushing back a draw another needs,
         * and without two draws where one will do.
         */
        private fun scheduleDraw(delayMillis: Long) {
            val due = SystemClock.uptimeMillis() + delayMillis.coerceAtLeast(0L)
            if (drawDueAt != NOT_SCHEDULED && drawDueAt <= due) return
            handler.removeCallbacks(drawRunnable)
            handler.postAtTime(drawRunnable, due)
            drawDueAt = due
        }

        private fun cancelScheduledDraw() {
            handler.removeCallbacks(drawRunnable)
            drawDueAt = NOT_SCHEDULED
        }

        private fun drawFrame() {
            if (!isVisible || !surfaceAlive || surfaceWidth <= 0 || surfaceHeight <= 0) return
            // See [sceneLoaded]: a canvas draw here would cost a video scene its GL surface.
            if (!sceneLoaded) return
            val current = drawnScene ?: placeholderScene()
            val now = frameTime()
            lastDrawAt = SystemClock.uptimeMillis()

            if (usesVideoBackground() && gl?.isReady == true) {
                // The overlay is a software bitmap, which cannot draw a live (hardware) frame, so
                // players here would decode for nobody: collage videos show their posters.
                releaseCollageVideo()
                drawWithGl(current, now)
            } else {
                drawWithCanvas(current, now)
            }

            scheduleNextFrame(current, now)
        }

        /**
         * The wall-clock time to draw at: now — or, when this draw is the static-mode cut that
         * [scheduleNextFrame] booked, the end of that transition window if the wall clock has not
         * quite reached it. Handler delays run on the uptime clock, which the wall clock can drift
         * from by a few ms; a time at or after the window's end guarantees its slot is drawn settled
         * on the new photo, whichever transition it was given.
         */
        private fun frameTime(): Long {
            val now = System.currentTimeMillis()
            val cut = staticCutAt
            staticCutAt = NO_TIME
            return if (cut != NO_TIME && cut - now in 1..STATIC_CUT_SLACK_MS) cut else now
        }

        private fun drawWithGl(current: Scene, now: Long) {
            val glRenderer = gl ?: return
            val lock = portraitLock()
            glRenderer.setContentRotation(lock.degrees)
            glRenderer.setBackgroundFraming(
                current.background.offsetX,
                current.background.offsetY,
                current.background.zoom,
            )
            val moving = overlayMoving(current, now)
            val key = overlayContentKey(current, now, moving)
            // A moving overlay (a GIF, a collage mid-transition) is re-rendered in software and
            // re-uploaded as a full-screen texture, so it is held to the user's frame cap rather than
            // the video's rate: a 60fps clip would otherwise double the work for motion nobody asked
            // to be that smooth. Three quarters of the interval is the threshold, not the whole of it,
            // so a 30fps clip under a 30fps cap does not alias into skipping every few frames.
            val renderDue = !moving || overlayKey == null ||
                SystemClock.uptimeMillis() - overlayRenderedAt >= frameIntervalMillis() * 3 / 4
            if (key != overlayKey && renderDue) {
                glRenderer.setOverlay(renderOverlay(current, lock, now))
                overlayKey = key
                overlayRenderedAt = SystemClock.uptimeMillis()
            }
            val drawn = glRenderer.drawFrame(videoSize.width, videoSize.height)
            if (!drawn) {
                glUnavailable = true
                teardownVideo()
                drawWithCanvas(current, now)
            }
        }

        private fun drawWithCanvas(current: Scene, now: Long) {
            // API 29+: our own renderer, unless this surface was already committed to a lock path
            // (mixing producers on one surface is what wedges it) or the renderer failed here.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                committedCanvasProducer() == null &&
                !surfaceRendererFailed &&
                drawWithSurfaceRenderer(current, now)
            ) {
                syncCollageVideo(current, now, hardware = true)
                return
            }

            val holder = surfaceHolder
            val hasCollage = CollagePlan.collagesOf(current).isNotEmpty()
            var canvas: Canvas? = null
            var hardware = false
            try {
                canvas = lockSceneCanvas(holder, wantsHardware = hasCollage)
                if (canvas != null) {
                    hardware = canvas.isHardwareAccelerated
                    if (hardware) {
                        // A hardware canvas does not keep the buffer's previous contents, so
                        // anything the scene leaves undrawn would otherwise be whatever the buffer
                        // last held. On the GPU this is a clear, not a pass over every pixel.
                        canvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
                    }
                    drawScene(canvas, current, frameFor(now))
                }
            } catch (e: IllegalArgumentException) {
                // The surface can go away between the visibility check and lockCanvas.
            } finally {
                if (canvas != null) {
                    runCatching { holder.unlockCanvasAndPost(canvas) }
                }
            }
            if (canvas == null) return

            syncCollageVideo(current, now, hardware)
            if (hasCollage && !hardware && !softwareCollageLogged) {
                softwareCollageLogged = true
                Log.i(
                    TAG,
                    "Collage on the software canvas: this surface took lockCanvas first (an " +
                        "earlier non-collage scene, or no hardware canvas). It animates, at more " +
                        "CPU per frame, and its videos show posters until the engine is recreated.",
                )
            }
        }

        /**
         * Draws through [surfaceRenderer], creating it on first use. Returns false — and marks the
         * renderer unusable for this surface — if it could not draw, so the caller falls back to the
         * lock paths.
         */
        @RequiresApi(Build.VERSION_CODES.Q)
        private fun drawWithSurfaceRenderer(current: Scene, now: Long): Boolean {
            val surface = surfaceHolder.surface
            if (surface == null || !surface.isValid) return false
            val renderer: HardwareRenderer
            val root: RenderNode
            try {
                var existing = surfaceRenderer as HardwareRenderer?
                var existingRoot = surfaceRendererRoot as RenderNode?
                if (existing == null || existingRoot == null || surfaceRendererSurface !== surface) {
                    releaseSurfaceRenderer()
                    existingRoot = RenderNode("LayerLockWallpaper")
                    existing = HardwareRenderer().apply {
                        setContentRoot(existingRoot)
                        setSurface(surface)
                        // The scene always paints every pixel (cleared first, below).
                        isOpaque = true
                    }
                    surfaceRenderer = existing
                    surfaceRendererRoot = existingRoot
                    surfaceRendererSurface = surface
                    Log.i(TAG, "Canvas path for this surface: RENDERER (releasable)")
                }
                renderer = existing
                root = existingRoot
                // Stopped while hidden (see [setAnimating]); a draw means we are visible again.
                renderer.start()
            } catch (e: RuntimeException) {
                return rendererUnavailable(e)
            }

            root.setPosition(0, 0, surfaceWidth, surfaceHeight)
            val canvas = root.beginRecording(surfaceWidth, surfaceHeight)
            try {
                canvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
                drawScene(canvas, current, frameFor(now))
            } catch (e: RuntimeException) {
                // A problem with this frame's *content* (a bad bitmap, say), not with the renderer:
                // skip the frame and keep the renderer. Falling through to the lock paths here would
                // commit the surface to them for good — and an error that repeats would then crash
                // the process from there, which reverts the user's wallpaper to the system default.
                if (!sceneRenderErrorLogged) {
                    sceneRenderErrorLogged = true
                    Log.w(TAG, "Scene draw failed; skipping the frame", e)
                }
                return true
            } finally {
                root.endRecording()
            }

            val result = try {
                // Not waiting for present keeps the main thread free; RenderThread back-pressure
                // already stops this running ahead of the display.
                renderer.createRenderRequest().setWaitForPresent(false).syncAndDraw()
            } catch (e: RuntimeException) {
                return rendererUnavailable(e)
            }
            if (result and HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND != 0 ||
                result and HardwareRenderer.SYNC_CONTEXT_IS_STOPPED != 0
            ) {
                // The surface went away underneath us. A fresh renderer, and a retry — a static
                // scene or a collage in a long hold would otherwise stay stale until its next tick.
                releaseSurfaceRenderer()
                scheduleDraw(LOST_SURFACE_RETRY_MS)
            }
            return true
        }

        /** The renderer itself failed: use the lock paths for the rest of this surface's life. */
        private fun rendererUnavailable(e: RuntimeException): Boolean {
            Log.w(TAG, "HardwareRenderer unavailable; using the lock paths for this surface", e)
            releaseSurfaceRenderer()
            surfaceRendererFailed = true
            return false
        }

        /**
         * Starts or stops everything that animates *without* the engine drawing — and so would keep
         * going while the wallpaper is hidden, or in static mode, if nothing stopped it.
         *
         * On a hardware canvas, `AnimatedImageDrawable.draw()` hands a GIF's animation to the
         * RenderThread, which then redraws the whole last-synced scene at the GIF's own frame rate,
         * ignoring `maxFps` and the engine's scheduling entirely. Stopping [surfaceRenderer] stops
         * those redraws; stopping the drawables stops the GIFs themselves (which also covers the
         * API 26–28 `lockHardwareCanvas` path, which has no renderer object to stop).
         */
        private fun setAnimating(visible: Boolean) {
            val animate = visible && !settings.staticMode
            assets.setAnimationsRunning(animate)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (surfaceRenderer as HardwareRenderer?)?.let { renderer ->
                    runCatching { if (visible) renderer.start() else renderer.stop() }
                }
            }
        }

        /** Destroys [surfaceRenderer], which disconnects it from the surface. Safe to call any time. */
        private fun releaseSurfaceRenderer() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (surfaceRenderer as HardwareRenderer?)?.let { runCatching { it.destroy() } }
                (surfaceRendererRoot as RenderNode?)?.let { runCatching { it.discardDisplayList() } }
            }
            surfaceRenderer = null
            surfaceRendererRoot = null
            surfaceRendererSurface = null
        }

        /** The scene, turned upright for [portraitLock], on whichever canvas the surface gave. */
        private fun drawScene(canvas: Canvas, current: Scene, frame: SceneCanvasRenderer.Frame) {
            val lock = portraitLock()
            val save = canvas.save()
            if (lock.degrees != 0) {
                // Turn the portrait scene back against the display's rotation, about the
                // surface's centre, so it stays exactly where it was on the glass.
                canvas.translate(surfaceWidth / 2f, surfaceHeight / 2f)
                canvas.rotate(-lock.degrees.toFloat())
                canvas.translate(-lock.width / 2f, -lock.height / 2f)
            }
            renderer.draw(
                canvas = canvas,
                scene = current,
                viewWidth = lock.width.toFloat(),
                viewHeight = lock.height.toFloat(),
                frame = frame,
            )
            canvas.restoreToCount(save)
        }

        /**
         * Locks a canvas from whichever producer this surface is committed to — or, on a surface no
         * canvas has drawn to yet, the one the scene wants: the hardware canvas for a collage
         * (full-screen shader-filled slot paths at up to 60fps are heavy work on the CPU, and live
         * collage video arrives as hardware bitmaps only a hardware canvas can draw), the software
         * canvas for everything else. See [CanvasProducer] for why the choice is then permanent.
         */
        private fun lockSceneCanvas(holder: SurfaceHolder, wantsHardware: Boolean): Canvas? {
            val committed = committedCanvasProducer()
            if (committed == CanvasProducer.HARDWARE || (committed == null && wantsHardware)) {
                val canvas = try {
                    holder.lockHardwareCanvas()
                } catch (e: RuntimeException) {
                    // SurfaceHolder's default implementation throws; the wallpaper's own holder
                    // returns null instead when the surface cannot be locked.
                    Log.w(TAG, "lockHardwareCanvas failed", e)
                    null
                }
                if (canvas != null) {
                    commitCanvasProducer(CanvasProducer.HARDWARE)
                    return canvas
                }
                // Once on HWUI, a software canvas would be posted through HWUI and rejected: skip
                // the frame rather than wedge the surface.
                if (committed == CanvasProducer.HARDWARE) return null
                // A surface nothing has drawn to can still take the software canvas. If this was
                // only a surface that is going away, lockCanvas fails too and commits nothing.
            }
            val canvas = holder.lockCanvas() ?: return null
            commitCanvasProducer(CanvasProducer.SOFTWARE)
            return canvas
        }

        private fun committedCanvasProducer(): CanvasProducer? =
            canvasProducer?.takeIf { canvasProducerSurface === surfaceHolder.surface }

        private fun commitCanvasProducer(producer: CanvasProducer) {
            if (committedCanvasProducer() == producer) return
            canvasProducer = producer
            canvasProducerSurface = surfaceHolder.surface
            Log.i(TAG, "Canvas path for this surface: $producer")
        }

        // -- Collage video --------------------------------------------------------------------

        /**
         * Starts, updates or releases the collage's live video after a canvas draw. [hardware] is
         * whether that draw was on the hardware canvas: anywhere else the frames could not be drawn,
         * so no players run at all.
         */
        private fun syncCollageVideo(current: Scene, now: Long, hardware: Boolean) {
            if (!hardware || settings.staticMode || !hasCollageVideo(current)) {
                releaseCollageVideo()
                return
            }
            val frames = collageVideo ?: CollageVideoFrames(this@LayerLockWallpaperService).also { created ->
                created.onFrame = { onCollageVideoFrame() }
                collageVideo = created
                liveAssets = created.over(assets)
                Log.i(TAG, "Collage video: live frames on")
            }
            playingCollageUris = CollagePlan.liveVideoUris(current, now)
            frames.update(playingCollageUris, playing = isVisible && !settings.staticMode)
        }

        /**
         * A collage clip produced a frame. Draws follow, but never more often than
         * [AppSettings.maxFps]: several clips at 30fps each would otherwise ask for a draw per clip
         * frame, and the frame loop in [scheduleNextFrame] wants the same draw anyway.
         */
        private fun onCollageVideoFrame() {
            if (!isVisible) return
            val sinceLastDraw = SystemClock.uptimeMillis() - lastDrawAt
            scheduleDraw(frameIntervalMillis() - sinceLastDraw)
        }

        private fun releaseCollageVideo() {
            val frames = collageVideo ?: return
            frames.onFrame = null
            frames.release()
            collageVideo = null
            liveAssets = null
            playingCollageUris = emptySet()
            Log.i(TAG, "Collage video: released")
        }

        private fun hasCollageVideo(current: Scene): Boolean =
            CollagePlan.collagesOf(current).any { layer ->
                layer.playVideos && layer.items.any { it.kind == CollageMediaKind.VIDEO }
            }

        // -- Overlay (GL path) ----------------------------------------------------------------

        /**
         * Renders every non-video layer into a bitmap for the GL compositor to blend over the video —
         * at the scene's portrait size, which the compositor turns along with the video.
         *
         * A software bitmap, so a collage here draws its videos' posters: live collage frames are
         * hardware bitmaps, which only a hardware canvas can draw (see [collageVideo]).
         */
        private fun renderOverlay(current: Scene, lock: PortraitLock, now: Long): Bitmap {
            val bitmap = overlayBitmap
                ?.takeIf { it.width == lock.width && it.height == lock.height }
                ?: Bitmap.createBitmap(lock.width, lock.height, Bitmap.Config.ARGB_8888).also { overlayBitmap = it }

            bitmap.eraseColor(0)
            renderer.draw(
                canvas = Canvas(bitmap),
                scene = current,
                viewWidth = lock.width.toFloat(),
                viewHeight = lock.height.toFloat(),
                // The video *is* the background here, so the canvas must not paint over it.
                frame = frameFor(now).copy(skipBackground = true),
            )
            return bitmap
        }

        /**
         * How the scene sits on the surface: always upright in the phone's natural (portrait)
         * orientation, never re-laid out for landscape.
         *
         * Scenes are authored portrait, and the launcher on the test device is portrait-only — yet the
         * wallpaper can still be handed landscape surfaces: behind a landscape app, during the rotation
         * back from one, and whenever a fixed landscape rotation was left behind by accepting the
         * system's rotation suggestion. Drawn naively, the scene is re-cropped to cover a landscape
         * screen, so it visibly lurches and zooms. Instead it is drawn at portrait size and turned
         * against the display rotation, so on the glass it does not move at all.
         */
        private fun portraitLock(): PortraitLock {
            val rotation = displayRotationDegrees()
            val turned = surfaceWidth > surfaceHeight && (rotation == 90 || rotation == 270)
            return if (turned) {
                PortraitLock(degrees = rotation, width = surfaceHeight, height = surfaceWidth)
            } else {
                PortraitLock(degrees = 0, width = surfaceWidth, height = surfaceHeight)
            }
        }

        /** The display's rotation from its natural orientation, in degrees. */
        private fun displayRotationDegrees(): Int {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                displayContext?.display
            } else {
                @Suppress("DEPRECATION")
                this@LayerLockWallpaperService.getSystemService(WindowManager::class.java)?.defaultDisplay
            }
            return when (display?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        }

        private fun frameFor(timeMillis: Long) = SceneCanvasRenderer.Frame(
            timeMillis = timeMillis,
            assets = liveAssets ?: assets,
            widgets = widgets,
            skipBackground = false,
            editor = null,
            // The wallpaper is the home screen (and the system lock screen behind the custom one);
            // panels belong to the custom lock screen alone.
            lockScreenLayers = false,
        )

        /**
         * Identity of the overlay's *content*.
         *
         * Video plays at 30fps but a clock changes once a minute, so re-rendering and re-uploading a
         * full-screen bitmap every video frame would waste almost all of that work. This key changes
         * only when something visible does: every frame while the overlay is [moving] (a GIF, a
         * collage mid-transition), and otherwise only when the clock ticks, media arrives, widget
         * data changes, or a collage slot moves on to its next photo — so a collage holding still
         * costs nothing per video frame.
         */
        private fun overlayContentKey(current: Scene, now: Long, moving: Boolean): String {
            val tick = if (moving) {
                now
            } else {
                val resolution = if (clockPattern(current)?.contains('s') == true) 1_000L else 60_000L
                now / resolution
            }
            val slots = if (moving) 0L else collageSlotsKey(current, now)
            return "${current.hashCode()}|${assets.generation.value}|$tick|${widgets.hashCode()}|$slots"
        }

        /** Whether the overlay looks different on every frame right now. */
        private fun overlayMoving(current: Scene, now: Long): Boolean =
            current.layers.any { it is GifLayer } || CollagePlan.millisUntilNextChange(current, now) == 0L

        /**
         * Which change every collage slot is on. It moves exactly when a slot's photo does, which is
         * what re-renders the overlay once a transition has settled and then never again until the
         * next one.
         */
        private fun collageSlotsKey(current: Scene, now: Long): Long {
            var key = 0L
            CollagePlan.collagesOf(current).forEach { layer ->
                val timeline = CollagePlan.of(layer).timeline
                for (slot in 0 until timeline.slotCount) {
                    key = key * 31 + timeline.slotState(slot, now).event
                }
            }
            return key
        }

        /**
         * Books the next draw — or none, which is the point: a scene with nothing moving keeps its
         * last frame on screen indefinitely, at no cost.
         *
         * Each moving part asks for its own wake-up and the soonest wins: a GIF or a playing collage
         * video wants the frame loop, a clock wants its next tick, and a collage wants the frame loop
         * only while a slot is mid-transition and otherwise nothing until the next transition starts.
         *
         * [frameTime] is the time the frame just drawn was drawn at.
         */
        private fun scheduleNextFrame(current: Scene, frameTime: Long) {
            cancelScheduledDraw()
            if (!isVisible) return

            // In GL mode the video's own frame callback drives repaints while it plays; a timer would
            // double up. Once it stops (see onIsPlayingChanged), the timer below takes over.
            if (usesVideoBackground() && gl?.isReady == true && player?.isPlaying == true) return

            val now = System.currentTimeMillis()
            val frameInterval = frameIntervalMillis()
            var delay = Long.MAX_VALUE

            if (!settings.staticMode && current.layers.any { it is GifLayer }) {
                delay = frameInterval
            }

            // CollageVideoFrames' contract: a frame loop for as long as any clip is live. Its own
            // frame callbacks land on the same throttle, so this never adds draws, only ensures them.
            if (collageVideo?.hasLivePlayers == true) {
                delay = minOf(delay, frameInterval)
            }

            clockPattern(current)?.let { pattern ->
                delay = minOf(delay, ClockFormatter.millisUntilNextChange(pattern, now))
            }

            if (settings.staticMode) {
                // Cuts, not transitions: one draw as each transition window ends, none in between.
                nextCollageCutAt(current, frameTime)?.let { cutAt ->
                    staticCutAt = cutAt
                    delay = minOf(delay, cutAt - now)
                }
            } else {
                when (val untilCollage = CollagePlan.millisUntilNextChange(current, now)) {
                    null -> Unit // No collage, or one that never changes.
                    0L -> delay = minOf(delay, frameInterval) // Mid-transition: animate.
                    else -> delay = minOf(delay, untilCollage) // A hold: sleep until it ends.
                }
            }

            if (delay == Long.MAX_VALUE) return // Nothing moves: leave the last frame on screen.
            scheduleDraw(delay.coerceAtLeast(MIN_FRAME_DELAY_MS))
        }

        /**
         * The next instant after [timeMillis] at which a collage transition window ends, in
         * wall-clock ms; null when no collage will change. By the end of its window a slot is settled
         * on its new photo whatever its transition, so static mode wakes only then: one draw per
         * photo change, and none of the frames in between.
         */
        private fun nextCollageCutAt(current: Scene, timeMillis: Long): Long? {
            var soonest = Long.MAX_VALUE
            CollagePlan.collagesOf(current).forEach { layer ->
                val timeline = CollagePlan.of(layer).timeline
                if (timeline.itemCount < 2 || timeline.periodMillis <= 0L) return@forEach
                for (slot in 0 until timeline.slotCount) {
                    val state = timeline.slotState(slot, timeMillis)
                    val windowEnd = if (state.isTransitioning) {
                        // The current cycle began one period before the next change.
                        state.nextChangeAt - timeline.periodMillis + timeline.transitionMillis
                    } else {
                        state.nextChangeAt + timeline.transitionMillis
                    }
                    soonest = minOf(soonest, windowEnd)
                }
            }
            return soonest.takeIf { it != Long.MAX_VALUE }
        }

        /**
         * [scene] with its collages cutting instead of animating, for static mode: every transition
         * becomes [CollageTransition.CUT], and Ken Burns and live video are off.
         *
         * Choosing *when* to draw is not enough on its own. Slots' transition windows overlap — one
         * by one across ten slots, there is always a slot mid-transition — so often no instant exists
         * at which every slot is settled, and a frame drawn at the end of one slot's window would
         * freeze its neighbours half-pushed or half-faded for the whole hold. A cut only ever shows
         * whole photos, so whatever moment [nextCollageCutAt] picks, the frame is clean.
         *
         * Which photo is in which slot is untouched: transitions, Ken Burns and video playback feed
         * nothing into the timeline's order or timing, so a static wallpaper still shows the same
         * photo in the same slot as the lock screen and the editor.
         */
        // The same rewrite PNG export and the home-screen widget use, so every still of a collage
        // agrees on what "settled" means.
        private fun staticCuts(source: Scene): Scene = CollagePlan.forStill(source)

        /** The clock pattern that ticks soonest — one with seconds over one without. */
        private fun clockPattern(current: Scene): String? =
            current.layers.filterIsInstance<ClockLayer>()
                .minByOrNull { if (it.pattern.contains('s')) 0 else 1 }
                ?.pattern

        private fun frameIntervalMillis(): Long = 1_000L / settings.maxFps.coerceIn(1, 60)

        private fun releaseOverlayBitmap() {
            overlayBitmap = null
            overlayKey = null
        }

        /** Shown when no scene has been assigned yet, so the wallpaper is never just black. */
        private fun placeholderScene(): Scene = ScenePresets.blank("placeholder", "LayerLock")
    }

    /**
     * The scene's portrait frame on the current surface: the scene is drawn [width] × [height] and
     * then turned [degrees] (0 when the display is upright) to undo the display's rotation.
     */
    private class PortraitLock(val degrees: Int, val width: Int, val height: Int)

    /**
     * The canvas a wallpaper surface has been committed to by drawing with it — on API 26–28, or on
     * API 29+ only if the engine's own `HardwareRenderer` failed. Normally on API 29+ every canvas
     * scene goes through that renderer instead, which commits nothing: destroying it disconnects, so
     * every row of the table below ends in the scene drawn as designed, video included.
     *
     * A surface's BufferQueue takes one producer at a time, and three different ones draw here:
     *
     * - [SOFTWARE], `lockCanvas`: connects the BufferQueue to the CPU producer, and it stays
     *   connected for as long as the platform keeps that surface — on current Android (BLAST), the
     *   engine's whole life. Nothing public disconnects it.
     * - [HARDWARE], `lockHardwareCanvas`: attaches a HWUI renderer to the engine's [Surface] object,
     *   connected as an EGL producer. Nothing public detaches it either, and from then on the
     *   Surface routes *every* `unlockCanvasAndPost` through HWUI — so a later `lockCanvas` either
     *   cannot connect (and returns null) or has its software canvas rejected at unlock with the
     *   surface left locked. Either way the wallpaper would freeze. Once hardware, always hardware.
     * - GL, [GlWallpaperRenderer] for video backgrounds: an EGL window surface of our own. It is the
     *   only one of the three that can be handed back — `eglDestroySurface` disconnects — which is
     *   why leaving a video scene always works, and why entering one only works on a surface no
     *   canvas has drawn to (the reason [SceneWallpaperEngine]'s `sceneLoaded` exists).
     *
     * What a scene change does on a live engine, given what its surface has been drawn with so far:
     *
     * | Surface so far    | New scene        | Result                                                |
     * |-------------------|------------------|-------------------------------------------------------|
     * | nothing, or GL    | plain            | software canvas                                       |
     * | nothing, or GL    | collage          | hardware canvas                                       |
     * | nothing           | video background | GL                                                    |
     * | software          | collage          | software canvas: animates correctly, but costs more   |
     * |                   |                  | CPU mid-transition, and its videos show posters       |
     * | hardware          | plain            | stays on the hardware canvas                          |
     * | software/hardware | video background | GL cannot connect: the poster frame on the canvas, as |
     * |                   |                  | for any canvas-then-video change before collages      |
     *
     * Every row draws a correct picture; nothing freezes or goes black. A new engine — the wallpaper
     * re-applied, the picker's preview, the process restarted — starts from "nothing" again.
     */
    private enum class CanvasProducer { SOFTWARE, HARDWARE }

    companion object {

        private const val TAG = "LayerLockWallpaper"

        /** After the renderer loses its surface, how soon to try again with a fresh one. */
        private const val LOST_SURFACE_RETRY_MS = 100L
        private const val MIN_FRAME_DELAY_MS = 16L

        /** [SceneWallpaperEngine.drawDueAt] when no draw is booked. */
        private const val NOT_SCHEDULED = -1L

        /** No static-mode cut is pending. */
        private const val NO_TIME = Long.MIN_VALUE

        /**
         * How far ahead of the wall clock a static-mode cut may be drawn. Covers handler-vs-wall-clock
         * drift; anything larger means the clock was changed, and the draw just uses now.
         */
        private const val STATIC_CUT_SLACK_MS = 250L

        /**
         * Intent that opens the system live-wallpaper picker preselected on this service.
         *
         * `ACTION_CHANGE_LIVE_WALLPAPER` shows the OS's own preview-and-confirm screen, so the user
         * is always the one who applies the wallpaper — the app never changes it behind their back.
         */
        fun changeLiveWallpaperIntent(context: Context): Intent =
            Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(context, LayerLockWallpaperService::class.java),
            )

        /**
         * Whether this app is the live wallpaper right now.
         *
         * Read from the system rather than cached in settings, deliberately: the user can change
         * their wallpaper from anywhere in the OS, and a stored flag would go stale and start lying
         * about it. `wallpaperInfo` is null whenever a static image wallpaper is set.
         */
        fun isActiveWallpaper(context: Context): Boolean =
            WallpaperManager.getInstance(context).wallpaperInfo?.packageName == context.packageName

        /**
         * Removes this wallpaper, restoring the system default.
         *
         * There is no API to hand the wallpaper back to whatever was set before ours — the platform
         * does not keep that history — so "off" means the device default.
         */
        fun clearWallpaper(context: Context): Result<Unit> = runCatching {
            WallpaperManager.getInstance(context).clear()
        }
    }
}
