package com.shikomisen.layerlock.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shikomisen.layerlock.canvas.LiveWidgets
import com.shikomisen.layerlock.data.AppSettings
import com.shikomisen.layerlock.data.LayerLockGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Per-app choices for the notification list layer: whether an app's notifications appear on the lock
 * scene at all, and whether they go in the priority column.
 *
 * Every app starts shown and not priority — the user picks each priority app themselves. Lists the
 * apps with a launcher icon, which is what a person recognises; that needs only a launcher-intent
 * `<queries>` declaration, not package-wide visibility.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationAppsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsRepository = remember { LayerLockGraph.settingsRepository(context) }
    val settings by remember {
        settingsRepository.settings.stateIn(scope, SharingStarted.Eagerly, AppSettings())
    }.collectAsStateWithLifecycle()
    // Taken once, as the screen opens: the order must not shuffle under the user's finger as they flip
    // switches (an app switched off drops out of the live notifications, for one).
    val notifyingPackages = remember { LiveWidgets.notifications.value.mapTo(HashSet()) { it.packageName } }
    val apps by produceState<List<InstalledApp>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { launcherApps(context) }
            .sortedWith(
                compareByDescending<InstalledApp> { it.packageName in notifyingPackages }
                    .thenBy { it.label.lowercase() },
            )
    }
    var query by remember { mutableStateOf("") }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Lock scene notifications") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Text(
                "Priority apps are listed in the left-hand column of the notification list. " +
                    "Turning an app off keeps its notifications off the lock scene entirely — " +
                    "Android's own notification settings are not changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search apps") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
            )

            val loaded = apps
            if (loaded == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }

            val shown = loaded.filter { query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) }

            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                items(shown, key = { it.packageName }) { app ->
                    val pref = settings.notificationApp(app.packageName)
                    AppRow(
                        app = app,
                        hasNotifications = app.packageName in notifyingPackages,
                        show = pref.show,
                        priority = pref.priority,
                        onShow = { show ->
                            scope.launch {
                                settingsRepository.setNotificationApp(app.packageName) { it.copy(show = show) }
                            }
                        },
                        onPriority = { priority ->
                            scope.launch {
                                settingsRepository.setNotificationApp(app.packageName) { it.copy(priority = priority) }
                            }
                        },
                    )
                    HorizontalDivider(Modifier.padding(horizontal = 20.dp))
                }
            }
        }
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    hasNotifications: Boolean,
    show: Boolean,
    priority: Boolean,
    onShow: (Boolean) -> Unit,
    onPriority: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        app.icon?.let { Image(it, contentDescription = null, modifier = Modifier.size(40.dp)) }
            ?: Box(Modifier.size(40.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            if (hasNotifications) {
                Text(
                    "Has notifications",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        LabelledSwitch("Show", show, onShow)
        LabelledSwitch("Priority", priority && show, onPriority, enabled = show)
    }
}

@Composable
private fun LabelledSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

private class InstalledApp(val packageName: String, val label: String, val icon: ImageBitmap?)

private fun launcherApps(context: Context): List<InstalledApp> {
    val pm = context.packageManager
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val iconPx = (40 * context.resources.displayMetrics.density).toInt()
    return pm.queryIntentActivities(launcher, 0)
        .distinctBy { it.activityInfo.packageName }
        .filter { it.activityInfo.packageName != context.packageName }
        .map { info ->
            InstalledApp(
                packageName = info.activityInfo.packageName,
                label = info.loadLabel(pm).toString(),
                icon = runCatching {
                    info.activityInfo.applicationInfo.loadIcon(pm).toBitmap(iconPx, iconPx).asImageBitmap()
                }.getOrNull(),
            )
        }
}
