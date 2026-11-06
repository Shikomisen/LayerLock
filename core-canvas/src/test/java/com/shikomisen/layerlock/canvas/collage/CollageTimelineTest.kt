package com.shikomisen.layerlock.canvas.collage

import com.shikomisen.layerlock.canvas.collage.CollageTimeline.SlotState
import com.shikomisen.layerlock.scene.CollageChangeMode
import com.shikomisen.layerlock.scene.CollageItem
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageLayout
import com.shikomisen.layerlock.scene.CollageLayouts
import com.shikomisen.layerlock.scene.CollageOrder
import com.shikomisen.layerlock.scene.CollageTransition
import com.shikomisen.layerlock.scene.Transform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/**
 * Pins down the guarantees [CollageTimeline]'s KDoc makes.
 *
 * [CollagePlan] is deliberately not touched: its class holds an `android.util.LruCache` and builds
 * `android.graphics.Path`s, which are stubs that throw on the JVM. The slot centres WAVE needs are
 * worked out here from the layout's cells instead, the same way `CollagePlan.slotCentres` does.
 */
class CollageTimelineTest {

    // ---- Fixtures -----------------------------------------------------------------------------------

    /** One real layout per distinct slot count (1, 2, 4, 6 … 15), so WAVE ripples over real centres. */
    private val layoutsBySlotCount: List<CollageLayout> =
        CollageLayouts.all.distinctBy { it.slotCount }.sortedBy { it.slotCount }

    private val seeds = listOf(1, 7, -123_456)

    /** Before 1970, straddling it, and present-day wall-clock millis. */
    private val epochs = listOf(-3_600_000L, -20_000L, NOW)

    /** (hold seconds, transition ms): the defaults, and a fast cycle where transitions overlap heavily. */
    private val timings = listOf(5f to 900, 1f to 2_000)

    private fun collage(
        itemCount: Int,
        layout: CollageLayout = CollageLayouts.get(CollageLayouts.DEFAULT_ID),
        mode: CollageChangeMode = CollageChangeMode.ONE_BY_ONE,
        order: CollageOrder = CollageOrder.SHUFFLE,
        seed: Int = 1,
        holdSeconds: Float = 5f,
        transitionMillis: Int = 900,
        transitions: List<CollageTransition> = CollageTransition.DEFAULT_SET,
        kenBurns: Boolean = false,
    ) = CollageLayer(
        id = "collage",
        transform = Transform(x = 540f, y = 1200f),
        layout = layout.id,
        items = List(itemCount) { CollageItem(uri = "content://media/external/images/media/$it") },
        holdSeconds = holdSeconds,
        transitionMillis = transitionMillis,
        transitions = transitions,
        changeMode = mode,
        order = order,
        seed = seed,
        kenBurns = kenBurns,
    )

    /** Each slot's centre, 0..1 of the box — computed exactly as `CollagePlan.slotCentres` does. */
    private fun centresOf(layout: CollageLayout): List<Pair<Float, Float>> = layout.slots.map { cells ->
        val minColumn = cells.minOf { it.column }
        val maxColumn = cells.maxOf { it.column } + 1
        val minRow = cells.minOf { it.row }
        val maxRow = cells.maxOf { it.row } + 1
        ((minColumn + maxColumn) / 2f / layout.columns) to ((minRow + maxRow) / 2f / layout.rows)
    }

    private fun timelineOf(layer: CollageLayer): CollageTimeline {
        val layout = CollageLayouts.get(layer.layout)
        return CollageTimeline(layer, layout.slotCount, centresOf(layout))
    }

    private fun CollageTimeline.states(time: Long): List<SlotState> = (0 until slotCount).map { slotState(it, time) }

    /**
     * Every instant in [from]..[until] at which what the collage draws can change: each slot's
     * transition starts and ends, plus [from]. Nothing changes between two of these, so checking each
     * one checks every instant in the window. Walks the schedule through the public API only.
     */
    private fun CollageTimeline.changeMoments(from: Long, until: Long): LongArray {
        val moments = HashSet<Long>()
        moments += from
        for (slot in 0 until slotCount) {
            var start = from - slotState(slot, from).itemAgeMillis
            while (start <= until) {
                if (start >= from) moments += start
                val end = start + transitionMillis
                if (end in from..until) moments += end
                start = slotState(slot, start).nextChangeAt
            }
        }
        return moments.toLongArray().also { it.sort() }
    }

    /** Pseudo-random instants: within [span] of each epoch, and anywhere within ±60 years of 1970. */
    private fun randomTimes(seed: Long, span: Long, count: Int): LongArray {
        val random = Random(seed)
        return LongArray(count) { index ->
            if (index % 4 == 3) {
                ((random.nextDouble() * 2.0 - 1.0) * FAR).toLong()
            } else {
                epochs[random.nextInt(epochs.size)] + (random.nextDouble() * span).toLong()
            }
        }
    }

    /**
     * Times to check a timeline at: every change moment through one full cycle of its pattern from
     * each epoch, then random instants. The deal and the schedule together repeat every
     * `itemCount` rounds (the drift included), so `itemCount + 1` rounds sees every combination.
     */
    private fun CollageTimeline.sampleTimes(randomSamples: Int = RANDOM_SAMPLES): Sequence<Long> = sequence {
        val span = (itemCount + 1).coerceAtLeast(2) * periodMillis
        for (epoch in epochs) yieldAll(changeMoments(epoch, epoch + span).asSequence())
        yieldAll(randomTimes(itemCount * 1_000L + slotCount, span, randomSamples).asSequence())
    }

    /** The first photo drawn twice — incoming photos, plus outgoing ones mid-transition — or null. */
    private fun repeatedItem(itemCount: Int, states: List<SlotState>): Int? {
        val seen = BooleanArray(itemCount)
        for (state in states) {
            for (item in intArrayOf(state.item, state.previousItem)) {
                if (item < 0) continue
                if (seen[item]) return item
                seen[item] = true
            }
        }
        return null
    }

    private fun describe(states: List<SlotState>): String = states.joinToString("; ") {
        "slot ${it.slot}: item ${it.item} prev ${it.previousItem} event ${it.event} age ${it.itemAgeMillis}ms"
    }

    private fun describe(layer: CollageLayer, slots: Int): String =
        "${layer.changeMode}/${layer.order} seed ${layer.seed}, ${layer.layout} ($slots slots), " +
            "${layer.items.size} items, hold ${layer.holdSeconds}s, transition ${layer.transitionMillis}ms"

    /**
     * Item counts to try against [slots] slots: just over the slot count, the old `slots + 2`, counts
     * sharing a factor with [slots] (where a plain `e mod n` would pin slots to a subset), and enough
     * for every slot to transition at once.
     */
    private fun itemCountsFor(slots: Int): List<Int> {
        val sharing = if (slots > 1) (slots + 2..4 * slots + 2).first { gcd(it, slots) > 1 } else null
        return listOfNotNull(
            slots + 1, slots + 2, slots + 3, sharing, 2 * slots, 2 * slots + 1, 2 * slots + 2, 3 * slots,
        ).filter { it >= 2 }.distinct().sorted()
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    // ---- No photo twice at once ---------------------------------------------------------------------

    /**
     * With `c` slots mid-transition, the slots show events `E-S+1..E` and the `c` outgoing photos are
     * those events less `S`, so `S + c` consecutive events are on screen; the drift can skip one index
     * inside that window. So `itemCount >= S + c + 1` must mean no photo is drawn twice — at every
     * instant, in every mode.
     */
    private fun assertNoRepeatsWhenThereAreEnoughItems(mode: CollageChangeMode) {
        val failures = mutableListOf<String>()
        var configurations = 0
        var checkedOverlapping = 0L
        for (layout in layoutsBySlotCount) {
            val slots = layout.slotCount
            for ((holdSeconds, transitionMillis) in timings) {
                for (itemCount in itemCountsFor(slots)) {
                    for (order in CollageOrder.entries) {
                        for (seed in seeds) {
                            configurations++
                            val layer = collage(itemCount, layout, mode, order, seed, holdSeconds, transitionMillis)
                            val timeline = timelineOf(layer)
                            for (time in timeline.sampleTimes()) {
                                val states = timeline.states(time)
                                val transitioning = states.count { it.isTransitioning }
                                if (itemCount < slots + transitioning + 1) continue
                                if (transitioning > 1) checkedOverlapping++
                                val repeated = repeatedItem(itemCount, states) ?: continue
                                failures += "${describe(layer, slots)}: item $repeated drawn twice at t=$time " +
                                    "with $transitioning transitioning [${describe(states)}]"
                                break
                            }
                        }
                    }
                }
            }
        }
        if (failures.isNotEmpty()) {
            fail(
                "$mode: ${failures.size} of $configurations configurations draw a photo twice although " +
                    "itemCount >= slots + transitioning + 1. First few:\n" + failures.take(6).joinToString("\n"),
            )
        }
        // Turn-taking modes are spaced so transitions never overlap (see the next tests); the modes
        // where every slot changes at once must actually have exercised the overlapping case.
        if (mode == CollageChangeMode.ALL_TOGETHER || mode == CollageChangeMode.WAVE) {
            assertTrue("$mode: never checked a moment with overlapping transitions", checkedOverlapping > 0)
        }
    }

    /**
     * When slots take turns, changes are spaced a transition plus [CollageTimeline.MIN_QUIET_BETWEEN_CHANGES_MILLIS]
     * apart (random: at least a transition apart), stretching the cycle if need be — so a host that only
     * draws during transitions gets to sleep, and only one tile ever moves at a time.
     */
    private fun assertTurnTakingNeverOverlaps(mode: CollageChangeMode, minimumGap: (CollageTimeline) -> Long) {
        val failures = mutableListOf<String>()
        for (layout in layoutsBySlotCount) {
            val slots = layout.slotCount
            for ((holdSeconds, transitionMillis) in timings) {
                for (seed in seeds) {
                    val layer = collage(slots + 2, layout, mode, CollageOrder.SHUFFLE, seed, holdSeconds, transitionMillis)
                    val timeline = timelineOf(layer)
                    assertTrue(
                        "${describe(layer, slots)}: period ${timeline.periodMillis} shorter than hold + transition",
                        timeline.periodMillis >= timeline.holdMillis + timeline.transitionMillis,
                    )
                    // Every change start within one cycle, in order, plus the first of the next cycle.
                    val starts = (0 until slots).map { slot -> timeline.slotState(slot, NOW).nextChangeAt }.sorted()
                    val gaps = starts.zipWithNext { a, b -> b - a } + (starts.first() + timeline.periodMillis - starts.last())
                    val tightest = gaps.minOrNull() ?: continue
                    if (slots > 1 && tightest < minimumGap(timeline)) {
                        failures += "${describe(layer, slots)}: changes only ${tightest}ms apart, need ${minimumGap(timeline)}"
                    }
                    for (time in timeline.sampleTimes(randomSamples = 100)) {
                        val transitioning = timeline.states(time).count { it.isTransitioning }
                        if (transitioning > 1) {
                            failures += "${describe(layer, slots)}: $transitioning transitioning at t=$time"
                            break
                        }
                    }
                }
            }
        }
        assertTrue(failures.take(6).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun `one by one spaces changes a transition plus a quiet second apart`() =
        assertTurnTakingNeverOverlaps(CollageChangeMode.ONE_BY_ONE) { timeline ->
            // Integer division of the period over the slots can lose up to a millisecond a slot.
            timeline.transitionMillis + CollageTimeline.MIN_QUIET_BETWEEN_CHANGES_MILLIS - timeline.slotCount
        }

    @Test
    fun `random changes irregularly but never two at once`() =
        assertTurnTakingNeverOverlaps(CollageChangeMode.RANDOM) { timeline -> timeline.transitionMillis }

    @Test
    fun `the default mosaic sleeps between changes`() {
        val layout = CollageLayouts.get(CollageLayouts.DEFAULT_ID)
        val timeline = timelineOf(collage(20, layout, CollageChangeMode.ONE_BY_ONE))
        var sleeping = 0
        var total = 0
        var time = NOW
        while (time < NOW + timeline.periodMillis) {
            total++
            if (timeline.millisUntilNextChange(time) != 0L) sleeping++
            time += 10
        }
        // 0.9s of transition per 1.9s step: a little over half the time there is nothing to draw.
        assertTrue("asleep only $sleeping of $total samples", sleeping * 2 >= total)
    }

    @Test
    fun `one by one never draws a photo twice when there are enough for the transitions in flight`() =
        assertNoRepeatsWhenThereAreEnoughItems(CollageChangeMode.ONE_BY_ONE)

    @Test
    fun `all together never draws a photo twice when there are enough for the transitions in flight`() =
        assertNoRepeatsWhenThereAreEnoughItems(CollageChangeMode.ALL_TOGETHER)

    @Test
    fun `wave never draws a photo twice when there are enough for the transitions in flight`() =
        assertNoRepeatsWhenThereAreEnoughItems(CollageChangeMode.WAVE)

    @Test
    fun `random never draws a photo twice when there are enough for the transitions in flight`() =
        assertNoRepeatsWhenThereAreEnoughItems(CollageChangeMode.RANDOM)

    @Test
    fun `one by one with transitions no longer than period over slots needs only slotCount + 2 photos`() {
        val failures = mutableListOf<String>()
        for (layout in layoutsBySlotCount) {
            val slots = layout.slotCount
            for (holdSeconds in listOf(0.5f, 2f, 5f, 30f)) {
                val holdMillis = (holdSeconds * 1000f).toLong()
                // transition × slots ≤ hold + transition  ⇔  transition ≤ hold ÷ (slots − 1).
                val longest = if (slots == 1) 5_000L else minOf(5_000L, holdMillis / (slots - 1))
                val sharing = if (slots > 1) (slots + 2..4 * slots + 2).first { gcd(it, slots) > 1 } else null
                for (transitionMillis in listOf(longest, longest / 2, 1L).filter { it > 0 }.distinct()) {
                    for (itemCount in listOfNotNull(slots + 2, sharing).distinct()) {
                        for (order in CollageOrder.entries) {
                            for (seed in seeds) {
                                val layer = collage(
                                    itemCount, layout, CollageChangeMode.ONE_BY_ONE, order, seed,
                                    holdSeconds, transitionMillis.toInt(),
                                )
                                val timeline = timelineOf(layer)
                                assertTrue(
                                    "Premise: ${describe(layer, slots)}",
                                    timeline.transitionMillis * slots <= timeline.periodMillis,
                                )
                                for (time in timeline.sampleTimes(randomSamples = 300)) {
                                    val states = timeline.states(time)
                                    val transitioning = states.count { it.isTransitioning }
                                    val repeated = repeatedItem(itemCount, states)
                                    if (transitioning > 1 || repeated != null) {
                                        failures += "${describe(layer, slots)} at t=$time: $transitioning " +
                                            "transitioning, repeated item $repeated [${describe(states)}]"
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(failures.take(6).joinToString("\n"), failures.isEmpty())
    }

    // ---- The model ----------------------------------------------------------------------------------

    @Test
    fun `slots show the latest slotCount events and fade out the one slotCount before`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                for ((holdSeconds, transitionMillis) in timings) {
                    for (itemCount in listOf(slots + 2, 2 * slots + 1)) {
                        for (order in CollageOrder.entries) {
                            val layer = collage(itemCount, layout, mode, order, seed = 3, holdSeconds, transitionMillis)
                            val timeline = timelineOf(layer)
                            for (time in timeline.sampleTimes(randomSamples = 200)) {
                                val states = timeline.states(time)
                                fun context() = "${describe(layer, slots)} at t=$time [${describe(states)}]"

                                val events = states.map { it.event }.sorted()
                                val latest = events.last()
                                if (events != (latest - slots + 1..latest).toList()) {
                                    fail("Slots don't hold the latest $slots events: ${context()}")
                                }
                                // Transitions start in event order and all last as long, so the ones in
                                // flight are always the newest events.
                                val inFlight = states.filter { it.isTransitioning }.map { it.event }.sorted()
                                if (inFlight != (latest - inFlight.size + 1..latest).toList()) {
                                    fail("Transitioning slots aren't the newest events: ${context()}")
                                }
                                states.forEach { state ->
                                    if (state.item != timeline.itemFor(state.event)) fail("item ≠ itemFor(event): ${context()}")
                                    val outgoing = if (state.isTransitioning) timeline.itemFor(state.event - slots) else -1
                                    if (state.previousItem != outgoing) fail("previousItem ≠ event − slots: ${context()}")
                                    if (state.transition != timeline.transitionFor(state.event)) {
                                        fail("transition ≠ transitionFor(event): ${context()}")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `event numbers follow the clock across slots`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                for ((holdSeconds, transitionMillis) in timings) {
                    for (order in CollageOrder.entries) {
                        for (seed in seeds) {
                            val layer = collage(slots + 2, layout, mode, order, seed, holdSeconds, transitionMillis)
                            val timeline = timelineOf(layer)
                            for (epoch in epochs) {
                                val starts = mutableListOf<Pair<Long, Long>>() // event to the time it starts
                                for (slot in 0 until slots) {
                                    var time = epoch
                                    repeat(4) {
                                        val state = timeline.slotState(slot, time)
                                        starts += state.event to time - state.itemAgeMillis
                                        time = state.nextChangeAt
                                    }
                                }
                                val byEvent = starts.sortedBy { it.first }
                                val first = byEvent.first().first
                                assertEquals(
                                    "Events not consecutive: ${describe(layer, slots)}",
                                    (first until first + 4 * slots).toList(),
                                    byEvent.map { it.first },
                                )
                                byEvent.zipWithNext().forEach { (earlier, later) ->
                                    assertTrue(
                                        "Event ${later.first} starts at ${later.second}, before event " +
                                            "${earlier.first} at ${earlier.second}: ${describe(layer, slots)}",
                                        later.second >= earlier.second,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `each slot moves forward one event round at a time, exactly one period apart`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                for ((holdSeconds, transitionMillis) in timings) {
                    for (order in CollageOrder.entries) {
                        val layer = collage(slots + 2, layout, mode, order, seed = 11, holdSeconds, transitionMillis)
                        val timeline = timelineOf(layer)
                        val period = timeline.periodMillis
                        for (slot in 0 until slots) {
                            for (epoch in epochs) {
                                var state = timeline.slotState(slot, epoch)
                                var changeAt = state.nextChangeAt
                                assertTrue(changeAt > epoch && changeAt - epoch <= period)
                                repeat(6) {
                                    val before = timeline.slotState(slot, changeAt - 1)
                                    val after = timeline.slotState(slot, changeAt)
                                    val context = "${describe(layer, slots)}, slot $slot, change at $changeAt"
                                    assertEquals(context, state.event, before.event)
                                    assertEquals(context, state.event + slots, after.event)
                                    assertEquals(context, 0L, after.itemAgeMillis)
                                    assertEquals(context, changeAt + period, after.nextChangeAt)
                                    state = after
                                    changeAt = after.nextChangeAt
                                }

                                // A random walk forward: the event never goes back.
                                val random = Random(slot * 31L + epoch)
                                var time = epoch
                                var last = timeline.slotState(slot, time)
                                repeat(300) {
                                    time += 1 + random.nextInt((period / 2).toInt())
                                    val now = timeline.slotState(slot, time)
                                    assertTrue("Event went back at $time", now.event >= last.event)
                                    assertEquals(0L, Math.floorMod(now.event - last.event, slots.toLong()))
                                    last = now
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `progress runs through 0 to 1 and is exactly 1 once settled`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                for ((holdSeconds, transitionMillis) in timings + (2f to 0)) {
                    for (itemCount in listOf(1, slots + 2)) {
                        val layer = collage(itemCount, layout, mode, seed = 5, holdSeconds = holdSeconds, transitionMillis = transitionMillis)
                        val timeline = timelineOf(layer)
                        val extra = epochs.flatMap { epoch ->
                            // Mid-transition and one millisecond before the end, for every slot.
                            (0 until slots).flatMap { slot ->
                                val start = timeline.slotState(slot, epoch).nextChangeAt
                                listOf(start + timeline.transitionMillis / 2, start + timeline.transitionMillis - 1)
                            }
                        }
                        for (time in timeline.sampleTimes(randomSamples = 200) + extra.asSequence()) {
                            timeline.states(time).forEach { state ->
                                val context = "${describe(layer, slots)} at t=$time: $state"
                                assertTrue(context, state.progress in 0f..1f)
                                assertTrue(context, state.itemAgeMillis in 0 until timeline.periodMillis)
                                assertEquals(context, time - state.itemAgeMillis + timeline.periodMillis, state.nextChangeAt)
                                val shouldTransition = itemCount > 1 && state.itemAgeMillis < timeline.transitionMillis
                                assertEquals(context, shouldTransition, state.isTransitioning)
                                if (state.isTransitioning) {
                                    assertTrue(context, state.previousItem >= 0)
                                    assertTrue(context, state.progress < 1f)
                                    assertEquals(
                                        context,
                                        state.itemAgeMillis.toFloat() / timeline.transitionMillis,
                                        state.progress,
                                        1e-6f,
                                    )
                                } else {
                                    assertEquals(context, 1f, state.progress, 0f)
                                    assertEquals(context, -1, state.previousItem)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- The drift ----------------------------------------------------------------------------------

    @Test
    fun `four slots and eight photos are not pinned to two photos each`() {
        // The KDoc's own example: without the drift, slot 0 would alternate A, E, A, E… for ever.
        val timeline = CollageTimeline(collage(8, order = CollageOrder.IN_ORDER), slotCount = 4)
        for (slot in 0 until 4) {
            val seen = mutableSetOf<Int>()
            var time = NOW
            repeat(2 * 8 + 2) {
                val state = timeline.slotState(slot, time)
                seen += state.item
                time = state.nextChangeAt
            }
            assertEquals("Slot $slot", (0 until 8).toSet(), seen)
        }
    }

    @Test
    fun `over a long enough run every photo visits every slot`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                val counts = (itemCountsFor(slots) + listOf(slots, (slots / 2).coerceAtLeast(2), 4 * slots))
                    .filter { it >= 2 }.distinct()
                for (itemCount in counts) {
                    for (order in CollageOrder.entries) {
                        val layer = collage(itemCount, layout, mode, order, seed = 21)
                        val timeline = timelineOf(layer)
                        for (epoch in listOf(-3_600_000L, NOW)) {
                            for (slot in 0 until slots) {
                                val seen = mutableSetOf<Int>()
                                var time = epoch
                                repeat(2 * itemCount + 2) {
                                    val state = timeline.slotState(slot, time)
                                    seen += state.item
                                    time = state.nextChangeAt
                                }
                                assertEquals(
                                    "${describe(layer, slots)}: slot $slot from $epoch",
                                    (0 until itemCount).toSet(),
                                    seen,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- Determinism and seeds ----------------------------------------------------------------------

    @Test
    fun `the same layer and time always give the same picture`() {
        val layout = CollageLayouts.get(CollageLayouts.DEFAULT_ID)
        for (mode in CollageChangeMode.entries) {
            val layer = collage(layout.slotCount + 3, layout, mode, seed = 99)
            val first = timelineOf(layer)
            val second = timelineOf(layer.copy())
            val times = first.sampleTimes(randomSamples = 300).toList()

            val forwards = times.map { first.states(it) }
            // Asked in a different order, by a separately built timeline: no state carried between calls.
            val backwards = times.reversed().map { second.states(it) }.reversed()
            assertEquals(forwards, backwards)
            assertEquals(forwards, times.map { first.states(it) })
        }
    }

    @Test
    fun `different seeds deal different shuffles`() {
        val layout = CollageLayouts.get(CollageLayouts.DEFAULT_ID)
        val itemCount = 12
        fun deal(timeline: CollageTimeline) = (0L until timeline.itemCount).map { timeline.itemFor(it) }

        val deals = (1..20).map { seed -> deal(timelineOf(collage(itemCount, layout, seed = seed))) }
        deals.forEach { assertEquals((0 until itemCount).toSet(), it.toSet()) }
        assertNotEquals(deals[0], deals[1])
        assertTrue("Only ${deals.toSet().size} distinct deals from 20 seeds", deals.toSet().size >= 18)

        // Shuffle also varies which slot changes first.
        val slotOrders = (1..20).map { seed ->
            timelineOf(collage(itemCount, layout, seed = seed)).states(NOW).map { Math.floorMod(it.event, layout.slotCount.toLong()) }
        }
        assertTrue(slotOrders.toSet().size > 1)

        // And which transition each change gets.
        val picks = (1..20).map { seed ->
            val timeline = timelineOf(collage(itemCount, layout, seed = seed))
            (0L until 40L).map { timeline.transitionFor(it) }
        }
        assertTrue(picks.toSet().size > 1)

        // In order deals the photos as arranged, whatever the seed, and slots change in index order.
        (1..5).forEach { seed ->
            val inOrder = timelineOf(collage(13, layout, order = CollageOrder.IN_ORDER, seed = seed))
            assertEquals((0 until 13).toList(), deal(inOrder))
            inOrder.states(NOW).forEach { assertEquals(it.slot.toLong(), Math.floorMod(it.event, layout.slotCount.toLong())) }
        }
    }

    // ---- Transitions --------------------------------------------------------------------------------

    @Test
    fun `transitionFor only picks enabled transitions and uses them all`() {
        val enabledSets = listOf(
            listOf(CollageTransition.PUSH_LEFT, CollageTransition.IRIS_IN, CollageTransition.GLITCH),
            listOf(CollageTransition.CUT, CollageTransition.CUT, CollageTransition.SPIN),
            listOf(CollageTransition.DOOR),
            CollageTransition.DEFAULT_SET,
            CollageTransition.entries.toList(),
        )
        for (enabled in enabledSets) {
            for (seed in seeds) {
                val timeline = CollageTimeline(collage(6, transitions = enabled, seed = seed), slotCount = 4)
                val picked = (-5_000L..5_000L).map { timeline.transitionFor(it) }
                assertTrue("Picked ${picked.toSet() - enabled.toSet()} from $enabled", enabled.containsAll(picked))
                assertEquals("Never picked ${enabled.toSet() - picked.toSet()}", enabled.toSet(), picked.toSet())
                assertEquals(timeline.transitionFor(1_234L), timeline.transitionFor(1_234L))
            }
        }
    }

    @Test
    fun `no enabled transitions means crossfade`() {
        val timeline = CollageTimeline(collage(6, transitions = emptyList()), slotCount = 4)
        (-1_000L..1_000L).forEach { assertEquals(CollageTransition.CROSSFADE, timeline.transitionFor(it)) }
        timeline.states(NOW + 1).forEach { assertEquals(CollageTransition.CROSSFADE, it.transition) }
    }

    // ---- What to decode -----------------------------------------------------------------------------

    @Test
    fun `itemsNeeded covers everything on screen and each slot's next photo`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                for (itemCount in listOf(0, 3, slots + 2, 2 * slots + 1)) {
                    val layer = collage(itemCount, layout, mode, seed = 4, holdSeconds = 1f, transitionMillis = 2_000)
                    val timeline = timelineOf(layer)
                    for (time in timeline.sampleTimes(randomSamples = 100)) {
                        val expected = buildSet {
                            timeline.states(time).forEach { state ->
                                if (state.item >= 0) add(state.item)
                                if (state.previousItem >= 0) add(state.previousItem)
                                // What the slot shows once its next transition starts.
                                val next = timeline.slotState(state.slot, state.nextChangeAt).item
                                if (next >= 0) add(next)
                            }
                        }
                        assertEquals("${describe(layer, slots)} at t=$time", expected, timeline.itemsNeeded(time))
                    }
                }
            }
        }
    }

    // ---- When to wake up ----------------------------------------------------------------------------

    @Test
    fun `millisUntilNextChange is 0 exactly while some slot is transitioning`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount) {
                val slots = layout.slotCount
                for ((holdSeconds, transitionMillis) in timings + (2f to 0)) {
                    val layer = collage(slots + 2, layout, mode, seed = 8, holdSeconds = holdSeconds, transitionMillis = transitionMillis)
                    val timeline = timelineOf(layer)
                    for (time in timeline.sampleTimes(randomSamples = 200)) {
                        val states = timeline.states(time)
                        val wait = timeline.millisUntilNextChange(time)
                        val context = "${describe(layer, slots)} at t=$time"
                        if (states.any { it.isTransitioning }) {
                            assertEquals(context, 0L, wait)
                        } else {
                            assertTrue("$context: $wait", wait != null && wait > 0L && wait <= timeline.periodMillis)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `millisUntilNextChange is the exact wait until the first slot's next transition`() {
        val layouts = layoutsBySlotCount.filter { it.slotCount in setOf(1, 4, 10) }
        assertTrue(layouts.isNotEmpty())
        for (mode in CollageChangeMode.entries) {
            for (layout in layouts) {
                val slots = layout.slotCount
                for ((holdSeconds, transitionMillis) in listOf(5f to 900, 2f to 0)) {
                    val layer = collage(slots + 2, layout, mode, seed = 13, holdSeconds = holdSeconds, transitionMillis = transitionMillis)
                    val timeline = timelineOf(layer)
                    fun look(time: Long) = timeline.states(time).map { Triple(it.item, it.previousItem, it.progress) }

                    // Random instants, plus the instant each slot's transition finishes.
                    val random = Random(slots * 7L + transitionMillis)
                    val times = List(6) { epochs[it % epochs.size] + (random.nextDouble() * 3 * timeline.periodMillis).toLong() } +
                        (0 until slots).map { slot ->
                            timeline.slotState(slot, NOW).nextChangeAt + timeline.transitionMillis
                        }
                    for (time in times) {
                        val wait = timeline.millisUntilNextChange(time)
                        val context = "${describe(layer, slots)} at t=$time, wait $wait"
                        assertTrue(context, wait != null)
                        if (wait == 0L) {
                            assertTrue(context, timeline.states(time).any { it.isTransitioning })
                            continue
                        }
                        // Step a millisecond at a time: nothing changes before time + wait, something does at it.
                        val before = look(time)
                        for (step in 1 until wait!!) {
                            if (look(time + step) != before) fail("$context: changed after only ${step}ms")
                        }
                        assertNotEquals(context, before, look(time + wait))
                        if (timeline.transitionMillis > 0L) {
                            assertTrue(context, timeline.states(time + wait).any { it.isTransitioning })
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `millisUntilNextChange is null when nothing will ever change and 0 under Ken Burns`() {
        val layout = CollageLayouts.get(CollageLayouts.DEFAULT_ID)
        assertNull(timelineOf(collage(0, layout)).millisUntilNextChange(NOW))
        assertNull(timelineOf(collage(1, layout)).millisUntilNextChange(NOW))
        assertNull(CollageTimeline(collage(5, layout), slotCount = 0).millisUntilNextChange(NOW))
        assertNull(CollageTimeline(collage(5, layout, kenBurns = true), slotCount = 0).millisUntilNextChange(NOW))
        // No photos means nothing to pan across either.
        assertNull(timelineOf(collage(0, layout, kenBurns = true)).millisUntilNextChange(NOW))

        for (itemCount in listOf(1, 2, layout.slotCount + 2)) {
            val timeline = timelineOf(collage(itemCount, layout, kenBurns = true))
            randomTimes(itemCount.toLong(), 60_000L, 200).forEach {
                assertEquals("$itemCount items at $it", 0L, timeline.millisUntilNextChange(it))
            }
        }
    }

    // ---- Edge cases ---------------------------------------------------------------------------------

    @Test
    fun `with no photos every slot is empty and nothing is needed`() {
        for (mode in CollageChangeMode.entries) {
            val timeline = timelineOf(collage(0, mode = mode))
            assertEquals(0, timeline.itemCount)
            for (time in timeline.sampleTimes(randomSamples = 100)) {
                timeline.states(time).forEach { state ->
                    assertEquals(-1, state.item)
                    assertEquals(-1, state.previousItem)
                    assertEquals(1f, state.progress, 0f)
                    assertFalse(state.isTransitioning)
                }
                assertTrue(timeline.itemsNeeded(time).isEmpty())
            }
            assertEquals(-1, timeline.itemFor(0L))
            assertEquals(-1, timeline.itemFor(-17L))
        }
    }

    @Test
    fun `fewer photos than slots still deals valid photos and never transitions one into itself`() {
        for (mode in CollageChangeMode.entries) {
            for (layout in layoutsBySlotCount.filter { it.slotCount >= 4 }) {
                val slots = layout.slotCount
                for (itemCount in listOf(2, 3, slots - 1).filter { it in 2 until slots }.distinct()) {
                    for ((holdSeconds, transitionMillis) in timings) {
                        val layer = collage(itemCount, layout, mode, seed = 6, holdSeconds = holdSeconds, transitionMillis = transitionMillis)
                        val timeline = timelineOf(layer)
                        for (time in timeline.sampleTimes(randomSamples = 100)) {
                            timeline.states(time).forEach { state ->
                                val context = "${describe(layer, slots)} at t=$time: $state"
                                assertTrue(context, state.item in 0 until itemCount)
                                if (state.isTransitioning) {
                                    assertTrue(context, state.previousItem in 0 until itemCount)
                                    assertNotEquals(context, state.item, state.previousItem)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a single photo shows everywhere and never transitions`() {
        for (mode in CollageChangeMode.entries) {
            val timeline = timelineOf(collage(1, mode = mode))
            for (time in timeline.sampleTimes(randomSamples = 100)) {
                timeline.states(time).forEach { state ->
                    assertEquals(0, state.item)
                    assertEquals(-1, state.previousItem)
                    assertEquals(1f, state.progress, 0f)
                    assertFalse(state.isTransitioning)
                }
            }
        }
    }

    @Test
    fun `a zero-length transition cuts straight to the next photo`() {
        for (transitionMillis in listOf(0, -500)) {
            for (mode in CollageChangeMode.entries) {
                for (layout in layoutsBySlotCount) {
                    val slots = layout.slotCount
                    val layer = collage(slots + 2, layout, mode, seed = 2, holdSeconds = 2f, transitionMillis = transitionMillis)
                    val timeline = timelineOf(layer)
                    assertEquals(0L, timeline.transitionMillis)
                    // Turn-taking may stretch the cycle so changes are a quiet second apart; it never shrinks it.
                    if (mode == CollageChangeMode.ALL_TOGETHER || mode == CollageChangeMode.WAVE) {
                        assertEquals(timeline.holdMillis, timeline.periodMillis)
                    } else {
                        assertEquals(
                            maxOf(timeline.holdMillis, CollageTimeline.MIN_QUIET_BETWEEN_CHANGES_MILLIS * slots),
                            timeline.periodMillis,
                        )
                    }
                    for (time in timeline.sampleTimes(randomSamples = 100)) {
                        timeline.states(time).forEach { state ->
                            val context = "${describe(layer, slots)} at t=$time: $state"
                            assertFalse(context, state.isTransitioning)
                            assertEquals(context, -1, state.previousItem)
                            assertEquals(context, 1f, state.progress, 0f)
                        }
                        assertNull(repeatedItem(slots + 2, timeline.states(time)))
                    }
                    // The photo changes at the instant the hold runs out.
                    for (slot in 0 until slots) {
                        val changeAt = timeline.slotState(slot, NOW).nextChangeAt
                        assertNotEquals(timeline.slotState(slot, changeAt - 1).item, timeline.slotState(slot, changeAt).item)
                    }
                }
            }
        }
    }

    @Test
    fun `a hold below the minimum is lengthened rather than flickering`() {
        listOf(0f, -3f, 0.01f).forEach { hold ->
            // All together, so turn-taking's spacing does not stretch the cycle and hide the minimum.
            val timeline = timelineOf(
                collage(6, holdSeconds = hold, transitionMillis = 100, mode = CollageChangeMode.ALL_TOGETHER),
            )
            assertEquals(CollageTimeline.MIN_HOLD_MILLIS, timeline.holdMillis)
            assertEquals(CollageTimeline.MIN_HOLD_MILLIS + 100, timeline.periodMillis)
        }
        assertEquals(7_500L, timelineOf(collage(6, holdSeconds = 7.5f)).holdMillis)
    }

    @Test
    fun `slots outside the layout are empty`() {
        val timeline = timelineOf(collage(12))
        listOf(-1, timeline.slotCount, timeline.slotCount + 5).forEach { slot ->
            val state = timeline.slotState(slot, NOW)
            assertEquals(-1, state.item)
            assertEquals(-1, state.previousItem)
            assertEquals(1f, state.progress, 0f)
            assertFalse(state.isTransitioning)
        }
        val empty = CollageTimeline(collage(12), slotCount = 0)
        assertEquals(-1, empty.slotState(0, NOW).item)
        assertTrue(empty.itemsNeeded(NOW).isEmpty())
    }

    @Test
    fun `wave without slot centres still ranks every slot`() {
        // A host that can't work out centres passes none; the wave falls back to slot order.
        val layout = CollageLayouts.get(CollageLayouts.DEFAULT_ID)
        val timeline = CollageTimeline(collage(layout.slotCount + 2, layout, CollageChangeMode.WAVE), layout.slotCount)
        val events = timeline.states(NOW).map { it.event }.sorted()
        assertEquals((events.first() until events.first() + layout.slotCount).toList(), events)
    }

    private companion object {
        /** Wall-clock millis around the time these tests were written (2026). */
        const val NOW = 1_793_000_000_000L

        /** ±63 years either side of 1970. */
        const val FAR = 2_000_000_000_000.0

        const val RANDOM_SAMPLES = 600
    }
}
