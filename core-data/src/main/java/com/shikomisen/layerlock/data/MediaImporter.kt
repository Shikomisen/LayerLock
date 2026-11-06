package com.shikomisen.layerlock.data

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import com.shikomisen.layerlock.scene.CollageMediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Copies picked media into app storage.
 *
 * This exists because of a mismatch that would otherwise surface as "my wallpaper went blank after I
 * rebooted". The Android Photo Picker is the right way to get at photos — it needs no `READ_MEDIA_*`
 * permission, which is both better for the user and a much easier Play review (§5) — but the URIs it
 * returns carry a *temporary* grant. Unlike `ACTION_OPEN_DOCUMENT`, they cannot be persisted with
 * `takePersistableUriPermission`. A live wallpaper and a lock screen both have to render long after
 * the picking Activity is gone, so the bytes are copied once, at pick time, and the scene refers to
 * the app's own copy from then on.
 *
 * The trade-off is disk: a scene "owns" its media. [deleteUnreferenced] is what keeps that from
 * growing without bound.
 */
class MediaImporter(private val context: Context) {

    private val mediaDirectory: File get() = File(context.filesDir, MEDIA_DIRECTORY)

    /**
     * Copies [source] into app storage and returns the copy's `file://` uri.
     *
     * Either the caller gets the uri or no file is left behind — never a copy nobody knows about. That
     * takes care, because the copy itself cannot be interrupted: `copyTo` is blocking I/O and ignores
     * cancellation, so a cancel that lands mid-copy only shows once the copy has finished. Left alone,
     * `withContext` would then throw the finished copy's uri away (it never returns a result to a
     * cancelled caller), and a "New collage" cancel, which deletes the copies it knows about, would
     * never hear of this one. So the cancel is checked for after the copy and the file deleted before it
     * is rethrown, and a copy that fails half way is deleted rather than left as a truncated file.
     */
    suspend fun import(source: Uri): Result<String> {
        // Set as soon as there is a file to clean up, for the one case the inner block cannot see.
        var destination: File? = null
        return try {
            withContext(Dispatchers.IO) {
                try {
                    val file = File(mediaDirectory.apply { mkdirs() }, "${UUID.randomUUID()}${extensionOf(source)}")
                    destination = file
                    context.contentResolver.openInputStream(source)?.use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("Could not read the selected media")
                    ensureActive()
                    Result.success(Uri.fromFile(file).toString())
                } catch (cancelled: CancellationException) {
                    destination?.delete()
                    throw cancelled
                } catch (failed: Throwable) {
                    destination?.delete()
                    Result.failure(failed)
                }
            }
        } catch (cancelled: CancellationException) {
            // The block finished, but the cancel arrived between its ensureActive and withContext
            // handing the result back, so the result was dropped. withContext only returns once the
            // block is done, so the file is in its final state here.
            destination?.let { file -> withContext(NonCancellable + Dispatchers.IO) { file.delete() } }
            throw cancelled
        }
    }

    /**
     * Deletes one copy this importer made, for a caller that has a copy no scene refers to: an import
     * that was cancelled, or a collage that could not be saved or added after its photos were copied.
     *
     * Refuses anything [isManaged] does not vouch for, so a uri that came from somewhere else — a
     * photo-picker uri, a scene from an older build, a crafted import — can never delete a file the app
     * does not own. Returns whether a file was deleted.
     */
    suspend fun delete(uri: String): Boolean = withContext(Dispatchers.IO) {
        if (!isManaged(uri)) return@withContext false
        val file = Uri.parse(uri).path?.let { File(it) } ?: return@withContext false
        runCatching { file.isFile && file.delete() }.getOrDefault(false)
    }

    /**
     * Photo or video, from the provider's mime type, falling back to the uri's file extension when the
     * provider will not say (some return no type at all, and a video must not be taken for a photo).
     *
     * Asked of the picked uri, not the copy: a `file://` copy has no provider to ask, and the grant to
     * ask the provider ends soon after picking. A provider call, so call it off the main thread.
     */
    fun collageKindOf(picked: Uri): CollageMediaKind =
        if (mimeTypeOf(picked)?.startsWith("video/") == true) CollageMediaKind.VIDEO else CollageMediaKind.IMAGE

    private fun mimeTypeOf(uri: Uri): String? =
        runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?: MimeTypeMap.getFileExtensionFromUrl(uri.toString())
                ?.takeIf { it.isNotEmpty() }
                ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase()) }

    private fun extensionOf(uri: Uri): String {
        val mimeType = context.contentResolver.getType(uri)
        val fromMime = mimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        return when {
            fromMime != null -> ".$fromMime"
            mimeType?.startsWith("video/") == true -> ".mp4"
            else -> ".png"
        }
    }

    /**
     * True for URIs this importer owns, so callers know what is safe to delete: a `file://` uri for a
     * file directly inside the media directory.
     *
     * Checked on the normalised path, not on the text: a uri merely *containing* `/media/` — say
     * `.../files/media/../datastore/scene-library.json` — would otherwise pass, and [delete] would
     * remove whatever it pointed at.
     */
    fun isManaged(uri: String): Boolean {
        if (!uri.startsWith("file://")) return false
        val path = runCatching { Uri.parse(uri).path }.getOrNull() ?: return false
        return File(path).normalize().parentFile == mediaDirectory.normalize()
    }

    /**
     * Deletes imported media no scene refers to any more.
     *
     * Called after a scene is deleted or its background replaced. Anything still referenced by any
     * scene in [referencedUris] is kept, so two scenes sharing a photo behave correctly.
     */
    suspend fun deleteUnreferenced(referencedUris: Set<String>) = withContext(Dispatchers.IO) {
        val directory = File(context.filesDir, MEDIA_DIRECTORY)
        if (!directory.isDirectory) return@withContext

        val referenced = referencedUris.mapNotNull { runCatching { Uri.parse(it).path }.getOrNull() }
            .toSet()

        directory.listFiles()?.forEach { file ->
            if (file.absolutePath !in referenced) {
                runCatching { file.delete() }
            }
        }
    }

    private companion object {
        const val MEDIA_DIRECTORY = "media"
    }
}
