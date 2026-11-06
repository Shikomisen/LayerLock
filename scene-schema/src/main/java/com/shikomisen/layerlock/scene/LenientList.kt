package com.shikomisen.layerlock.scene

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder

/**
 * A list serializer that decodes each element on its own and leaves out the ones it cannot read,
 * instead of failing the whole list.
 *
 * kotlinx is strict about polymorphic subtypes: a layer type this build has never heard of — a
 * `"type": "something_new"` written by a newer build — throws, and `ignoreUnknownKeys` does not help,
 * because it is a new *value* of the discriminator, not a new key. The throw then takes everything
 * around it down with it: the scene, and through it the scene library on disk, which DataStore treats
 * as corrupt and replaces with an empty one. Every scene the user had, lost to one layer. Reading
 * element by element bounds the damage to the element: the scene opens minus that layer, the library
 * minus that scene. The same goes for an element that is merely malformed.
 *
 * What is left out is gone from this build's copy, and from the file the next time this build writes
 * it. Keeping unknown elements as opaque JSON would avoid that, but then every renderer, the editor and
 * the validator would have to handle a layer they cannot draw. The library store keeps a copy of a file
 * it had to leave anything out of instead (see `DataStores.kt` in `core-data`).
 *
 * Encoding is exactly the plain list, so nothing about the file format changes and a build without this
 * serializer reads what one with it wrote. Element-by-element decoding needs a JSON tree, so any other
 * format gets the strict list.
 *
 * Public, and abstract over the element, because `core-data` uses it for the library's scene list.
 */
abstract class LenientListSerializer<T>(private val element: KSerializer<T>) : KSerializer<List<T>> {
    private val strict = ListSerializer(element)

    override val descriptor: SerialDescriptor = strict.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) = strict.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<T> {
        val json = decoder as? JsonDecoder ?: return strict.deserialize(decoder)
        // A tree, not the stream: the stream cannot skip an element it has started to read, and a tree
        // finds a polymorphic `type` wherever it sits in the object, not only as the first key.
        val tree = json.decodeJsonElement()
        // Something that is not a list at all is a malformed owner, not a bad element; let it fail,
        // and the lenient list one level up (scenes in the library) skips the owner instead.
        if (tree !is JsonArray) throw SerializationException("Expected a JSON array, found ${tree::class.simpleName}")
        // Decoded with the decoder's own Json, so ignoreUnknownKeys, leniency and the class
        // discriminator are whatever the caller configured: SceneJson for files, the library store's for disk.
        return tree.mapNotNull { item -> runCatching { json.json.decodeFromJsonElement(element, item) }.getOrNull() }
    }
}

/** [Scene.layers]: one unreadable layer costs that layer, not the scene. */
internal object LenientLayerListSerializer : LenientListSerializer<Layer>(Layer.serializer())
