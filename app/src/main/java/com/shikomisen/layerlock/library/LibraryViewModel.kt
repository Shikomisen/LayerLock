package com.shikomisen.layerlock.library

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shikomisen.layerlock.canvas.SceneAssets
import com.shikomisen.layerlock.data.LayerLockGraph
import com.shikomisen.layerlock.data.MediaImporter
import com.shikomisen.layerlock.data.SceneLibrary
import com.shikomisen.layerlock.data.pro.ProFeature
import com.shikomisen.layerlock.scene.CollageItem
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.Scene
import com.shikomisen.layerlock.scene.SceneJson
import com.shikomisen.layerlock.scene.SceneValidator
import com.shikomisen.layerlock.scene.ScreenTarget
import com.shikomisen.layerlock.widgets.SceneWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class LibraryViewModel(application: Application) : AndroidViewModel(application) {

    private val sceneRepository = LayerLockGraph.sceneRepository(application)
    private val entitlements = LayerLockGraph.entitlements(application)
    private val mediaImporter = MediaImporter(application)

    // Rows are thumbnails, so collage photos decode at a fraction of full size (see SceneAssets).
    val assets = SceneAssets(application, viewModelScope, collageDecodeScale = LIBRARY_COLLAGE_DECODE_SCALE)

    val library: StateFlow<SceneLibrary> = sceneRepository.library
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SceneLibrary())

    private val _isPro = MutableStateFlow(false)
    val isPro: StateFlow<Boolean> = _isPro.asStateFlow()

    private val _events = Channel<LibraryEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        viewModelScope.launch {
            entitlements.status.collect { _isPro.value = it.isPro }
        }
        viewModelScope.launch {
            // Keep home-screen widgets in step with the library rather than waiting for the
            // platform's own half-hourly update.
            sceneRepository.library.collect { runCatching { SceneWidget.refresh(application) } }
        }
    }

    fun createScene(onCreated: (String) -> Unit) {
        viewModelScope.launch {
            val scene = sceneRepository.create()
            onCreated(scene.sceneId)
        }
    }

    // -- New collage ---------------------------------------------------------------------------

    private val _collage = MutableStateFlow<CollageProgress?>(null)

    /** Where a "New collage" stands, or null when none is being made. */
    val collage: StateFlow<CollageProgress?> = _collage.asStateFlow()

    private var collageJob: Job? = null

    /** Whether "New collage" offers videos as well as photos. Video is Pro everywhere else, so here too. */
    val collageTakesVideo: Boolean get() = entitlements.isUnlocked(ProFeature.VIDEO_LAYERS)

    /**
     * Copies [picked] into app storage, saves a collage scene of them and opens it in the editor.
     *
     * The copy is the point: photo-picker grants end with this Activity, and the wallpaper and lock
     * screen have to keep drawing these photos long after (see [MediaImporter]). Picks that cannot be
     * read are left out rather than failing the whole collage. An empty [picked] — the picker was
     * cancelled — creates nothing.
     *
     * The editor opens through [LibraryEvent.OpenScene] rather than a callback like [createScene]'s:
     * a big batch can take long enough for the Activity to be recreated underneath, and a callback
     * would then navigate a screen that no longer exists.
     */
    fun createCollage(picked: List<Uri>) {
        if (picked.isEmpty() || collageJob?.isActive == true) return
        // Read once, here: the picker was opened with the same answer.
        val allowVideo = collageTakesVideo

        collageJob = viewModelScope.launch {
            // Copies not yet owned by a saved scene, so a cancel can take them back out.
            val copied = mutableListOf<String>()
            try {
                var done = 0
                _collage.value = CollageProgress.Importing(done, picked.size)
                val permits = Semaphore(IMPORT_PARALLELISM)
                // A few at a time: picks can be cloud items that download first, so one at a time
                // is needlessly slow, but a hundred at once would just contend for the same disk.
                // `map` + `awaitAll` keeps the user's picking order, which "In order" plays in.
                val outcomes = coroutineScope {
                    picked.map { uri ->
                        async {
                            permits.withPermit { importForCollage(uri, allowVideo) }.also { outcome ->
                                if (outcome is CollagePick.Added) copied += outcome.item.uri
                                _collage.value = CollageProgress.Importing(++done, picked.size)
                            }
                        }
                    }.awaitAll()
                }

                val items = outcomes.mapNotNull { (it as? CollagePick.Added)?.item }
                val left = skippedSummary(
                    unreadable = outcomes.count { it == CollagePick.Unreadable },
                    needPro = outcomes.count { it == CollagePick.NeedsPro },
                )

                if (items.isEmpty()) {
                    _collage.value = null
                    _events.send(LibraryEvent.Message("Nothing was added. $left."))
                    return@launch
                }

                // Saved and handed over in one step that a cancel cannot split: a scene saved
                // with its photos deleted would be worse than either outcome on its own.
                val scene = try {
                    withContext(NonCancellable) {
                        sceneRepository.createCollage(items).also { copied.clear() }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failed: Exception) {
                    // The save failed: most likely the disk is full, which DataStore reports as an
                    // IOException. Not a cancellation, so left alone it would escape viewModelScope
                    // and crash the app, leaving the dialog up and every copy orphaned. Saving is the
                    // last thing createCollage does, so a throw means nothing was saved and the
                    // copies belong to no scene: safe to delete.
                    _collage.value = null
                    withContext(NonCancellable) { discard(copied) }
                    _events.send(
                        LibraryEvent.Message("Could not save the collage, so nothing was added. Is your storage full?"),
                    )
                    return@launch
                }

                if (left.isEmpty()) {
                    _collage.value = null
                    _events.send(LibraryEvent.OpenScene(scene.sceneId))
                } else {
                    // Said here, before the editor opens, because the editor has no way to say it.
                    _collage.value = CollageProgress.PartlySkipped(
                        sceneId = scene.sceneId,
                        message = "Added ${items.size} of ${picked.size} to your collage. $left.",
                    )
                }
            } catch (cancelled: CancellationException) {
                _collage.value = null
                withContext(NonCancellable) { discard(copied) }
                throw cancelled
            }
        }
    }

    /** Stops a running import. Nothing is created, and what was already copied is deleted again. */
    fun cancelCollage() {
        collageJob?.cancel()
    }

    /** The user has read which picks were left out; the screen opens the collage next. */
    fun clearCollageNotice() {
        if (_collage.value is CollageProgress.PartlySkipped) _collage.value = null
    }

    private suspend fun importForCollage(picked: Uri, allowVideo: Boolean): CollagePick {
        // The same check as the editor's, so a pick is a video here exactly when it would be there.
        val kind = withContext(Dispatchers.IO) { mediaImporter.collageKindOf(picked) }
        // The picker is opened for images only without Pro, but not every picker honours that:
        // the Play services one for older Android returns whatever the user taps.
        if (kind == CollageMediaKind.VIDEO && !allowVideo) return CollagePick.NeedsPro
        return mediaImporter.import(picked).fold(
            onSuccess = { uri -> CollagePick.Added(CollageItem(uri = uri, kind = kind)) },
            onFailure = { CollagePick.Unreadable },
        )
    }

    /**
     * Deletes copies made for a collage that was never saved. Nothing else can refer to them.
     *
     * Through [MediaImporter.delete], which refuses any file the importer does not own, rather than
     * deleting paths directly.
     */
    private suspend fun discard(uris: List<String>) {
        uris.forEach { mediaImporter.delete(it) }
    }

    /** Why picks were left out, as a sentence fragment; empty when none were. */
    private fun skippedSummary(unreadable: Int, needPro: Int): String = listOfNotNull(
        when (unreadable) {
            0 -> null
            1 -> "1 could not be read"
            else -> "$unreadable could not be read"
        },
        when (needPro) {
            0 -> null
            1 -> "1 video needs Pro"
            else -> "$needPro videos need Pro"
        },
    ).joinToString(" and ")

    private sealed interface CollagePick {
        data class Added(val item: CollageItem) : CollagePick
        data object Unreadable : CollagePick
        data object NeedsPro : CollagePick
    }

    fun duplicate(sceneId: String) {
        viewModelScope.launch { sceneRepository.duplicate(sceneId) }
    }

    fun delete(sceneId: String) {
        viewModelScope.launch { sceneRepository.delete(sceneId) }
    }

    fun setActive(sceneId: String, target: ScreenTarget) {
        viewModelScope.launch {
            sceneRepository.setActive(sceneId, target)
            _events.send(LibraryEvent.Message("Assigned to ${target.name.lowercase()}"))
        }
    }

    /** Import from a `.json` file — the §6 format, so scenes can be shared as plain text. */
    fun import(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)
                        ?.use { it.readBytes().decodeToString() }
                }.getOrNull()
            }

            val scene = text?.let { SceneJson.decodeOrNull(it) }
            if (scene == null) {
                _events.send(LibraryEvent.Message("That file is not a LayerLock scene"))
                return@launch
            }

            val repaired = SceneValidator.sanitise(scene)
            val issues = SceneValidator.validate(repaired)
            if (issues.isNotEmpty()) {
                _events.send(LibraryEvent.Message("Could not import: ${issues.first().message}"))
                return@launch
            }

            val imported = sceneRepository.import(repaired)
            _events.send(LibraryEvent.Message("Imported \"${imported.name}\""))
        }
    }

    fun export(scene: Scene, uri: Uri) {
        viewModelScope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { output ->
                        output.write(SceneJson.encode(scene).encodeToByteArray())
                    }
                }.isSuccess
            }
            _events.send(
                LibraryEvent.Message(if (written) "Scene exported" else "Could not write that file"),
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        assets.release()
    }

    private companion object {
        const val IMPORT_PARALLELISM = 4

        /** Library rows are ~150dp tall on a ~900dp screen; a third of full size leaves headroom. */
        const val LIBRARY_COLLAGE_DECODE_SCALE = 0.3f
    }
}

sealed interface LibraryEvent {
    data class Message(val text: String) : LibraryEvent

    /** Open this scene in the editor. */
    data class OpenScene(val sceneId: String) : LibraryEvent
}

/** A "New collage" in progress. */
sealed interface CollageProgress {
    /** Copying the picked media into app storage: [done] of [total] finished, either way. */
    data class Importing(val done: Int, val total: Int) : CollageProgress {
        val fraction: Float get() = if (total == 0) 0f else done.toFloat() / total
    }

    /**
     * The collage is saved, but some picks were left out. Held until the user has read [message],
     * after which the screen opens [sceneId].
     */
    data class PartlySkipped(val sceneId: String, val message: String) : CollageProgress
}
