package com.shikomisen.layerlock.canvas.collage

import com.shikomisen.layerlock.scene.CollageChangeMode
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageOrder
import com.shikomisen.layerlock.scene.CollageTransition
import java.util.Random

/**
 * Which photo each slot of a collage shows at a given instant, and how far through a transition it is.
 *
 * Entirely a function of the wall-clock time and the layer's settings — no state carried between
 * frames. That is what lets the editor, the lock screen, the home-screen wallpaper and a PNG export
 * all agree on the same picture at the same moment, and lets a host that has been asleep for an hour
 * draw the right frame the instant it wakes, without replaying the hour.
 *
 * ## The model
 *
 * Each slot runs the same cycle of length `period = transition + hold`: a transition into a new
 * photo, then the photo holding still. Slots are offset from one another by [CollageChangeMode], so
 * they change in turn, together, in a ripple or irregularly.
 *
 * Every slot change is an *event*, numbered so that events happen in increasing order of time: slot
 * rank `r`'s `k`-th change is event `k × slots + r`. Event `e` shows item `order[e mod n]` (with a
 * slow drift, below). The slots on screen always hold the latest [slotCount] events, and each slot
 * mid-transition also shows its outgoing photo, from [slotCount] events earlier — so with `c` slots
 * transitioning at once, the photos on screen are `slotCount + c` consecutive events, and no photo
 * appears twice as long as there are at least `slotCount + c + 1` of them (the `+ 1` absorbs the
 * drift's skip). In [CollageChangeMode.ONE_BY_ONE] with transitions no longer than
 * `period / slots`, `c` is never more than 1, so `slotCount + 2` photos are enough. When every slot
 * changes at once ([CollageChangeMode.ALL_TOGETHER], [CollageChangeMode.WAVE]), `c` reaches
 * `slotCount`, and with fewer than `2 × slotCount + 1` photos a photo leaving one slot can be seen
 * arriving in another — unavoidable, since that many photos are genuinely on screen together.
 *
 * The drift: when the item count and slot count share a factor, a plain `e mod n` would pin each
 * slot to a subset of photos for ever (4 slots, 8 photos → slot 0 alternates A, E, A, E…). Every
 * `lcm(n, slots)` events the whole order slips by one, so over time every photo visits every slot.
 */
class CollageTimeline(
    val layer: CollageLayer,
    val slotCount: Int,
    /** Each slot's centre in the layout, 0..1 of the box — only [CollageChangeMode.WAVE] uses it. */
    slotCentres: List<Pair<Float, Float>> = emptyList(),
) {

    /** One slot's state at an instant. */
    data class SlotState(
        val slot: Int,
        /** Index into [CollageLayer.items] of the photo arriving or shown; -1 when there are none. */
        val item: Int,
        /** The photo being replaced, for the duration of a transition; -1 when settled. */
        val previousItem: Int,
        /** 0..1 through the transition; exactly 1 once settled. */
        val progress: Float,
        val transition: CollageTransition,
        /** The change that brought [item] in. Seeds anything that should vary per change. */
        val event: Long,
        /** How long ago [item]'s transition started, in ms. Drives Ken Burns and video start. */
        val itemAgeMillis: Long,
        /** When this slot's next transition starts, in wall-clock ms. */
        val nextChangeAt: Long,
    ) {
        val isTransitioning: Boolean get() = previousItem >= 0 && progress < 1f
    }

    val itemCount: Int = layer.items.size

    val transitionMillis: Long = layer.transitionMillis.coerceAtLeast(0).toLong()
    val holdMillis: Long = (layer.holdSeconds * 1000f).toLong().coerceAtLeast(MIN_HOLD_MILLIS)

    /**
     * One slot's full cycle: its transition, then its photo holding.
     *
     * Normally `hold + transition`. But when slots take turns ([CollageChangeMode.ONE_BY_ONE],
     * [CollageChangeMode.RANDOM]), consecutive changes are spaced at least a transition plus
     * [MIN_QUIET_BETWEEN_CHANGES_MILLIS] apart, and the cycle stretches to fit — so on a layout with
     * many slots a photo stays up longer than [CollageLayer.holdSeconds].
     *
     * Without that, the default 10-slot mosaic (5s hold, 0.9s transitions) starts a change every
     * 590ms, inside the previous one's 900ms: some slot is *always* mid-transition, and a host that
     * only draws during transitions never stops drawing. On a wallpaper that is a frame loop for as
     * long as the home screen is up. Turn-taking is meant to read as one tile at a time anyway.
     */
    val periodMillis: Long = when (layer.changeMode) {
        CollageChangeMode.ONE_BY_ONE, CollageChangeMode.RANDOM ->
            maxOf(holdMillis + transitionMillis, (transitionMillis + MIN_QUIET_BETWEEN_CHANGES_MILLIS) * slotCount)
        CollageChangeMode.ALL_TOGETHER, CollageChangeMode.WAVE -> holdMillis + transitionMillis
    }

    private val transitions: List<CollageTransition> =
        layer.transitions.distinct().ifEmpty { listOf(CollageTransition.CROSSFADE) }

    /** The order photos are dealt in: shuffled once per seed, or as the user arranged them. */
    private val order: IntArray = IntArray(itemCount) { it }.also { indices ->
        if (layer.order == CollageOrder.SHUFFLE) shuffle(indices, Random(mix(layer.seed.toLong(), SALT_ORDER)))
    }

    /** Slot index → its rank in event order. Rank 0 changes first in each round. */
    private val rankOfSlot: IntArray

    /** Slot index → how far its cycle lags the collage's, in ms. Always increasing with rank. */
    private val offsetOfSlot: LongArray

    /** Every this many events the deal order slips by one; 0 when it never needs to. */
    private val driftEvery: Long

    /**
     * The longest stretch with no slot starting a change, in ms. Hosts draw nothing through a hold,
     * so this is the longest a collage can go between draws — and so how far ahead a draw has to
     * look to have each upcoming photo decoded before its change starts.
     */
    val longestQuietMillis: Long

    init {
        val slots = slotCount.coerceAtLeast(0)
        val ranking: IntArray = when (layer.changeMode) {
            CollageChangeMode.WAVE -> {
                // Top-left first: by the sum of the centre's coordinates, ties broken left to right.
                (0 until slots).sortedWith(
                    compareBy<Int>(
                        { slotCentres.getOrNull(it)?.let { (x, y) -> x + y } ?: it.toFloat() },
                        { slotCentres.getOrNull(it)?.first ?: 0f },
                    ),
                ).toIntArray()
            }

            else -> IntArray(slots) { it }.also { indices ->
                if (layer.order == CollageOrder.SHUFFLE || layer.changeMode == CollageChangeMode.RANDOM) {
                    shuffle(indices, Random(mix(layer.seed.toLong(), SALT_SLOTS)))
                }
            }
        }
        // `ranking` lists slots in the order they change; invert it.
        rankOfSlot = IntArray(slots).also { ranks -> ranking.forEachIndexed { rank, slot -> ranks[slot] = rank } }

        offsetOfSlot = LongArray(slots) { slot ->
            val rank = rankOfSlot[slot]
            when (layer.changeMode) {
                CollageChangeMode.ALL_TOGETHER -> 0L
                CollageChangeMode.ONE_BY_ONE -> rank * periodMillis / slots.coerceAtLeast(1)
                CollageChangeMode.WAVE -> {
                    val spread = minOf(periodMillis / 2, MAX_WAVE_SPREAD_MILLIS)
                    if (slots <= 1) 0L else rank * spread / (slots - 1)
                }
                // Irregular but still in rank order, so event numbers stay in time order: each slot
                // lands somewhere inside its own share of the period. The jitter is bounded so two
                // neighbouring changes are always at least a transition apart — irregular, but
                // still one at a time.
                CollageChangeMode.RANDOM -> {
                    val share = periodMillis / slots.coerceAtLeast(1)
                    val jitter = (share - transitionMillis).coerceAtLeast(0L) * 0.8f
                    rank * share + (unitHash(layer.seed.toLong(), rank.toLong(), SALT_JITTER) * jitter).toLong()
                }
            }
        }

        longestQuietMillis = if (slots == 0 || periodMillis <= 0L) {
            periodMillis
        } else {
            val starts = offsetOfSlot.map { Math.floorMod(it, periodMillis) }.sorted()
            val wrap = periodMillis - starts.last() + starts.first()
            maxOf(wrap, starts.zipWithNext { a, b -> b - a }.maxOrNull() ?: 0L)
        }

        driftEvery = if (itemCount > 0 && slots > 0 && gcd(itemCount, slots) > 1) {
            lcm(itemCount.toLong(), slots.toLong())
        } else {
            0L
        }
    }

    /** [slot]'s state at [timeMillis]. */
    fun slotState(slot: Int, timeMillis: Long): SlotState {
        if (slot !in 0 until slotCount || periodMillis <= 0L) {
            return SlotState(slot, -1, -1, 1f, CollageTransition.CUT, 0L, 0L, Long.MAX_VALUE)
        }
        val local = timeMillis - offsetOfSlot[slot]
        val round = Math.floorDiv(local, periodMillis)
        val phase = local - round * periodMillis
        val event = round * slotCount + rankOfSlot[slot]

        val transitioning = phase < transitionMillis && itemCount > 1
        val progress = if (transitioning) phase.toFloat() / transitionMillis.toFloat() else 1f

        return SlotState(
            slot = slot,
            item = itemFor(event),
            previousItem = if (transitioning) itemFor(event - slotCount) else -1,
            progress = progress,
            transition = transitionFor(event),
            event = event,
            itemAgeMillis = phase,
            nextChangeAt = timeMillis - phase + periodMillis,
        )
    }

    /** The item event [event] deals, or -1 when there are no items. */
    fun itemFor(event: Long): Int {
        if (itemCount == 0) return -1
        val drift = if (driftEvery > 0L) Math.floorDiv(event, driftEvery) else 0L
        return order[Math.floorMod(event + drift, itemCount.toLong()).toInt()]
    }

    fun transitionFor(event: Long): CollageTransition =
        transitions[Math.floorMod(mix(layer.seed.toLong(), event, SALT_TRANSITION), transitions.size.toLong()).toInt()]

    /**
     * Items worth having decoded at [timeMillis]: everything on screen, everything mid-transition,
     * and what each slot changing within [lookaheadMillis] will bring in next — so a photo is ready
     * before its transition starts. The default looks ahead to every slot's next change.
     */
    fun itemsNeeded(timeMillis: Long, lookaheadMillis: Long = Long.MAX_VALUE): Set<Int> = buildSet {
        val horizon = if (lookaheadMillis == Long.MAX_VALUE) Long.MAX_VALUE else timeMillis + lookaheadMillis
        for (slot in 0 until slotCount) {
            val state = slotState(slot, timeMillis)
            if (state.item >= 0) add(state.item)
            if (state.previousItem >= 0) add(state.previousItem)
            if (state.nextChangeAt <= horizon) {
                val next = itemFor(state.event + slotCount)
                if (next >= 0) add(next)
            }
        }
    }

    /**
     * How long until the collage next looks different: 0 while any slot is mid-transition (or Ken
     * Burns is moving things), otherwise the time to the next transition's start. Null when nothing
     * will ever change — fewer than two photos and no Ken Burns.
     */
    fun millisUntilNextChange(timeMillis: Long): Long? {
        if (slotCount == 0 || itemCount == 0) return null
        if (layer.kenBurns) return 0L
        if (itemCount < 2) return null
        var soonest = Long.MAX_VALUE
        for (slot in 0 until slotCount) {
            val state = slotState(slot, timeMillis)
            if (state.isTransitioning) return 0L
            soonest = minOf(soonest, state.nextChangeAt - timeMillis)
        }
        return soonest.coerceAtLeast(0L)
    }

    companion object {
        /** Anything shorter reads as flicker rather than a slideshow. */
        const val MIN_HOLD_MILLIS = 250L

        /**
         * Stillness between one slot's change ending and the next starting, when slots take turns:
         * long enough for a host to sleep, short enough that the collage still feels alive.
         */
        const val MIN_QUIET_BETWEEN_CHANGES_MILLIS = 1_000L

        /** A wave longer than this stops reading as one movement. */
        const val MAX_WAVE_SPREAD_MILLIS = 1_400L

        private const val SALT_ORDER = 0x51ED_0001L
        private const val SALT_SLOTS = 0x51ED_0002L
        private const val SALT_JITTER = 0x51ED_0003L
        private const val SALT_TRANSITION = 0x51ED_0004L

        /**
         * A well-mixed, non-negative hash of the inputs (SplitMix64 finaliser).
         *
         * Fixed-arity overloads rather than one `vararg`: the renderer hashes per slot per frame
         * (transition picks, Ken Burns), and every `vararg` call allocates its array.
         */
        fun mix(a: Long, b: Long): Long = finish(step(step(SEED, a), b))

        fun mix(a: Long, b: Long, c: Long): Long = finish(step(step(step(SEED, a), b), c))

        /** [mix], as a float in 0..1. */
        fun unitHash(a: Long, b: Long, c: Long): Float = (mix(a, b, c) ushr 40).toFloat() / (1L shl 23).toFloat()

        private const val SEED = -0x61c8_8646_80b5_83ebL // 0x9E3779B97F4A7C15

        private fun step(hash: Long, value: Long): Long {
            var h = hash xor value
            h = (h xor (h ushr 30)) * -0x40a7_b892_e31b_1a47L
            h = (h xor (h ushr 27)) * -0x6b2f_b644_ecce_ee15L
            return h xor (h ushr 31)
        }

        private fun finish(hash: Long): Long = hash and Long.MAX_VALUE

        private fun shuffle(values: IntArray, random: Random) {
            for (i in values.lastIndex downTo 1) {
                val j = random.nextInt(i + 1)
                val swap = values[i]
                values[i] = values[j]
                values[j] = swap
            }
        }

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        private fun lcm(a: Long, b: Long): Long = a / gcd(a.toInt(), b.toInt()) * b
    }
}
