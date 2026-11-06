package com.shikomisen.layerlock.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.shikomisen.layerlock.canvas.SceneAssets
import com.shikomisen.layerlock.canvas.SceneSurface
import com.shikomisen.layerlock.canvas.rememberSceneTime
import com.shikomisen.layerlock.scene.CollageLayer
import com.shikomisen.layerlock.scene.CollageMediaKind
import com.shikomisen.layerlock.scene.Scene
import com.shikomisen.layerlock.scene.ScreenTarget
import kotlinx.coroutines.delay

/**
 * The scene library.
 *
 * Each row previews the scene through the same renderer that will draw it on the wallpaper, so what
 * the list shows is what the device will show — with video paused, since a scrolling list of playing
 * videos is the opposite of the battery behaviour this app is trying to be careful about.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onOpenScene: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onShowPaywall: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: LibraryViewModel = viewModel(),
) {
    val library by viewModel.library.collectAsStateWithLifecycle()
    val isPro by viewModel.isPro.collectAsStateWithLifecycle()
    val collage by viewModel.collage.collectAsStateWithLifecycle()
    val snackbarHost = remember { SnackbarHostState() }
    val openScene by rememberUpdatedState(onOpenScene)
    var showNewMenu by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::import) }

    // No count given on purpose: the contract's default is the most the platform's picker allows.
    val collagePicker = rememberLauncherForActivityResult(
        remember { ActivityResultContracts.PickMultipleVisualMedia() },
    ) { uris ->
        // Empty when the picker was backed out of, and then there is nothing to make.
        if (uris.isNotEmpty()) viewModel.createCollage(uris)
    }

    fun pickCollage() {
        val media = if (viewModel.collageTakesVideo) {
            ActivityResultContracts.PickVisualMedia.ImageAndVideo
        } else {
            ActivityResultContracts.PickVisualMedia.ImageOnly
        }
        collagePicker.launch(PickVisualMediaRequest(media))
    }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is LibraryEvent.Message -> snackbarHost.showSnackbar(event.text)
                is LibraryEvent.OpenScene -> openScene(event.sceneId)
            }
        }
    }

    CollageProgressDialogs(
        progress = collage,
        onCancel = viewModel::cancelCollage,
        onOpen = { sceneId ->
            viewModel.clearCollageNotice()
            openScene(sceneId)
        },
    )

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHost) },
        topBar = {
            TopAppBar(
                title = { Text("Your scenes") },
                actions = {
                    if (!isPro) {
                        AssistChip(onClick = onShowPaywall, label = { Text("Go Pro") })
                    }
                    IconButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain")) }) {
                        Icon(Icons.Default.Add, contentDescription = "Import a scene file")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
        floatingActionButton = {
            Box {
                FloatingActionButton(onClick = { showNewMenu = true }) {
                    Icon(Icons.Default.Add, contentDescription = "New scene")
                }
                DropdownMenu(expanded = showNewMenu, onDismissRequest = { showNewMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Blank scene") },
                        onClick = {
                            showNewMenu = false
                            viewModel.createScene(onOpenScene)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Photo collage") },
                        enabled = collage == null,
                        onClick = {
                            showNewMenu = false
                            pickCollage()
                        },
                    )
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(library.scenes, key = { it.sceneId }) { scene ->
                SceneRow(
                    scene = scene,
                    isActiveLock = library.activeLockSceneId == scene.sceneId,
                    isActiveHome = library.activeHomeSceneId == scene.sceneId,
                    onOpen = { onOpenScene(scene.sceneId) },
                    onDuplicate = { viewModel.duplicate(scene.sceneId) },
                    onDelete = { viewModel.delete(scene.sceneId) },
                    onSetActive = { target -> viewModel.setActive(scene.sceneId, target) },
                    previewContent = { SceneThumbnail(scene = scene, assets = viewModel.assets) },
                )
            }

            if (library.scenes.isEmpty()) {
                item {
                    Text(
                        "No scenes yet. Tap + to design one or make a photo collage.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SceneRow(
    scene: Scene,
    isActiveLock: Boolean,
    isActiveHome: Boolean,
    onOpen: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    onSetActive: (ScreenTarget) -> Unit,
    previewContent: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onOpen),
    ) {
        Row(modifier = Modifier.padding(12.dp)) {
            Box(
                modifier = Modifier
                    .width(84.dp)
                    .height(150.dp)
                    .clip(RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                previewContent()
            }

            Column(
                modifier = Modifier
                    .padding(start = 14.dp)
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    scene.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    sceneSummary(scene),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (isActiveLock || isActiveHome) {
                    Text(
                        buildString {
                            append("Active on ")
                            append(
                                listOfNotNull(
                                    "lock".takeIf { isActiveLock },
                                    "home".takeIf { isActiveHome },
                                ).joinToString(" and "),
                            )
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistChip(
                        onClick = { onSetActive(ScreenTarget.LOCK) },
                        label = { Text("Lock") },
                    )
                    AssistChip(
                        onClick = { onSetActive(ScreenTarget.HOME) },
                        label = { Text("Home") },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistChip(onClick = onDuplicate, label = { Text("Duplicate") })
                    AssistChip(onClick = onDelete, label = { Text("Delete") })
                }
            }
        }
    }
}

/**
 * The dialogs around "New collage": progress while the picks are copied, and which ones were left
 * out once the collage is saved.
 */
@Composable
private fun CollageProgressDialogs(
    progress: CollageProgress?,
    onCancel: () -> Unit,
    onOpen: (String) -> Unit,
) {
    when (progress) {
        null -> Unit

        is CollageProgress.Importing -> {
            // A handful of photos copy faster than a dialog can be read, so only a slow batch
            // gets one rather than every collage flashing it.
            var shown by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(PROGRESS_DIALOG_DELAY_MS)
                shown = true
            }
            if (!shown) return

            AlertDialog(
                // Back cancels like the button does; a stray tap outside does not.
                onDismissRequest = onCancel,
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text("Making your collage") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Copying ${progress.done} of ${progress.total}…")
                        LinearProgressIndicator(
                            progress = { progress.fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
            )
        }

        is CollageProgress.PartlySkipped -> AlertDialog(
            // Any way out of this opens the collage: it is already saved, and the editor is where
            // the user was headed.
            onDismissRequest = { onOpen(progress.sceneId) },
            title = { Text("Some were left out") },
            text = { Text(progress.message) },
            confirmButton = {
                TextButton(onClick = { onOpen(progress.sceneId) }) { Text("Open collage") }
            },
        )
    }
}

/**
 * A row's thumbnail: the scene as it looks now, held still.
 *
 * Video is paused in this list for battery's sake, and a collage needs the same. Left alone it
 * repaints every frame while any slot is mid-transition — and with the default layout's ten slots
 * taking turns, one always is — so each collage row on screen would run a full-scene frame loop just
 * to be scrolled past. Here the collage cuts rather than transitions, so any instant is a settled
 * picture, and the row's clock alone decides when it repaints: once a minute, photos included.
 */
@Composable
private fun SceneThumbnail(scene: Scene, assets: SceneAssets) {
    val hasCollage = remember(scene) { scene.layers.any { it is CollageLayer } }
    if (!hasCollage) {
        SceneSurface(
            scene = scene,
            assets = assets,
            modifier = Modifier.fillMaxSize(),
            // Paused: a list of autoplaying videos would be a battery bug.
            playVideo = false,
            watermark = false,
        )
        return
    }

    val still = remember(scene) {
        scene.copy(
            layers = scene.layers.map { layer ->
                if (layer is CollageLayer) {
                    layer.copy(transitionMillis = 0, kenBurns = false, playVideos = false)
                } else {
                    layer
                }
            },
        )
    }
    val pace = remember(scene) { scene.copy(layers = scene.layers.filterNot { it is CollageLayer }) }
    val timeMillis by rememberSceneTime(pace)

    SceneSurface(
        scene = still,
        assets = assets,
        modifier = Modifier.fillMaxSize(),
        playVideo = false,
        watermark = false,
        timeMillis = timeMillis,
    )
}

/** The row's one-line description: what is in a collage, otherwise the layer count and background. */
private fun sceneSummary(scene: Scene): String {
    val layers = "${scene.layers.size} layers"
    val collage = scene.layers.filterIsInstance<CollageLayer>().firstOrNull()
        ?: return "$layers · ${scene.background.type.name.lowercase()} background"

    val photos = collage.items.count { it.kind == CollageMediaKind.IMAGE }
    val videos = collage.items.count { it.kind == CollageMediaKind.VIDEO }
    val contents = listOfNotNull(
        counted(photos, "photo").takeIf { photos > 0 },
        counted(videos, "video").takeIf { videos > 0 },
    ).joinToString(" and ").ifEmpty { "no photos yet" }
    return "Collage of $contents · $layers"
}

private fun counted(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

private const val PROGRESS_DIALOG_DELAY_MS = 400L
