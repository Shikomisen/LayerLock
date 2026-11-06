package com.shikomisen.layerlock.scene

import kotlinx.serialization.KSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CollageSchemaTest {

    private val photos = listOf(
        CollageItem(uri = "content://media/external/images/media/101"),
        CollageItem(
            uri = "content://media/external/video/media/202",
            kind = CollageMediaKind.VIDEO,
            focusX = 0.25f,
            focusY = 0.75f,
        ),
        CollageItem(uri = "file:///data/user/0/com.shikomisen.layerlock/files/media/303.jpg", focusY = 0.1f),
    )

    private fun collage(
        id: String = "collage",
        items: List<CollageItem> = photos,
    ) = CollageLayer(id = id, z = 15, transform = Transform(x = 540f, y = 1200f), items = items)

    /** A collage with every field off its default, so a round trip that drops anything shows. */
    private fun everythingSet() = CollageLayer(
        id = "collage",
        z = 25,
        transform = Transform(x = 500f, y = 1300f, scale = 0.9f, rotation = 12f, stretchX = 1.2f, stretchY = 0.8f),
        gridSnapped = true,
        opacity = 0.7f,
        visible = false,
        width = 1000f,
        height = 2000f,
        layout = "tetris",
        items = photos,
        gap = 20f,
        cornerRadius = 40f,
        gapColor = "#FF112233",
        holdSeconds = 7.5f,
        transitionMillis = 1200,
        transitions = CollageTransition.entries.toList(),
        changeMode = CollageChangeMode.ALL_TOGETHER,
        order = CollageOrder.IN_ORDER,
        seed = 42,
        kenBurns = true,
        dim = 0.3f,
        playVideos = false,
    )

    private fun sceneWith(vararg layers: Layer) =
        Scene(sceneId = "scene-collage", name = "Collage scene", layers = layers.toList())

    // ---- Layouts ------------------------------------------------------------------------------------

    @Test
    fun `every built-in layout has slots and a unique id`() {
        assertTrue(CollageLayouts.all.isNotEmpty())
        CollageLayouts.all.forEach { layout ->
            assertTrue("${layout.id} has no slots", layout.slotCount >= 1)
            assertEquals(layout.slots.size, layout.slotCount)
            assertTrue("${layout.id} has no name", layout.name.isNotBlank())
            assertTrue("${layout.id} has an empty grid", layout.columns >= 1 && layout.rows >= 1)
            layout.slots.forEachIndexed { index, cells ->
                assertTrue("${layout.id} slot $index has no cells", cells.isNotEmpty())
            }
        }
        val ids = CollageLayouts.all.map { it.id }
        assertEquals("Duplicate layout ids: ${ids.groupBy { it }.filterValues { it.size > 1 }.keys}", ids.size, ids.toSet().size)
    }

    @Test
    fun `every slot is one 4-connected piece`() {
        CollageLayouts.all.forEach { layout ->
            layout.slots.forEachIndexed { index, cells ->
                val members = cells.toSet()
                val reached = mutableSetOf(cells.first())
                val frontier = ArrayDeque(listOf(cells.first()))
                while (frontier.isNotEmpty()) {
                    val (column, row) = frontier.removeFirst()
                    listOf(
                        CollageLayout.Cell(column + 1, row),
                        CollageLayout.Cell(column - 1, row),
                        CollageLayout.Cell(column, row + 1),
                        CollageLayout.Cell(column, row - 1),
                    ).filter { it in members && reached.add(it) }.forEach(frontier::addLast)
                }
                assertEquals(
                    "${layout.id} slot $index is in pieces: reached $reached of $members",
                    members,
                    reached,
                )
            }
        }
    }

    @Test
    fun `no cell is in two slots and every cell is inside the grid`() {
        CollageLayouts.all.forEach { layout ->
            val owner = HashMap<CollageLayout.Cell, Int>()
            layout.slots.forEachIndexed { index, cells ->
                assertEquals("${layout.id} slot $index lists a cell twice", cells.size, cells.toSet().size)
                cells.forEach { cell ->
                    assertTrue(
                        "${layout.id} slot $index has $cell outside its ${layout.columns}x${layout.rows} grid",
                        cell.column in 0 until layout.columns && cell.row in 0 until layout.rows,
                    )
                    val previous = owner.put(cell, index)
                    assertNull("${layout.id}: $cell is in slots $previous and $index", previous)
                }
            }
            assertTrue(owner.size <= layout.columns * layout.rows)
        }
    }

    @Test
    fun `slots are listed in reading order of their first cell`() {
        CollageLayouts.all.forEach { layout ->
            val firstCells = layout.slots.map { cells -> cells.minWith(compareBy({ it.row }, { it.column })) }
            assertEquals(
                "${layout.id} slots out of reading order",
                firstCells.sortedWith(compareBy({ it.row }, { it.column })),
                firstCells,
            )
        }
    }

    @Test
    fun `parse rejects ragged rows and leaves dots empty`() {
        try {
            CollageLayout.parse("ragged", "Ragged", "AAB", "AC")
            fail("Ragged rows should not parse")
        } catch (expected: IllegalArgumentException) {
            // Expected.
        }

        val layout = CollageLayout.parse("window", "Window", "AAB", "A.B", "CCC")
        assertEquals(3, layout.columns)
        assertEquals(3, layout.rows)
        assertEquals(3, layout.slotCount)
        assertEquals(
            listOf(CollageLayout.Cell(0, 0), CollageLayout.Cell(1, 0), CollageLayout.Cell(0, 1)),
            layout.slots[0],
        )
        assertTrue(layout.slots.none { CollageLayout.Cell(1, 1) in it })
    }

    @Test
    fun `unknown layout ids fall back to the first layout`() {
        assertSame(CollageLayouts.all.first(), CollageLayouts.get("unknown"))
        assertSame(CollageLayouts.all.first(), CollageLayouts.get(""))

        val default = CollageLayouts.all.singleOrNull { it.id == CollageLayouts.DEFAULT_ID }
        assertTrue("DEFAULT_ID ${CollageLayouts.DEFAULT_ID} is not a built-in layout", default != null)
        assertSame(default, CollageLayouts.get(CollageLayouts.DEFAULT_ID))
        assertEquals(CollageLayouts.DEFAULT_ID, CollageLayer(id = "c", transform = Transform(0f, 0f)).layout)

        CollageLayouts.all.forEach { assertSame(it, CollageLayouts.get(it.id)) }
    }

    // ---- JSON ---------------------------------------------------------------------------------------

    @Test
    fun `a collage with every transition round trips through JSON`() {
        val original = ScenePresets.stacked("scene-1").let { it.copy(layers = it.layers + everythingSet()) }
        val restored = SceneJson.decode(SceneJson.encode(original))

        assertEquals(original, restored)
        val collage = restored.layers.filterIsInstance<CollageLayer>().single()
        assertEquals(CollageTransition.entries.toList(), collage.transitions)
        assertEquals(photos, collage.items)
    }

    @Test
    fun `every collage setting round trips on its own`() {
        // One layer per non-default value, so a field the serialiser silently skips can't hide behind
        // another field that happens to round trip.
        val base = collage()
        val variants = listOf(
            base.copy(changeMode = CollageChangeMode.WAVE),
            base.copy(changeMode = CollageChangeMode.RANDOM),
            base.copy(order = CollageOrder.IN_ORDER),
            base.copy(transitions = emptyList()),
            base.copy(items = emptyList()),
            base.copy(layout = "a-layout-from-a-newer-build"),
        ) + CollageTransition.entries.map { base.copy(transitions = listOf(it)) }

        variants.forEach { layer ->
            val scene = sceneWith(layer)
            assertEquals(scene, SceneJson.decode(SceneJson.encode(scene)))
        }
    }

    @Test
    fun `collage JSON uses the collage discriminator and snake case enum names`() {
        val json = SceneJson.encode(sceneWith(everythingSet())).replace(" ", "")

        assertTrue("\"type\":\"collage\"" in json)
        assertTrue("\"changeMode\":\"all_together\"" in json)
        assertTrue("\"order\":\"in_order\"" in json)
        assertTrue("\"kind\":\"video\"" in json)
        assertTrue("\"kind\":\"image\"" in json)
        CollageTransition.entries.forEach { transition ->
            assertTrue("${transition.name} missing from the JSON", "\"${transition.name.lowercase()}\"" in json)
        }
        // No Kotlin constant names leak into the file format.
        (CollageTransition.entries + CollageChangeMode.entries + CollageOrder.entries + CollageMediaKind.entries)
            .filter { it.name != it.name.lowercase() }
            .forEach { assertFalse("${it.name} written as its Kotlin name", "\"${it.name}\"" in json) }
    }

    @Test
    fun `every collage enum is named in snake case on disk`() {
        fun <E : Enum<E>> check(serializer: KSerializer<E>, values: List<E>) {
            val descriptor = serializer.descriptor
            assertEquals(values.size, descriptor.elementsCount)
            values.forEachIndexed { index, value ->
                val serialName = descriptor.getElementName(index)
                assertEquals("${value.name}'s serial name", value.name.lowercase(), serialName)
                assertTrue(serialName.matches(Regex("[a-z]+(_[a-z]+)*")))
            }
            val names = (0 until descriptor.elementsCount).map(descriptor::getElementName)
            assertEquals("Two values share a serial name", names.size, names.toSet().size)
        }
        check(CollageTransition.serializer(), CollageTransition.entries)
        check(CollageChangeMode.serializer(), CollageChangeMode.entries)
        check(CollageOrder.serializer(), CollageOrder.entries)
        check(CollageMediaKind.serializer(), CollageMediaKind.entries)
    }

    @Test
    fun `values from a newer build are skipped or defaulted instead of failing the scene`() {
        val json = """
            {
              "sceneId": "s",
              "name": "From the future",
              "layers": [
                {
                  "id": "c",
                  "type": "collage",
                  "transform": { "x": 540, "y": 1200 },
                  "transitions": [ "crossfade", "warp_drive", "cube_up" ],
                  "changeMode": "spiral",
                  "order": "zigzag",
                  "items": [ { "uri": "file:///a.jpg", "kind": "hologram" }, { "uri": "file:///b.mp4", "kind": "video" } ]
                }
              ]
            }
        """.trimIndent()
        val collage = SceneJson.decode(json).layers.single() as CollageLayer

        assertEquals(listOf(CollageTransition.CROSSFADE, CollageTransition.CUBE_UP), collage.transitions)
        assertEquals(CollageChangeMode.ONE_BY_ONE, collage.changeMode)
        assertEquals(CollageOrder.SHUFFLE, collage.order)
        assertEquals(listOf(CollageMediaKind.IMAGE, CollageMediaKind.VIDEO), collage.items.map { it.kind })
        // And what this build writes is still the plain format.
        val restored = SceneJson.decode(SceneJson.encode(SceneJson.decode(json)))
        assertEquals(collage, restored.layers.single())
    }

    @Test
    fun `a minimal collage reads with every default`() {
        val json = """
            {
              "sceneId": "s",
              "name": "Minimal",
              "layers": [
                { "id": "c", "type": "collage", "transform": { "x": 540, "y": 1200 } },
                {
                  "id": "d",
                  "type": "collage",
                  "transform": { "x": 1, "y": 2 },
                  "items": [ { "uri": "content://media/external/images/media/9" } ]
                }
              ]
            }
        """.trimIndent()
        val layers = SceneJson.decode(json).layers.filterIsInstance<CollageLayer>()
        val minimal = layers.single { it.id == "c" }

        assertEquals(CollageLayer(id = "c", transform = Transform(x = 540f, y = 1200f)), minimal)
        // Spelled out too, so a changed default is a deliberate edit here rather than a silent one.
        assertEquals(0, minimal.z)
        assertEquals(1080f, minimal.width, 0f)
        assertEquals(2400f, minimal.height, 0f)
        assertEquals(CollageLayouts.DEFAULT_ID, minimal.layout)
        assertTrue(minimal.items.isEmpty())
        assertEquals(12f, minimal.gap, 0f)
        assertEquals(28f, minimal.cornerRadius, 0f)
        assertEquals("#00000000", minimal.gapColor)
        assertEquals(5f, minimal.holdSeconds, 0f)
        assertEquals(900, minimal.transitionMillis)
        assertEquals(CollageTransition.DEFAULT_SET, minimal.transitions)
        assertEquals(CollageChangeMode.ONE_BY_ONE, minimal.changeMode)
        assertEquals(CollageOrder.SHUFFLE, minimal.order)
        assertEquals(1, minimal.seed)
        assertFalse(minimal.kenBurns)
        assertEquals(0f, minimal.dim, 0f)
        assertTrue(minimal.playVideos)
        assertEquals(1f, minimal.opacity, 0f)
        assertTrue(minimal.visible)
        assertFalse(minimal.gridSnapped)

        val item = layers.single { it.id == "d" }.items.single()
        assertEquals(CollageItem(uri = "content://media/external/images/media/9"), item)
        assertEquals(CollageMediaKind.IMAGE, item.kind)
        assertEquals(0.5f, item.focusX, 0f)
        assertEquals(0.5f, item.focusY, 0f)
    }

    @Test
    fun `the default transition set is non-empty and has no repeats`() {
        assertTrue(CollageTransition.DEFAULT_SET.isNotEmpty())
        assertEquals(CollageTransition.DEFAULT_SET.size, CollageTransition.DEFAULT_SET.toSet().size)
        assertTrue(CollageTransition.CROSSFADE in CollageTransition.DEFAULT_SET)
    }

    // ---- Validator ----------------------------------------------------------------------------------

    @Test
    fun `a well formed collage validates cleanly`() {
        assertEquals(emptyList<SceneValidator.Issue>(), SceneValidator.validate(sceneWith(collage())))
        assertEquals(emptyList<SceneValidator.Issue>(), SceneValidator.validate(sceneWith(everythingSet())))
        assertTrue(SceneValidator.isValid(sceneWith(collage(items = emptyList()))))
    }

    @Test
    fun `the validator flags a blank item uri`() {
        listOf("", "   ").forEach { blank ->
            val issues = SceneValidator.validate(sceneWith(collage(items = photos + CollageItem(uri = blank))))
            assertTrue("No issue for item uri '$blank': $issues", issues.any { it.field == "layers[collage].items" })
        }
    }

    @Test
    fun `the validator flags a non-positive hold`() {
        listOf(0f, -1f, -0.001f).forEach { hold ->
            val issues = SceneValidator.validate(sceneWith(collage().copy(holdSeconds = hold)))
            assertTrue("No issue for hold $hold: $issues", issues.any { it.field == "layers[collage].holdSeconds" })
        }
        assertTrue(SceneValidator.isValid(sceneWith(collage().copy(holdSeconds = 0.5f))))
    }

    @Test
    fun `the validator flags a negative transition and an empty box`() {
        val negative = SceneValidator.validate(sceneWith(collage().copy(transitionMillis = -1)))
        assertTrue(negative.any { it.field == "layers[collage].transitionMillis" })
        assertTrue(SceneValidator.isValid(sceneWith(collage().copy(transitionMillis = 0))))

        val flat = SceneValidator.validate(sceneWith(collage().copy(width = 0f, height = -10f)))
        assertTrue(flat.any { it.field == "layers[collage].size" })
    }

    @Test
    fun `sanitise clamps collage numbers into range`() {
        fun sanitised(layer: CollageLayer): CollageLayer =
            SceneValidator.sanitise(sceneWith(layer)).layers.single() as CollageLayer

        val high = sanitised(
            collage().copy(
                gap = 500f,
                cornerRadius = 1_000f,
                holdSeconds = 100_000f,
                transitionMillis = 60_000,
                dim = 3f,
                items = listOf(CollageItem(uri = "content://a", focusX = 2f, focusY = 9f)),
                width = 0f,
                height = -20f,
            ),
        )
        assertEquals(SceneOps.MAX_COLLAGE_GAP, high.gap, 0f)
        assertEquals(SceneOps.MAX_COLLAGE_CORNER, high.cornerRadius, 0f)
        assertEquals(SceneOps.MAX_COLLAGE_HOLD_SECONDS, high.holdSeconds, 0f)
        assertEquals(SceneOps.MAX_COLLAGE_TRANSITION_MILLIS, high.transitionMillis)
        assertEquals(1f, high.dim, 0f)
        assertEquals(1f, high.items.single().focusX, 0f)
        assertEquals(1f, high.items.single().focusY, 0f)
        assertTrue(high.width > 0f && high.height > 0f)

        val low = sanitised(
            collage().copy(
                gap = -5f,
                cornerRadius = -1f,
                holdSeconds = 0f,
                transitionMillis = -300,
                dim = -0.5f,
                items = listOf(CollageItem(uri = "content://a", focusX = -1f, focusY = -0.2f)),
            ),
        )
        assertEquals(0f, low.gap, 0f)
        assertEquals(0f, low.cornerRadius, 0f)
        assertEquals(SceneOps.MIN_COLLAGE_HOLD_SECONDS, low.holdSeconds, 0f)
        assertEquals(0, low.transitionMillis)
        assertEquals(0f, low.dim, 0f)
        assertEquals(0f, low.items.single().focusX, 0f)
        assertEquals(0f, low.items.single().focusY, 0f)

        assertTrue(SceneValidator.isValid(sceneWith(high)))
        assertTrue(SceneValidator.isValid(sceneWith(low)))

        // Values already in range are left exactly as they were.
        val fine = everythingSet().copy(visible = true)
        assertEquals(fine, sanitised(fine))
    }

    @Test
    fun `sanitise drops blank items and keeps the rest in order`() {
        val withBlanks = collage(
            items = listOf(
                CollageItem(uri = ""),
                photos[0],
                CollageItem(uri = "   ", kind = CollageMediaKind.VIDEO),
                photos[1],
                CollageItem(uri = "\t"),
                photos[2],
            ),
        )
        val scene = SceneValidator.sanitise(sceneWith(withBlanks))
        val fixed = scene.layers.single() as CollageLayer

        assertEquals(photos, fixed.items)
        assertTrue(SceneValidator.isValid(scene))
    }

    @Test
    fun `sanitise de-duplicates collage ids without losing the collage`() {
        val first = collage()
        val second = collage().copy(seed = 9, items = photos.take(1))
        val fixed = SceneValidator.sanitise(sceneWith(first, second))

        assertEquals(listOf("collage", "collage-copy"), fixed.layers.map { it.id })
        val copy = fixed.layers[1] as CollageLayer
        assertEquals(second.copy(id = "collage-copy"), copy)
    }

    // ---- Media references and layer helpers ---------------------------------------------------------

    @Test
    fun `every collage item counts as referenced media`() {
        val collage = collage()
        assertEquals(photos.map { it.uri }, collage.mediaUris)
        assertNull("A collage has no single source", collage.sourceUriOrNull)

        val scene = sceneWith(
            collage,
            ImageLayer(id = "image", transform = Transform(0f, 0f), sourceUri = "content://image"),
            CutoutLayer(id = "cutout", transform = Transform(0f, 0f), sourceUri = "content://src", cutoutUri = "file://cut"),
            CollageLayer(
                id = "second",
                transform = Transform(0f, 0f),
                items = listOf(CollageItem(uri = "content://only-in-second"), photos[0]),
            ),
        ).copy(background = Background(type = BackgroundType.IMAGE, sourceUri = "content://background"))

        val expected = photos.map { it.uri }.toSet() +
            setOf("content://image", "content://src", "file://cut", "content://only-in-second", "content://background")
        assertEquals(expected, scene.mediaUris)
        photos.forEach { assertTrue("${it.uri} looks unreferenced", it.uri in scene.mediaUris) }

        assertTrue(collage(items = emptyList()).mediaUris.isEmpty())
    }

    @Test
    fun `layer copy helpers work on a collage`() {
        val original = everythingSet()
        val moved = Transform(x = 10f, y = 20f, scale = 2f, rotation = 90f, stretchX = 1.5f, stretchY = 0.5f)

        assertEquals(original.copy(z = 99), original.withZ(99))
        assertEquals(original.copy(transform = moved), original.withTransform(moved))
        assertEquals(original.copy(opacity = 0.25f), original.withOpacity(0.25f))
        assertEquals(original.copy(opacity = 1f), original.withOpacity(7f))
        assertEquals(original.copy(opacity = 0f), original.withOpacity(-1f))
        assertEquals(original.copy(visible = true), original.withVisible(true))
        assertEquals(original.copy(gridSnapped = false), original.withGridSnapped(false))
        assertEquals(original.copy(id = "renamed"), original.withId("renamed"))
        assertSame(original, original.withTextStyle(TextStyleSpec(fontSize = 10f)))
        assertNull(original.textStyle)

        assertEquals("Collage", original.displayName)
        assertTrue(original.isBoxed)
        assertFalse(original.isPanel)
        assertFalse(original.isLockScreenOnly)
        assertTrue(sceneWith(collage()).isAnimated)
    }

    @Test
    fun `scene ops treat a collage like any other layer`() {
        val base = ScenePresets.midnight("scene-1")
        val added = SceneOps.addLayer(base, collage())
        val top = added.drawOrder.last()
        assertTrue(top is CollageLayer)
        assertEquals(collage().copy(z = top.z), top)
        assertTrue(top.z > base.layers.maxOf { it.z })

        val moved = SceneOps.transformLayer(added, layerId = "collage", dx = 10f, dy = -20f, scaleBy = 2f, rotateBy = 30f)
        val movedCollage = SceneOps.findLayer(moved, "collage") as CollageLayer
        assertEquals(550f, movedCollage.transform.x, 0.001f)
        assertEquals(1180f, movedCollage.transform.y, 0.001f)
        assertEquals(2f, movedCollage.transform.scale, 0.001f)
        assertEquals(30f, movedCollage.transform.rotation, 0.001f)
        assertEquals(photos, movedCollage.items)

        val resized = SceneOps.resizeLayer(added, "collage", x = 500f, y = 1000f, stretchX = 1.5f, stretchY = 100f)
        val resizedCollage = SceneOps.findLayer(resized, "collage") as CollageLayer
        assertEquals(1.5f, resizedCollage.transform.stretchX, 0.001f)
        assertEquals(SceneOps.MAX_STRETCH, resizedCollage.transform.stretchY, 0.001f)
        assertEquals(collage().width, resizedCollage.width, 0f)

        val backed = SceneOps.sendToBack(added, "collage")
        assertEquals("collage", backed.drawOrder.first().id)
        assertTrue(backed.drawOrder.first() is CollageLayer)
        assertEquals("collage", SceneOps.bringToFront(backed, "collage").drawOrder.last().id)

        val replaced = SceneOps.replaceLayer(added, collage().copy(z = top.z, seed = 5))
        assertEquals(5, (SceneOps.findLayer(replaced, "collage") as CollageLayer).seed)
        assertNull(SceneOps.findLayer(SceneOps.removeLayer(added, "collage"), "collage"))
    }
}
