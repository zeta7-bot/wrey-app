package dev.wrey.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.wrey.app.R
import dev.wrey.app.data.db.ModuleEntity
import dev.wrey.app.sync.SyncEngine
import dev.wrey.app.WreyApp
import kotlinx.coroutines.launch
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(onOpenModule: (String) -> Unit, onOpenSettings: () -> Unit) {
    val app = WreyApp.instance
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val modules by app.db.moduleDao().observeAll().collectAsState(initial = emptyList())
    var syncing by remember { mutableStateOf(false) }
    val sorted = remember(modules) {
        modules.sortedBy { manifestOrder(it.manifestJson) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    SyncStatusIndicator(syncing = syncing)
                    IconButton(onClick = onOpenSettings) {
                        Icon(imageVector = Icons.Outlined.Settings, contentDescription = stringResource(R.string.settings_server_url))
                    }
                },
            )
        },
    ) { padding ->
        if (sorted.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    stringResource(R.string.home_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                androidx.compose.material3.TextButton(onClick = onOpenSettings) {
                    Text(stringResource(R.string.home_set_up_server))
                }
            }
        } else {
            PullToRefreshBox(
                isRefreshing = syncing,
                onRefresh = {
                    syncing = true
                    scope.launch {
                        app.syncEngine.sync()
                        syncing = false
                    }
                },
                modifier = Modifier.fillMaxSize().padding(padding),
            ) {
                LazyColumn {
                    items(sorted, key = { it.id }) { module ->
                        ModuleRow(module) { onOpenModule(module.id) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModuleRow(module: ModuleEntity, onClick: () -> Unit) {
    val recordCount by WreyApp.instance.db.recordDao().observeCount(module.id).collectAsStateWithLifecycle(initialValue = 0)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.Build,
            contentDescription = manifestName(module.manifestJson),
            modifier = Modifier.size(32.dp),
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(manifestName(module.manifestJson), style = MaterialTheme.typography.titleMedium)
            module.lastOpenedAt?.let {
                Text(
                    dev.wrey.app.ui.formatTime(it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (recordCount > 0) {
            Badge { Text(recordCount.toString()) }
        }
    }
}

@Composable
fun SyncStatusIndicator(syncing: Boolean) {
    val app = WreyApp.instance
    val lastResult by app.db.appKvDao().observe(dev.wrey.app.data.KeyValueStore.K_LAST_SYNC_RESULT)
        .collectAsState(initial = null)
    val label = when {
        syncing -> stringResource(R.string.sync_syncing)
        lastResult == "auth error" -> stringResource(R.string.sync_auth_error)
        lastResult?.startsWith("error") == true -> stringResource(R.string.sync_error)
        lastResult == "offline" -> stringResource(R.string.sync_offline)
        else -> stringResource(R.string.sync_idle)
    }
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(end = 4.dp),
    )
}

fun manifestName(manifestJson: String): String =
    runCatching { JSONObject(manifestJson).optString("name") }.getOrDefault("").ifEmpty { "?" }

fun manifestOrder(manifestJson: String): Int =
    runCatching { JSONObject(manifestJson).optInt("order", 0) }.getOrDefault(0)

fun formatTime(epochMillis: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(epochMillis))
