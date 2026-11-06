package com.shikomisen.layerlock.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * DataStore wiring for the two files the app persists.
 *
 * DataStore is used rather than raw file writes for one specific property: its writes are atomic and
 * serialised through a single actor, so a wallpaper engine reading the library while the editor
 * saves to it can never observe a half-written scene.
 */
internal val persistenceJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * Reads and writes the scene library, keeping a copy of any file it could only read in part.
 *
 * The scene and layer lists read leniently (see `LenientListSerializer`): a scene or layer this build
 * cannot decode — most likely one a newer build wrote — is left out so the rest still opens. But what
 * was left out is then missing from the next write, and gone. So when a read comes up short, the file
 * as it was is copied aside first, once per distinct content, where a later build or a support request
 * can still get it back.
 *
 * [file] is where the store keeps the library: the same function the store's `produceFile` uses, so
 * the copy always lands next to the real file.
 */
internal class SceneLibrarySerializer(private val file: () -> File) : Serializer<SceneLibrary> {
    override val defaultValue = SceneLibrary()

    override suspend fun readFrom(input: InputStream): SceneLibrary {
        val bytes = input.readBytes()
        val text = bytes.decodeToString()
        val library = try {
            persistenceJson.decodeFromString(SceneLibrary.serializer(), text)
        } catch (e: SerializationException) {
            throw CorruptionException("Scene library is not readable JSON", e)
        }
        if (leftSomethingOut(text, library)) {
            // Named by content, not time: every launch reads the file again until the next write, and
            // one copy of the same bytes is enough.
            keepCopy(file(), "skipped-${Integer.toHexString(text.hashCode())}", bytes)
        }
        return library
    }

    override suspend fun writeTo(t: SceneLibrary, output: OutputStream) {
        output.write(persistenceJson.encodeToString(SceneLibrary.serializer(), t).encodeToByteArray())
    }

    /**
     * Whether [library] has fewer scenes or layers than [text] lists. Counted on the raw JSON rather
     * than tracked by the serializers, which have nowhere to report to. Never throws: this is a check
     * on a read that already succeeded, and must not be the thing that fails it.
     */
    private fun leftSomethingOut(text: String, library: SceneLibrary): Boolean {
        val scenes = runCatching { (persistenceJson.parseToJsonElement(text) as? JsonObject)?.get("scenes") }
            .getOrNull() as? JsonArray ?: return false
        val layers = scenes.sumOf { scene -> ((scene as? JsonObject)?.get("layers") as? JsonArray)?.size ?: 0 }
        return library.scenes.size < scenes.size || library.scenes.sumOf { it.layers.size } < layers
    }
}

internal object AppSettingsSerializer : Serializer<AppSettings> {
    override val defaultValue = AppSettings()

    override suspend fun readFrom(input: InputStream): AppSettings = try {
        persistenceJson.decodeFromString(
            AppSettings.serializer(),
            input.readBytes().decodeToString(),
        )
    } catch (e: SerializationException) {
        throw CorruptionException("Settings are not readable JSON", e)
    }

    override suspend fun writeTo(t: AppSettings, output: OutputStream) {
        output.write(persistenceJson.encodeToString(AppSettings.serializer(), t).encodeToByteArray())
    }
}

/** Where the scene library lives: `files/datastore/scene-library.json`. */
private fun sceneLibraryFile(context: Context): File = context.dataStoreFile(SCENE_LIBRARY_FILE)

internal fun createSceneLibraryStore(context: Context): DataStore<SceneLibrary> =
    DataStoreFactory.create(
        serializer = SceneLibrarySerializer { sceneLibraryFile(context) },
        // A corrupt library should cost the user their scenes, not the ability to open the app — but
        // not for good. DataStore calls this before it writes the empty replacement, so the unreadable
        // file is still there to copy aside, as `scene-library.corrupt-<time>.json`.
        corruptionHandler = ReplaceFileCorruptionHandler {
            keepCopy(sceneLibraryFile(context), "corrupt-${System.currentTimeMillis()}")
            SceneLibrary()
        },
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        produceFile = { sceneLibraryFile(context) },
    )

internal fun createSettingsStore(context: Context): DataStore<AppSettings> =
    DataStoreFactory.create(
        serializer = AppSettingsSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { AppSettings() },
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        produceFile = { context.dataStoreFile("settings.json") },
    )

/**
 * Saves [content] (or, when null, the current contents of [file]) next to [file] as
 * `<name>.<label>.<extension>`, unless a copy by that name already exists.
 *
 * Best effort, and never throws. It runs on the way to a recovery — replacing a corrupt file, or
 * reading what can be read of one — and refusing to recover because the copy failed (a full disk is
 * a likely reason for both) would leave the app unable to open its library at all.
 *
 * Nothing deletes these copies. They are a few kilobytes of JSON each, made only when something has
 * already gone wrong, and deleting them would defeat their purpose.
 */
private fun keepCopy(file: File, label: String, content: ByteArray? = null) {
    val copy = File(file.parentFile, "${file.nameWithoutExtension}.$label.${file.extension}")
    runCatching {
        if (copy.exists()) return
        when {
            content != null -> copy.writeBytes(content)
            file.isFile -> file.copyTo(copy)
        }
    }.onFailure {
        // A half-written copy would pass for a good one, and block the next attempt by name.
        runCatching { copy.delete() }
    }
}

private const val SCENE_LIBRARY_FILE = "scene-library.json"
