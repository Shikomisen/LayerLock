package com.shikomisen.layerlock.scene

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A photo/video collage: a mosaic of shaped slots, each one cycling through the picked media with a
 * transition between photos.
 *
 * Like the panels, a collage has a box of its own — [width] × [height] canvas px at scale 1 — and the
 * layout's slots are laid out *inside* that box. The edge handles still write
 * [Transform.stretchX]/[Transform.stretchY], but here the stretch grows the box and the slots reflow
 * into it; photos are never distorted. [Transform.scale] scales everything uniformly.
 *
 * Nothing about which photo is where is stored. It is a pure function of the wall-clock time and this
 * layer's settings (see the timeline in `core-canvas`), so the editor, the lock screen and the home
 * screen all show the same photo in the same slot at the same moment without sharing any state, and
 * a renderer can draw any instant without having seen the ones before it.
 */
@Serializable
@SerialName("collage")
data class CollageLayer(
    override val id: String,
    override val z: Int = 0,
    override val transform: Transform,
    override val gridSnapped: Boolean = false,
    override val opacity: Float = 1f,
    override val visible: Boolean = true,
    val width: Float = 1080f,
    val height: Float = 2400f,
    /** A [CollageLayouts] id. Unknown ids fall back to the first layout rather than failing. */
    val layout: String = CollageLayouts.DEFAULT_ID,
    val items: List<CollageItem> = emptyList(),
    /** Space between slots, and around the outside, in box px. 0 is edge to edge. */
    val gap: Float = 12f,
    val cornerRadius: Float = 28f,
    /** Paints the gaps. Fully transparent lets the scene background show through. */
    val gapColor: String = "#00000000",
    /**
     * How long a photo stays fully on screen before its slot moves on — at least. When slots take
     * turns (one by one, random), changes are spaced a transition plus a second apart, so on a layout
     * with many slots each photo stays up longer than this. See the timeline's `periodMillis`.
     */
    val holdSeconds: Float = 5f,
    val transitionMillis: Int = 900,
    /** Transitions to pick from, chosen pseudo-randomly per change. Empty means [CollageTransition.CROSSFADE]. */
    @Serializable(with = CollageTransitionListSerializer::class)
    val transitions: List<CollageTransition> = CollageTransition.DEFAULT_SET,
    @Serializable(with = CollageChangeModeSerializer::class)
    val changeMode: CollageChangeMode = CollageChangeMode.ONE_BY_ONE,
    @Serializable(with = CollageOrderSerializer::class)
    val order: CollageOrder = CollageOrder.SHUFFLE,
    /** Varies the shuffle and the transition picks. The editor's "Reshuffle" just changes this. */
    val seed: Int = 1,
    /** Slow pan-and-zoom while a photo holds. Costs a repaint every frame, so off by default. */
    val kenBurns: Boolean = false,
    /** 0..1 darkening over the whole collage, for legible text on top. */
    val dim: Float = 0f,
    /** Whether video items play live where the host can manage it, or always show their poster. */
    val playVideos: Boolean = true,
) : Layer {
    override val displayName: String get() = "Collage"
}

@Serializable
enum class CollageMediaKind {
    @SerialName("image")
    IMAGE,

    @SerialName("video")
    VIDEO,
}

@Serializable
data class CollageItem(
    val uri: String,
    @Serializable(with = CollageMediaKindSerializer::class)
    val kind: CollageMediaKind = CollageMediaKind.IMAGE,
    /**
     * The point of the photo, 0..1 of its width and height, that a slot keeps in view when it has to
     * crop. Slots are every shape from a tall I-piece to a wide strip, so a centre crop alone would
     * keep cutting heads off.
     */
    val focusX: Float = 0.5f,
    val focusY: Float = 0.5f,
)

// -- Forward-compatible decoding -------------------------------------------------------------
//
// The transition catalogue is the part of this format most likely to grow, and kotlinx enums are
// strict: one value this build has never heard of fails the decode of the *whole scene*, and with it
// the whole scene library on disk. `ignoreUnknownKeys` covers new fields, not new values. So a newer
// build's transition is dropped from the list, and an unknown mode, order or kind falls back to its
// default — the collage still opens and still changes, just without the effect this build lacks.

/** Decodes a transition list, skipping names this build does not know. Encodes exactly as the plain list. */
internal object CollageTransitionListSerializer : KSerializer<List<CollageTransition>> {
    private val strict = ListSerializer(CollageTransition.serializer())
    private val names = ListSerializer(String.serializer())
    private val bySerialName: Map<String, CollageTransition> = CollageTransition.entries.associateBy {
        CollageTransition.serializer().descriptor.getElementName(it.ordinal)
    }

    override val descriptor: SerialDescriptor = strict.descriptor
    override fun serialize(encoder: Encoder, value: List<CollageTransition>) = strict.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): List<CollageTransition> =
        names.deserialize(decoder).mapNotNull { bySerialName[it] }
}

/** An enum serializer that decodes an unknown name as [fallback] instead of failing. */
internal abstract class LenientEnumSerializer<T : Enum<T>>(
    private val strict: KSerializer<T>,
    entries: List<T>,
    private val fallback: T,
) : KSerializer<T> {
    private val bySerialName: Map<String, T> = entries.associateBy { strict.descriptor.getElementName(it.ordinal) }

    override val descriptor: SerialDescriptor = strict.descriptor
    override fun serialize(encoder: Encoder, value: T) = strict.serialize(encoder, value)
    override fun deserialize(decoder: Decoder): T = bySerialName[decoder.decodeString()] ?: fallback
}

internal object CollageChangeModeSerializer : LenientEnumSerializer<CollageChangeMode>(
    CollageChangeMode.serializer(), CollageChangeMode.entries, CollageChangeMode.ONE_BY_ONE,
)

internal object CollageOrderSerializer : LenientEnumSerializer<CollageOrder>(
    CollageOrder.serializer(), CollageOrder.entries, CollageOrder.SHUFFLE,
)

internal object CollageMediaKindSerializer : LenientEnumSerializer<CollageMediaKind>(
    CollageMediaKind.serializer(), CollageMediaKind.entries, CollageMediaKind.IMAGE,
)

/** When the slots change, relative to each other. */
@Serializable
enum class CollageChangeMode(val label: String) {
    /** Slots take turns, evenly spaced, never two at once. */
    @SerialName("one_by_one")
    ONE_BY_ONE("One by one"),

    /** Every slot changes at the same moment. */
    @SerialName("all_together")
    ALL_TOGETHER("All together"),

    /** All slots change, rippling across the layout from the top-left. */
    @SerialName("wave")
    WAVE("Wave"),

    /** Each slot on its own irregular schedule. */
    @SerialName("random")
    RANDOM("Random"),
}

@Serializable
enum class CollageOrder(val label: String) {
    @SerialName("shuffle")
    SHUFFLE("Shuffle"),

    @SerialName("in_order")
    IN_ORDER("In order"),
}

/** Groups for the editor's transition picker. */
enum class TransitionFamily(val label: String) {
    BASIC("Basic"),
    PUSH("Push"),
    COVER("Slide over"),
    UNCOVER("Slide away"),
    WIPE("Wipe"),
    SHAPE("Shapes"),
    PATTERN("Patterns"),
    MOTION("Motion"),
    THREE_D("3D"),
    BLOCKS("Blocks"),
    EFFECT("Effects"),
}

/**
 * How one slot changes from its outgoing photo to its incoming one.
 *
 * "Push" moves both photos together, "Slide over" brings the new one in over a still old one, and
 * "Slide away" moves the old one off a still new one — the three distinct ways a slide can read.
 */
@Serializable
enum class CollageTransition(val label: String, val family: TransitionFamily) {
    @SerialName("cut")
    CUT("Cut", TransitionFamily.BASIC),

    @SerialName("crossfade")
    CROSSFADE("Crossfade", TransitionFamily.BASIC),

    @SerialName("fade_black")
    FADE_BLACK("Fade through black", TransitionFamily.BASIC),

    @SerialName("fade_white")
    FADE_WHITE("Flash", TransitionFamily.BASIC),

    @SerialName("drift")
    DRIFT("Drift", TransitionFamily.BASIC),

    @SerialName("push_left")
    PUSH_LEFT("Push left", TransitionFamily.PUSH),

    @SerialName("push_right")
    PUSH_RIGHT("Push right", TransitionFamily.PUSH),

    @SerialName("push_up")
    PUSH_UP("Push up", TransitionFamily.PUSH),

    @SerialName("push_down")
    PUSH_DOWN("Push down", TransitionFamily.PUSH),

    @SerialName("cover_left")
    COVER_LEFT("Slide over left", TransitionFamily.COVER),

    @SerialName("cover_right")
    COVER_RIGHT("Slide over right", TransitionFamily.COVER),

    @SerialName("cover_up")
    COVER_UP("Slide over up", TransitionFamily.COVER),

    @SerialName("cover_down")
    COVER_DOWN("Slide over down", TransitionFamily.COVER),

    @SerialName("uncover_left")
    UNCOVER_LEFT("Slide away left", TransitionFamily.UNCOVER),

    @SerialName("uncover_right")
    UNCOVER_RIGHT("Slide away right", TransitionFamily.UNCOVER),

    @SerialName("uncover_up")
    UNCOVER_UP("Slide away up", TransitionFamily.UNCOVER),

    @SerialName("uncover_down")
    UNCOVER_DOWN("Slide away down", TransitionFamily.UNCOVER),

    @SerialName("wipe_left")
    WIPE_LEFT("Wipe left", TransitionFamily.WIPE),

    @SerialName("wipe_right")
    WIPE_RIGHT("Wipe right", TransitionFamily.WIPE),

    @SerialName("wipe_up")
    WIPE_UP("Wipe up", TransitionFamily.WIPE),

    @SerialName("wipe_down")
    WIPE_DOWN("Wipe down", TransitionFamily.WIPE),

    @SerialName("wipe_diagonal")
    WIPE_DIAGONAL("Diagonal wipe", TransitionFamily.WIPE),

    @SerialName("clock_wipe")
    CLOCK_WIPE("Clock wipe", TransitionFamily.WIPE),

    @SerialName("iris_in")
    IRIS_IN("Iris open", TransitionFamily.SHAPE),

    @SerialName("iris_out")
    IRIS_OUT("Iris close", TransitionFamily.SHAPE),

    @SerialName("diamond")
    DIAMOND("Diamond", TransitionFamily.SHAPE),

    @SerialName("barn_doors")
    BARN_DOORS("Barn doors", TransitionFamily.SHAPE),

    @SerialName("split_open")
    SPLIT_OPEN("Split open", TransitionFamily.SHAPE),

    @SerialName("blinds_horizontal")
    BLINDS_HORIZONTAL("Blinds", TransitionFamily.PATTERN),

    @SerialName("blinds_vertical")
    BLINDS_VERTICAL("Vertical blinds", TransitionFamily.PATTERN),

    @SerialName("checkerboard")
    CHECKERBOARD("Checkerboard", TransitionFamily.PATTERN),

    @SerialName("dissolve_tiles")
    DISSOLVE_TILES("Tile dissolve", TransitionFamily.PATTERN),

    @SerialName("strips")
    STRIPS("Strips", TransitionFamily.PATTERN),

    @SerialName("zoom_in")
    ZOOM_IN("Zoom in", TransitionFamily.MOTION),

    @SerialName("zoom_out")
    ZOOM_OUT("Zoom out", TransitionFamily.MOTION),

    @SerialName("spin")
    SPIN("Spin", TransitionFamily.MOTION),

    @SerialName("bounce_in")
    BOUNCE_IN("Bounce in", TransitionFamily.MOTION),

    @SerialName("elastic")
    ELASTIC("Elastic", TransitionFamily.MOTION),

    @SerialName("roll")
    ROLL("Roll in", TransitionFamily.MOTION),

    @SerialName("shrink_grow")
    SHRINK_GROW("Shrink & grow", TransitionFamily.MOTION),

    @SerialName("flip_horizontal")
    FLIP_HORIZONTAL("Card flip", TransitionFamily.THREE_D),

    @SerialName("flip_vertical")
    FLIP_VERTICAL("Card flip (vertical)", TransitionFamily.THREE_D),

    @SerialName("cube_left")
    CUBE_LEFT("Cube", TransitionFamily.THREE_D),

    @SerialName("cube_up")
    CUBE_UP("Cube (vertical)", TransitionFamily.THREE_D),

    @SerialName("door")
    DOOR("Door", TransitionFamily.THREE_D),

    @SerialName("block_drop")
    BLOCK_DROP("Block drop", TransitionFamily.BLOCKS),

    @SerialName("block_build")
    BLOCK_BUILD("Block build", TransitionFamily.BLOCKS),

    @SerialName("glitch")
    GLITCH("Glitch", TransitionFamily.EFFECT),
    ;

    companion object {
        /** A varied mix for a new collage: something from most families, nothing too loud. */
        val DEFAULT_SET: List<CollageTransition> = listOf(
            CROSSFADE,
            DRIFT,
            PUSH_LEFT,
            PUSH_UP,
            COVER_RIGHT,
            COVER_DOWN,
            WIPE_RIGHT,
            IRIS_IN,
            BLINDS_HORIZONTAL,
            ZOOM_IN,
            FLIP_HORIZONTAL,
            CUBE_LEFT,
            BLOCK_DROP,
        )
    }
}

/**
 * A collage layout: a grid, and which slot each cell belongs to.
 *
 * Slots are any set of cells, so the same model covers plain grids, magazine-style mosaics and
 * tetromino tilings. Cells do not have to be square — a 4 × 8 grid on a 1080 × 2400 box gives
 * 270 × 300 cells — and the slots reflow with the box when it is stretched.
 */
data class CollageLayout(
    val id: String,
    val name: String,
    val columns: Int,
    val rows: Int,
    /** Each slot's cells, in reading order of the slot's first cell. */
    val slots: List<List<Cell>>,
) {
    data class Cell(val column: Int, val row: Int)

    val slotCount: Int get() = slots.size

    companion object {
        /**
         * Parses a layout drawn as text: one string per row, one character per cell. Every distinct
         * character is a slot; `.` is a cell left empty, so the scene behind shows through there.
         */
        fun parse(id: String, name: String, vararg rows: String): CollageLayout {
            require(rows.isNotEmpty()) { "Layout $id has no rows" }
            val columns = rows.first().length
            require(rows.all { it.length == columns }) { "Layout $id has ragged rows" }

            val slotsByKey = LinkedHashMap<Char, MutableList<Cell>>()
            rows.forEachIndexed { row, line ->
                line.forEachIndexed { column, key ->
                    if (key != EMPTY) slotsByKey.getOrPut(key) { mutableListOf() } += Cell(column, row)
                }
            }
            return CollageLayout(id, name, columns, rows.size, slotsByKey.values.map { it.toList() })
        }

        const val EMPTY = '.'
    }
}

/** The built-in layouts. */
object CollageLayouts {

    const val DEFAULT_ID = "mosaic"

    val all: List<CollageLayout> = listOf(
        CollageLayout.parse(
            "mosaic", "Mosaic",
            "AAB",
            "AAC",
            "DEE",
            "FFG",
            "FFH",
            "IJJ",
        ),
        CollageLayout.parse(
            "tetris", "Tetris",
            "AAAA",
            "BBCD",
            "BBCD",
            "ECCD",
            "EEFD",
            "EFFF",
            "GGGH",
            "GHHH",
        ),
        CollageLayout.parse(
            "tetris_stack", "Tetris stack",
            "AABB",
            "ACCB",
            "ACDB",
            "EEDD",
            "EFFD",
            "GFHH",
            "GFFH",
            "GGIH",
            "JIII",
            "JJJK",
        ),
        CollageLayout.parse(
            "pinwheel", "Pinwheel",
            "AAAB",
            "AAAB",
            "DEEB",
            "DEEB",
            "DCCC",
            "DCCC",
        ),
        CollageLayout.parse(
            "magazine", "Magazine",
            "AAAA",
            "AAAA",
            "AAAA",
            "BBCC",
            "BBCC",
            "DDEE",
            "FFEE",
            "FFGG",
        ),
        CollageLayout.parse(
            "hero", "Hero",
            "AAA",
            "AAA",
            "AAA",
            "AAA",
            "BCD",
        ),
        CollageLayout.parse(
            "spotlight", "Spotlight",
            "ABC",
            "DDD",
            "DDD",
            "DDD",
            "EFG",
        ),
        CollageLayout.parse(
            "grid_2x3", "Six grid",
            "AB",
            "CD",
            "EF",
        ),
        CollageLayout.parse(
            "grid_3x4", "Twelve grid",
            "ABC",
            "DEF",
            "GHI",
            "JKL",
        ),
        CollageLayout.parse(
            "bricks", "Bricks",
            "AABB",
            "CDDE",
            "FFGG",
            "HIIJ",
            "KKLL",
            "MNNO",
        ),
        CollageLayout.parse(
            "stairs", "Staircase",
            "AABB",
            "ACCB",
            "DCCE",
            "DFFE",
            "GFFH",
            "GIIH",
        ),
        CollageLayout.parse(
            "columns", "Columns",
            "ABC",
            "ABC",
            "DBC",
            "DEC",
            "DEF",
            "GEF",
            "GHF",
            "GHI",
        ),
        CollageLayout.parse(
            "strips", "Film strip",
            "A",
            "B",
            "C",
            "D",
        ),
        CollageLayout.parse(
            "duo", "Duo",
            "A",
            "B",
        ),
        CollageLayout.parse(
            "trio", "Trio",
            "AA",
            "AA",
            "BC",
        ),
        CollageLayout.parse(
            "single", "Slideshow",
            "A",
        ),
        CollageLayout.parse(
            "clock_window", "Clock window",
            "....",
            "....",
            "....",
            "AABB",
            "CDDB",
            "CEEF",
            "GGHF",
            "IHHJ",
        ),
        CollageLayout.parse(
            "frame", "Frame",
            "ABBC",
            "D..E",
            "D..E",
            "F..G",
            "F..G",
            "HIIJ",
        ),
    )

    private val byId: Map<String, CollageLayout> = all.associateBy { it.id }

    /** The layout for [id], or the default for an id this build does not know. */
    fun get(id: String): CollageLayout = byId[id] ?: all.first()
}
