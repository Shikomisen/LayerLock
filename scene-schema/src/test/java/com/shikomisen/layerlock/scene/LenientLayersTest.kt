package com.shikomisen.layerlock.scene

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A scene from a newer build — one with a layer type this build has never heard of — must open minus
 * that layer, not fail. A failed scene decode used to take the whole on-disk library with it.
 */
class LenientLayersTest {

    /** The library store's configuration (`persistenceJson` in `core-data`): compact and not lenient. */
    private val persistence = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val formats = listOf("SceneJson" to SceneJson.format, "persistence" to persistence)

    private fun Json.decodeScene(text: String): Scene = decodeFromString(Scene.serializer(), text)

    /** Layers of every type, each off its defaults somewhere, so a dropped field or layer shows. */
    private fun everyLayerType(): List<Layer> = listOf(
        ClockLayer(id = "clock", z = 10, transform = Transform(540f, 600f, scale = 1.2f), pattern = "h:mm"),
        DateLayer(id = "date", z = 11, transform = Transform(540f, 800f), opacity = 0.5f),
        TextLayer(id = "text", z = 12, transform = Transform(100f, 200f, rotation = 15f), text = "Hello"),
        ImageLayer(id = "image", z = 1, transform = Transform(1f, 2f), sourceUri = "file:///a.png", cornerRadius = 8f),
        VideoLayer(id = "video", z = 2, transform = Transform(3f, 4f), sourceUri = "file:///b.mp4", muted = false),
        GifLayer(id = "gif", z = 3, transform = Transform(5f, 6f), sourceUri = "file:///c.gif", visible = false),
        CutoutLayer(id = "cutout", z = 4, transform = Transform(7f, 8f), sourceUri = "file:///d.png", cutoutUri = "file:///e.png"),
        WidgetLayer(id = "widget", z = 5, transform = Transform(9f, 10f), widgetKind = WidgetKind.MUSIC, showIcon = false),
        NotificationListLayer(id = "notifications", z = 6, transform = Transform(11f, 12f), recentMinutes = 15),
        NowPlayingLayer(id = "now-playing", z = 7, transform = Transform(13f, 14f), showArt = false),
        CollageLayer(
            id = "collage",
            z = 0,
            transform = Transform(540f, 1200f, stretchX = 1.1f),
            items = listOf(CollageItem(uri = "file:///f.jpg"), CollageItem(uri = "file:///g.mp4", kind = CollageMediaKind.VIDEO)),
            transitions = listOf(CollageTransition.CUBE_UP),
        ),
    )

    private fun sceneWith(layers: List<Layer>) = Scene(
        sceneId = "scene-lenient",
        name = "Lenient",
        background = Background(type = BackgroundType.GRADIENT, color = "#FF000000"),
        layers = layers,
        gridSize = 24,
        updatedAt = 1234L,
    )

    @Test
    fun `an unknown layer type is skipped and the other layers survive`() {
        val json = """
            {
              "sceneId": "s",
              "name": "From the future",
              "layers": [
                { "id": "clock", "type": "clock", "z": 10, "transform": { "x": 540, "y": 600 } },
                { "id": "hologram", "type": "something_new", "z": 20, "transform": { "x": 1, "y": 2 }, "beam": 7 },
                { "id": "text", "type": "text", "z": 12, "transform": { "x": 3, "y": 4 }, "text": "Still here" }
              ]
            }
        """.trimIndent()

        formats.forEach { (name, format) ->
            val scene = format.decodeScene(json)
            assertEquals("$name: wrong survivors", listOf("clock", "text"), scene.layers.map { it.id })
            assertEquals(ClockLayer(id = "clock", z = 10, transform = Transform(540f, 600f)), scene.layers[0])
            assertEquals("Still here", (scene.layers[1] as TextLayer).text)
            assertEquals("From the future", scene.name)
        }
    }

    @Test
    fun `the same JSON fails a strict layer list, so the lenient one is what saves it`() {
        val layers = """[ { "id": "x", "type": "something_new", "transform": { "x": 1, "y": 2 } } ]"""
        try {
            SceneJson.format.decodeFromString(ListSerializer(Layer.serializer()), layers)
            fail("A strict list should not decode an unknown layer type")
        } catch (expected: SerializationException) {
            // Expected: this is the failure that used to wipe the library.
        }
    }

    @Test
    fun `layers decode wherever type sits in the object`() {
        val json = """
            {
              "sceneId": "s",
              "name": "Type last",
              "layers": [
                { "id": "image", "z": 3, "transform": { "x": 1, "y": 2 }, "sourceUri": "file:///a.png", "type": "image" },
                { "id": "future", "z": 4, "transform": { "x": 1, "y": 2 }, "type": "something_new" },
                { "z": 5, "transform": { "x": 9, "y": 8 }, "type": "clock", "pattern": "HH:mm:ss", "id": "clock" }
              ]
            }
        """.trimIndent()

        formats.forEach { (name, format) ->
            val scene = format.decodeScene(json)
            assertEquals(
                "$name: wrong layers",
                listOf(
                    ImageLayer(id = "image", z = 3, transform = Transform(1f, 2f), sourceUri = "file:///a.png"),
                    ClockLayer(id = "clock", z = 5, transform = Transform(9f, 8f), pattern = "HH:mm:ss"),
                ),
                scene.layers,
            )
        }
    }

    @Test
    fun `malformed layers are skipped rather than failing the scene`() {
        val json = """
            {
              "sceneId": "s",
              "name": "Damaged",
              "layers": [
                { "id": "no-transform", "type": "clock" },
                { "id": "no-source", "type": "image", "transform": { "x": 1, "y": 2 } },
                { "id": "bad-z", "type": "text", "z": { "deep": true }, "transform": { "x": 1, "y": 2 } },
                { "id": "bad-enum", "type": "widget", "widgetKind": "teleporter", "transform": { "x": 1, "y": 2 } },
                { "id": "no-type", "transform": { "x": 1, "y": 2 } },
                null,
                42,
                "clock",
                [],
                { "id": "fine", "type": "date", "transform": { "x": 5, "y": 6 } }
              ]
            }
        """.trimIndent()

        formats.forEach { (name, format) ->
            val scene = format.decodeScene(json)
            assertEquals("$name: wrong survivors", listOf("fine"), scene.layers.map { it.id })
            assertEquals(DateLayer(id = "fine", transform = Transform(5f, 6f)), scene.layers.single())
        }
    }

    @Test
    fun `a scene whose only layers are unknown opens empty`() {
        val json = """
            { "sceneId": "s", "name": "All new", "layers": [ { "id": "a", "type": "x" }, { "id": "b", "type": "y" } ] }
        """.trimIndent()
        formats.forEach { (_, format) -> assertTrue(format.decodeScene(json).layers.isEmpty()) }
    }

    @Test
    fun `layers that are not a list still fail the scene`() {
        // Not one bad element but a broken scene. Failing it here is what lets the library's own
        // lenient scene list skip just this scene.
        listOf(""""layers": {}""", """"layers": "clock"""", """"layers": 3""").forEach { layers ->
            val json = """{ "sceneId": "s", "name": "Broken", $layers }"""
            formats.forEach { (name, format) ->
                try {
                    format.decodeScene(json)
                    fail("$name decoded $layers")
                } catch (expected: SerializationException) {
                    // Expected.
                }
            }
            assertNull(SceneJson.decodeOrNull(json))
        }
    }

    @Test
    fun `missing layers still default to an empty list`() {
        formats.forEach { (_, format) ->
            assertEquals(Scene(sceneId = "s", name = "Bare"), format.decodeScene("""{ "sceneId": "s", "name": "Bare" }"""))
        }
    }

    @Test
    fun `every layer type round trips unchanged`() {
        val original = sceneWith(everyLayerType())
        formats.forEach { (name, format) ->
            val text = format.encodeToString(Scene.serializer(), original)
            assertEquals("$name round trip", original, format.decodeScene(text))
        }
        assertEquals(original, SceneJson.decode(SceneJson.encode(original)))
    }

    @Test
    fun `layers are written as the plain polymorphic list`() {
        val original = sceneWith(everyLayerType())
        formats.forEach { (name, format) ->
            val layers = format.parseToJsonElement(format.encodeToString(Scene.serializer(), original))
                .jsonObject.getValue("layers")
            assertTrue("$name: layers is not an array", layers is JsonArray)
            val types = layers.jsonArray.map { (it as JsonObject).getValue("type") }
            assertEquals(
                listOf("clock", "date", "text", "image", "video", "gif", "cutout", "widget", "notification_list", "now_playing", "collage")
                    .map { JsonPrimitive(it) },
                types,
            )
            // Byte for byte what the strict list writes, so builds without the lenient reader can read it.
            assertEquals(
                format.encodeToJsonElement(ListSerializer(Layer.serializer()), original.layers),
                layers,
            )
        }
    }

    @Test
    fun `a scene read with skips writes back only what survived, and reads back the same`() {
        val json = """
            {
              "sceneId": "s",
              "name": "Mixed",
              "layers": [
                { "id": "collage", "type": "collage", "transform": { "x": 540, "y": 1200 }, "items": [ { "uri": "file:///a.jpg" } ] },
                { "id": "future", "type": "something_new" },
                { "id": "clock", "type": "clock", "z": 10, "transform": { "x": 540, "y": 600 } }
              ]
            }
        """.trimIndent()

        formats.forEach { (name, format) ->
            val read = format.decodeScene(json)
            val written = format.encodeToString(Scene.serializer(), read)
            assertTrue("$name wrote the unknown layer back", "something_new" !in written)
            assertEquals("$name second read", read, format.decodeScene(written))
            assertEquals(listOf("collage", "clock"), read.layers.map { it.id })
        }
    }

    @Test
    fun `the lenient list skips a bad scene in a list of scenes`() {
        // The library's scene list (core-data's SceneListSerializer) is this same serializer over
        // Scene; this holder stands in for SceneLibrary, which lives in core-data.
        val json = """
            {
              "scenes": [
                { "sceneId": "a", "name": "Kept", "layers": [ { "id": "future", "type": "something_new" } ] },
                { "sceneId": "b", "name": "Unknown target", "target": "watch" },
                { "name": "No id" },
                { "sceneId": "c", "name": "Bad layers", "layers": {} },
                { "sceneId": "d", "name": "Also kept", "target": "home" }
              ]
            }
        """.trimIndent()

        formats.forEach { (name, format) ->
            val holder = format.decodeFromString(SceneHolder.serializer(), json)
            assertEquals("$name: wrong scenes", listOf("a", "d"), holder.scenes.map { it.sceneId })
            assertTrue(holder.scenes[0].layers.isEmpty())
            assertEquals(ScreenTarget.HOME, holder.scenes[1].target)

            val written = format.encodeToString(SceneHolder.serializer(), holder)
            assertEquals(holder, format.decodeFromString(SceneHolder.serializer(), written))
        }
    }
}

private object TestSceneListSerializer : LenientListSerializer<Scene>(Scene.serializer())

@Serializable
private data class SceneHolder(
    @Serializable(with = TestSceneListSerializer::class)
    val scenes: List<Scene> = emptyList(),
)
