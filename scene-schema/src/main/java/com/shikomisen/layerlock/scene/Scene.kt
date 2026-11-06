package com.shikomisen.layerlock.scene

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The saved-scene data model from §6 of the concept doc.
 *
 * Every layer shares the same [Transform] shape, which is what makes "depth rearrangement" and
 * "resize/move anything" uniform across layer types: the renderer only ever has to understand one
 * positioning contract, no matter what it is drawing.
 *
 * Coordinates are expressed in *canvas* pixels (see [CanvasSize]) with the origin at the top-left,
 * and [Transform.x]/[Transform.y] addressing the layer's **centre**. Renderers scale the whole
 * canvas to whatever surface they are drawing into, so a scene authored on one screen size stays
 * proportionally correct on another.
 */
@Serializable
data class Scene(
    val sceneId: String,
    val name: String,
    val target: ScreenTarget = ScreenTarget.LOCK,
    val canvas: CanvasSize = CanvasSize(),
    val background: Background = Background(),
    /**
     * Read leniently: a layer this build cannot decode, such as a type added by a newer build, is left
     * out rather than failing the whole scene. Written as the plain list. See [LenientListSerializer].
     */
    @Serializable(with = LenientLayerListSerializer::class)
    val layers: List<Layer> = emptyList(),
    /** Editor-only: spacing of the snap grid, in canvas px. Never affects rendering. */
    val gridSize: Int = DEFAULT_GRID_SIZE,
    val updatedAt: Long = 0L,
) {
    /** Layers in draw order — lowest [Layer.z] first, so higher `z` renders in front. */
    val drawOrder: List<Layer> get() = layers.sortedBy { it.z }

    /** True when anything in the scene needs a continuously repainting surface. */
    val isAnimated: Boolean
        get() = background.type == BackgroundType.VIDEO ||
            layers.any { it is VideoLayer || it is GifLayer || it is ClockLayer || it is CollageLayer }

    companion object {
        const val DEFAULT_GRID_SIZE = 48
    }
}

@Serializable
enum class ScreenTarget {
    @SerialName("lock")
    LOCK,

    @SerialName("home")
    HOME,

    @SerialName("both")
    BOTH,
}

@Serializable
data class CanvasSize(
    val width: Int = 1080,
    val height: Int = 2400,
) {
    val aspectRatio: Float get() = width.toFloat() / height.toFloat()
}

@Serializable
enum class BackgroundType {
    @SerialName("image")
    IMAGE,

    @SerialName("video")
    VIDEO,

    @SerialName("color")
    COLOR,

    @SerialName("gradient")
    GRADIENT,
}

/** How a media source is fitted to the area it is drawn into. */
@Serializable
enum class ScaleMode {
    @SerialName("cover")
    COVER,

    @SerialName("contain")
    CONTAIN,

    @SerialName("stretch")
    STRETCH,
}

@Serializable
data class Background(
    val type: BackgroundType = BackgroundType.COLOR,
    val sourceUri: String? = null,
    val loop: Boolean = true,
    val muted: Boolean = true,
    /** Solid fill, or the start stop when [type] is [BackgroundType.GRADIENT]. */
    val color: String = "#FF101014",
    /** End stop for [BackgroundType.GRADIENT]. */
    val colorEnd: String = "#FF2A2A38",
    val gradientAngle: Float = 90f,
    val scaleMode: ScaleMode = ScaleMode.COVER,
    /** 0..1 dim applied over the background — the cheapest way to make overlaid text legible. */
    val dim: Float = 0f,
    /**
     * Which part of an oversized background is shown, as a fraction of the canvas.
     *
     * `COVER` has to crop something whenever the source and the canvas disagree on aspect ratio,
     * and cropping to the centre is only the right answer by luck. These shift that crop: `0.1`
     * moves the image right by a tenth of the canvas width.
     *
     * A fraction of the canvas rather than of the overflow, so the number means the same thing in
     * all three places a background gets drawn — the shared canvas renderer, the ExoPlayer surface
     * in the editor and lock screen, and the GL quad in the wallpaper engine.
     */
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    /** Zoom on top of [scaleMode]. 1 is the plain fit; larger crops in further. */
    val zoom: Float = 1f,
)

@Serializable
data class Transform(
    val x: Float,
    val y: Float,
    val scale: Float = 1f,
    val rotation: Float = 0f,
    /**
     * Non-uniform stretch applied on top of [scale].
     *
     * Kept separate from [scale] rather than replacing it with a scaleX/scaleY pair for two
     * reasons: scenes already on disk deserialize unchanged because both default to 1, and "scale"
     * stays a single meaningful number for the inspector slider and for pinch-to-zoom. Dragging an
     * edge handle changes only the stretch, so a layer's uniform scale still means what it did.
     */
    val stretchX: Float = 1f,
    val stretchY: Float = 1f,
) {
    /** Total horizontal and vertical scale factors, which is what anything drawing wants. */
    val effectiveScaleX: Float get() = scale * stretchX
    val effectiveScaleY: Float get() = scale * stretchY
}

@Serializable
enum class TextAlign {
    @SerialName("left")
    LEFT,

    @SerialName("center")
    CENTER,

    @SerialName("right")
    RIGHT,
}

@Serializable
data class TextStyleSpec(
    val fontFamily: String = "sans-serif",
    val fontSize: Float = 96f,
    val color: String = "#FFFFFFFF",
    /** 100..900, as in CSS/Compose font weights. */
    val weight: Int = 400,
    val italic: Boolean = false,
    val letterSpacing: Float = 0f,
    val lineHeightMultiplier: Float = 1.1f,
    val shadow: Boolean = false,
    val shadowColor: String = "#B3000000",
    val shadowRadius: Float = 12f,
    val shadowDx: Float = 0f,
    val shadowDy: Float = 4f,
    val align: TextAlign = TextAlign.CENTER,
    val allCaps: Boolean = false,
)

/**
 * One element of the scene stack.
 *
 * Serialised polymorphically with `type` as the discriminator, so the JSON matches §6 exactly —
 * `{"id": "layer-1", "type": "clock", "z": 10, ...}`.
 */
@Serializable
sealed interface Layer {
    val id: String
    val z: Int
    val transform: Transform

    /** Editor metadata only — it never changes how [Transform] is interpreted at render time. */
    val gridSnapped: Boolean
    val opacity: Float
    val visible: Boolean

    /** Short human label for the layer list. */
    val displayName: String
}

@Serializable
@SerialName("clock")
data class ClockLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val style: TextStyleSpec = TextStyleSpec(),
    /** `java.time` pattern. 24h by default; the editor offers a 12h preset. */
    val pattern: String = "HH:mm",
) : Layer {
    override val displayName: String get() = "Clock"
}

@Serializable
@SerialName("date")
data class DateLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val style: TextStyleSpec = TextStyleSpec(fontSize = 40f),
    val pattern: String = "EEEE, d MMMM",
) : Layer {
    override val displayName: String get() = "Date"
}

@Serializable
@SerialName("text")
data class TextLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val text: String = "Text",
    val style: TextStyleSpec = TextStyleSpec(fontSize = 48f),
) : Layer {
    override val displayName: String get() = text.take(24).ifBlank { "Text" }
}

@Serializable
@SerialName("image")
data class ImageLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val sourceUri: String,
    val cornerRadius: Float = 0f,
) : Layer {
    override val displayName: String get() = "Image"
}

@Serializable
@SerialName("video")
data class VideoLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val sourceUri: String,
    val loop: Boolean = true,
    val muted: Boolean = true,
    val cornerRadius: Float = 0f,
) : Layer {
    override val displayName: String get() = "Video"
}

@Serializable
@SerialName("gif")
data class GifLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val sourceUri: String,
) : Layer {
    override val displayName: String get() = "GIF"
}

/**
 * A photo with the subject segmented out, so it can sit *in front of* the clock for a depth effect.
 *
 * [sourceUri] is the original picked photo; [cutoutUri] is the cached alpha-masked result produced
 * on-device by ML Kit. Keeping both means the cutout can be re-generated (different model, better
 * threshold) without asking the user to pick the photo again.
 */
@Serializable
@SerialName("cutout")
data class CutoutLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val sourceUri: String,
    val cutoutUri: String? = null,
) : Layer {
    override val displayName: String get() = "Cutout"
}

@Serializable
enum class WidgetKind {
    @SerialName("weather")
    WEATHER,

    @SerialName("battery")
    BATTERY,

    @SerialName("steps")
    STEPS,

    @SerialName("next_event")
    NEXT_EVENT,

    @SerialName("music")
    MUSIC,

    @SerialName("notifications")
    NOTIFICATIONS,
}

@Serializable
@SerialName("widget")
data class WidgetLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val widgetKind: WidgetKind = WidgetKind.BATTERY,
    val style: TextStyleSpec = TextStyleSpec(fontSize = 36f),
    val showIcon: Boolean = true,
    val showLabel: Boolean = true,
) : Layer {
    override val displayName: String
        get() = widgetKind.name.lowercase().replaceFirstChar { it.uppercase() }.replace('_', ' ')
}

/**
 * The lock screen's notifications, live: a priority column on the left and everything else on the
 * right.
 *
 * Unlike text layers, a panel has a box of its own — [width] × [height] canvas px at scale 1 — and
 * renderers lay content out *inside* that box. The edge handles still write [Transform.stretchX] /
 * [Transform.stretchY] like they do for every layer, but for a panel the stretch grows the box and the
 * rows reflow into it; the text is never distorted. [Transform.scale] scales everything uniformly.
 */
@Serializable
@SerialName("notification_list")
data class NotificationListLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val width: Float = 960f,
    val height: Float = 1000f,
    val style: TextStyleSpec = TextStyleSpec(fontSize = 32f, align = TextAlign.LEFT),
    val cardColor: String = "#66000000",
    /**
     * Notifications newer than this many minutes are listed one by one, newest first; older ones
     * collapse into a single row per app, apps ordered by their most recent notification.
     */
    val recentMinutes: Int = 60,
) : Layer {
    override val displayName: String get() = "Notifications"
}

/**
 * The media the user is listening to: artwork, title and artist, a live progress bar and transport
 * controls. A panel like [NotificationListLayer], and drawn only while something is playing or
 * paused — it disappears entirely when there is no media session.
 */
@Serializable
@SerialName("now_playing")
data class NowPlayingLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val width: Float = 960f,
    val height: Float = 300f,
    val style: TextStyleSpec = TextStyleSpec(fontSize = 38f, align = TextAlign.LEFT),
    val cardColor: String = "#66000000",
    /** Progress bar and buttons. */
    val accentColor: String = "#FFFFFFFF",
    val showArt: Boolean = true,
) : Layer {
    override val displayName: String get() = "Now playing"
}

/** The lock screen's interactive panels: notification list and now playing. */
val Layer.isPanel: Boolean get() = this is NotificationListLayer || this is NowPlayingLayer

/**
 * Layers that lay their content out inside a box of their own rather than being drawn and scaled:
 * the panels, and the collage. Stretching one grows its box and the content reflows into it.
 */
val Layer.isBoxed: Boolean get() = isPanel || this is CollageLayer

/**
 * Layers drawn only on the custom lock screen: never on the home-screen wallpaper, home-screen
 * widgets or exports.
 *
 * They exist to be touched — open, clear, play, seek — and the home screen gives a wallpaper no way to
 * be touched reliably: the launcher keeps every swipe for paging and passes on, at most, the odd tap
 * on empty space. They also show personal data, which has no business being baked into an export.
 */
val Layer.isLockScreenOnly: Boolean get() = isPanel
