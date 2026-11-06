package com.shikomisen.layerlock.canvas

import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.shikomisen.layerlock.canvas.collage.CollagePlan
import com.shikomisen.layerlock.canvas.collage.CollageVideoFrames
import com.shikomisen.layerlock.scene.ClockLayer
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.GifLayer
import com.shikomisen.layerlock.scene.NowPlayingLayer
import com.shikomisen.layerlock.scene.Scene
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

/**
 * Renders a [Scene] on screen, for the editor preview and the lock-screen Activity.
 *
 * Composed of stacked [RenderBand]s: canvas bands go through the shared [SceneCanvasRenderer], and
 * video bands become real ExoPlayer surfaces, so depth ordering holds across both.
 */
@Composable
fun SceneSurface(
    scene: Scene,
    assets: SceneAssets,
    modifier: Modifier = Modifier,
    widgets: WidgetSnapshot = WidgetSnapshot(),
    editor: SceneCanvasRenderer.EditorOverlay? = null,
    playVideo: Boolean = true,
    watermark: Boolean = false,
    panels: PanelInteraction = PanelInteraction(),
    timeMillis: Long = rememberSceneTime(scene, mediaPlaying = widgets.media?.isPlaying == true).value,
) {
    val renderer = remember { SceneCanvasRenderer() }
    // A paused host draws poster frames instead of holding live players — see [RenderBand.posterOnly].
    val bands = remember(scene, playVideo) {
        if (playVideo) RenderBand.of(scene) else RenderBand.posterOnly(scene)
    }
    val videoLayerIds = remember(bands, playVideo) {
        if (playVideo) RenderBand.videoLayerIds(bands) else emptySet()
    }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }

    DisposableEffect(assets, scene) {
        assets.prepare(scene)
        onDispose { }
    }

    val collageVideo = rememberCollageVideo(scene, assets, timeMillis, playVideo)

    Box(modifier.onSizeChanged { viewSize = it }) {
        bands.forEachIndexed { index, band ->
            when (band) {
                is RenderBand.CanvasBand -> {
                    val showsCollageVideo = collageVideo != null && band.layerIds.any { it in collageVideo.layerIds }
                    Canvas(Modifier.fillMaxSize()) {
                        // Reading the generation inside the draw scope means a newly decoded asset
                        // invalidates just this draw, with no recomposition needed.
                        @Suppress("UNUSED_VARIABLE")
                        val generation = assets.generation.value
                        // The same for a new live collage video frame, and only in the bands showing one.
                        @Suppress("UNUSED_VARIABLE")
                        val videoFrame = if (showsCollageVideo) collageVideo!!.frameCount.value else 0

                        renderer.drawLayers(
                            canvas = drawContext.canvas.nativeCanvas,
                            scene = scene,
                            layerIds = band.layerIds,
                            viewWidth = size.width,
                            viewHeight = size.height,
                            frame = SceneCanvasRenderer.Frame(
                                timeMillis = timeMillis,
                                assets = collageVideo?.assets ?: assets,
                                widgets = widgets,
                                externallyDrawnLayerIds = videoLayerIds,
                                skipBackground = !band.drawsBackground,
                                watermark = watermark && index == bands.lastIndex,
                                editor = editor,
                                panels = panels,
                            ),
                        )
                    }
                }

                is RenderBand.VideoBand -> VideoBandSurface(
                    band = band,
                    scene = scene,
                    assets = assets,
                    widgets = widgets,
                    playing = playVideo,
                    timeMillis = timeMillis,
                    viewSize = viewSize,
                )
            }
        }
    }
}

/** A scene's live collage video: see [rememberCollageVideo]. */
private class CollageVideo(
    /** The host's assets, with the live frames on top — what the canvas bands draw from. */
    val assets: AssetSource,
    /** Collage layers with a video to play. Only the bands holding one redraw per frame. */
    val layerIds: Set<String>,
    /** Bumped on each new frame. Read in a draw scope, it invalidates just that draw. */
    val frameCount: State<Int>,
)

/**
 * Plays the video items of [scene]'s collages into bitmaps the canvas renderer can put in a slot
 * (see [CollageVideoFrames]), or null when no collage has a video to play.
 *
 * Players follow [CollagePlan.liveVideoUris] at [timeMillis]: [rememberSceneTime] wakes at each
 * collage transition, which is exactly when a slot can start or stop showing a video, so a player
 * starts as its video slides in and stops as it leaves. They play only while [playVideo] and the
 * host is started — a stopped Activity must not keep decoding video nobody sees.
 */
@Composable
private fun rememberCollageVideo(
    scene: Scene,
    assets: SceneAssets,
    timeMillis: Long,
    playVideo: Boolean,
): CollageVideo? {
    val layerIds = remember(scene) {
        CollagePlan.collagesOf(scene)
            .filter { layer -> layer.playVideos && layer.items.any { it.kind == CollageMediaKind.VIDEO } }
            .mapTo(HashSet()) { it.id }
    }
    // Compose previews have no media pipeline; posters stand in there.
    val wanted = layerIds.isNotEmpty() && !LocalInspectionMode.current
    val context = LocalContext.current
    val frames = remember(wanted) { if (wanted) CollageVideoFrames(context) else null }
    val frameCount = remember(frames) { mutableIntStateOf(0) }
    DisposableEffect(frames) {
        frames?.onFrame = { frameCount.intValue++ }
        onDispose {
            frames?.onFrame = null
            frames?.release()
        }
    }
    if (frames == null) return null

    val liveUris = remember(scene, timeMillis) { CollagePlan.liveVideoUris(scene, timeMillis) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentUris by rememberUpdatedState(liveUris)
    val currentPlayVideo by rememberUpdatedState(playVideo)

    SideEffect {
        frames.update(liveUris, playVideo && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    // A stopped host does not recompose (its frame clock is paused), so the stop has to reach the
    // players directly rather than through the SideEffect above. The start comes both ways.
    DisposableEffect(frames, lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            frames.update(currentUris, currentPlayVideo && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    return remember(frames, assets, layerIds) { CollageVideo(frames.over(assets), layerIds, frameCount) }
}

/**
 * A live video surface positioned by the same transform maths the canvas renderer uses.
 *
 * `PlayerView` is used rather than a bare `TextureView` for one reason worth the unstable-API
 * opt-in: it already implements the cover/contain fitting a wallpaper needs, and getting that subtly
 * wrong is exactly how video wallpapers end up stretched on tall screens.
 */
@OptIn(UnstableApi::class)
@Composable
private fun BoxScope.VideoBandSurface(
    band: RenderBand.VideoBand,
    scene: Scene,
    assets: SceneAssets,
    widgets: WidgetSnapshot,
    playing: Boolean,
    timeMillis: Long,
    viewSize: IntSize,
) {
    // Compose previews have no media pipeline; the canvas placeholder stands in there.
    if (LocalInspectionMode.current) return

    val context = LocalContext.current
    val density = LocalDensity.current

    // Keyed on `muted` too: audio is decided when the player is built (see [VideoPlayers]), so a
    // band changing it needs a new player rather than a volume tweak on the old one.
    val player = remember(band.sourceUri, band.muted) {
        VideoPlayers.build(context, withAudio = !band.muted).apply {
            setMediaItem(MediaItem.fromUri(band.sourceUri))
            repeatMode = if (band.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            prepare()
        }
    }

    DisposableEffect(player) {
        onDispose { player.release() }
    }

    LaunchedEffect(playing, player) {
        player.playWhenReady = playing
    }

    val placement = if (band.isBackground) {
        // `RESIZE_MODE_ZOOM` below already covers; this shifts which part of that cover is on
        // screen, matching what the canvas renderer does to a still background.
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                val zoom = scene.background.zoom.coerceAtLeast(1f)
                scaleX = zoom
                scaleY = zoom
                translationX = scene.background.offsetX * size.width
                translationY = scene.background.offsetY * size.height
            }
    } else {
        val layer = band.layer!!
        val size = LayerGeometry.scaledSize(layer, scene, assets, widgets, timeMillis)
        val mapping = SceneMapping.of(scene, viewSize.width.toFloat(), viewSize.height.toFloat())
        val widthPx = (size.width * mapping.scale).coerceAtLeast(1f)
        val heightPx = (size.height * mapping.scale).coerceAtLeast(1f)
        val centerX = mapping.sceneToViewX(layer.transform.x)
        val centerY = mapping.sceneToViewY(layer.transform.y)

        Modifier
            .align(Alignment.TopStart)
            .offset {
                IntOffset(
                    (centerX - widthPx / 2f).roundToInt(),
                    (centerY - heightPx / 2f).roundToInt(),
                )
            }
            .size(with(density) { widthPx.toDp() }, with(density) { heightPx.toDp() })
            .graphicsLayer {
                rotationZ = layer.transform.rotation
                alpha = layer.opacity
            }
    }

    AndroidView(
        modifier = placement,
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                resizeMode = if (band.isBackground) {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                this.player = player
            }
        },
        update = { view -> view.player = player },
    )
}

/**
 * The current time, repainted only as often as the scene actually changes.
 *
 * A scene with animated content needs every frame; a scene whose only moving part is a clock showing
 * minutes needs one repaint a minute. Getting this wrong is the difference between a wallpaper that
 * costs nothing and the battery complaints §12 warns about.
 *
 * A now-playing panel needs a repaint a second, but only while [mediaPlaying] — a paused track's bar
 * does not move, so neither does the scene.
 */
@Composable
fun rememberSceneTime(scene: Scene, enabled: Boolean = true, mediaPlaying: Boolean = false): State<Long> {
    val needsEveryFrame = remember(scene) { scene.layers.any { it is GifLayer } }
    val hasPlayer = remember(scene) { scene.layers.any { it is NowPlayingLayer && it.visible } }
    val needsSeconds = hasPlayer && mediaPlaying
    val clockPattern = remember(scene) {
        scene.layers.filterIsInstance<ClockLayer>()
            .minByOrNull { if (it.pattern.contains('s')) 0 else 1 }
            ?.pattern
    }

    val hasCollage = remember(scene) { CollagePlan.collagesOf(scene).isNotEmpty() }

    return produceState(System.currentTimeMillis(), scene, enabled, needsEveryFrame, needsSeconds) {
        if (!enabled) return@produceState
        if (needsEveryFrame) {
            while (isActive) {
                withFrameMillis { value = System.currentTimeMillis() }
            }
        } else {
            while (isActive) {
                val now = System.currentTimeMillis()
                value = now
                // A collage needs every frame while a slot is mid-transition, and nothing at all
                // through the hold between transitions.
                val untilCollage = if (hasCollage) CollagePlan.millisUntilNextChange(scene, now) else null
                if (untilCollage == 0L) {
                    withFrameMillis { }
                    continue
                }
                val untilClock = clockPattern?.let { ClockFormatter.millisUntilNextChange(it, now) } ?: 60_000L
                // On the second boundary, so the elapsed time ticks over in step with the bar.
                val untilSecond = if (needsSeconds) 1_000L - now % 1_000L else Long.MAX_VALUE
                delay(minOf(untilClock, untilSecond, untilCollage ?: Long.MAX_VALUE).coerceAtLeast(1L))
            }
        }
    }
}
