package dev.wrey.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.room.withTransaction
import dev.wrey.app.R
import dev.wrey.app.data.KeyValueStore
import dev.wrey.app.net.NotConfiguredException
import dev.wrey.app.sync.SyncEngine
import dev.wrey.app.WreyApp
import dev.wrey.app.web.BuildInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val app = WreyApp.instance
    val scope = rememberCoroutineScope()

    var serverUrl by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var lastSyncAt by remember { mutableStateOf<Long?>(null) }
    var lastSyncResult by remember { mutableStateOf<String?>(null) }
    var reachability by remember { mutableStateOf("") }
    var syncing by remember { mutableStateOf(false) }
    var modulesSummary by remember { mutableStateOf("") }
    var confirmReset by remember { mutableStateOf(false) }
    var resetText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            serverUrl = app.kv.serverUrl() ?: ""
            token = app.kv.token() ?: ""
            lastSyncAt = app.kv.lastSyncAt()
            lastSyncResult = app.kv.lastSyncResult()
            modulesSummary = app.db.moduleDao().all()
                .joinToString { m -> "${manifestName(m.manifestJson)} v${m.version}${if (m.enabled) "" else " (disabled)"}" }
            loaded = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        if (!loaded) return@Scaffold
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text(stringResource(R.string.settings_server_url)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text(stringResource(R.string.settings_token)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Spacer(Modifier.height(12.dp))
            Row {
                Button(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                app.kv.setServerUrl(serverUrl.trim())
                                app.kv.setToken(token.trim())
                            }
                            syncing = true
                            val result = app.syncEngine.sync()
                            syncing = false
                            lastSyncResult = when (result) {
                                is SyncEngine.SyncResult.Success -> app.kv.lastSyncResult()
                                is SyncEngine.SyncResult.AuthError -> "auth error"
                                is SyncEngine.SyncResult.NotConfigured -> "error: not configured"
                                is SyncEngine.SyncResult.Failure -> "error: ${result.cause}"
                                is SyncEngine.SyncResult.Offline -> "offline"
                            }
                            lastSyncAt = System.currentTimeMillis()
                        }
                    },
                    enabled = !syncing,
                ) { Text(stringResource(R.string.settings_sync_now)) }
                Spacer(Modifier.width(12.dp))
                TextButton(
                    onClick = {
                        scope.launch {
                            reachability = withContext(Dispatchers.IO) {
                                try {
                                    val health = app.api.health()
                                    "ok — rev ${health.rev}, ${health.modules.size} module(s)"
                                } catch (err: NotConfiguredException) {
                                    "not configured"
                                } catch (err: dev.wrey.app.net.AuthException) {
                                    "server reachable, token wrong"
                                } catch (err: Exception) {
                                    "unreachable (${err.message ?: "no connection"})"
                                }
                            }
                        }
                    },
                ) { Text(stringResource(R.string.settings_reachability)) }
            }
            reachability.takeIf { it.isNotEmpty() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            }

            Spacer(Modifier.height(20.dp))
            Section(stringResource(R.string.settings_last_sync)) {
                val atText = lastSyncAt?.let { formatTime(it) } ?: "—"
                Text("$atText — ${lastSyncResult ?: "—"}", style = MaterialTheme.typography.bodyMedium)
            }

            Section(stringResource(R.string.settings_app_version)) {
                Text(BuildInfo.versionName, style = MaterialTheme.typography.bodyMedium)
            }

            Section(stringResource(R.string.settings_installed_modules)) {
                Text(
                    modulesSummary.ifEmpty { "—" },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(24.dp))
            if (!confirmReset) {
                TextButton(onClick = { confirmReset = true }) {
                    Text(stringResource(R.string.settings_reset_local_data))
                }
            } else {
                OutlinedTextField(
                    value = resetText,
                    onValueChange = { resetText = it },
                    label = { Text(stringResource(R.string.settings_reset_confirm_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Row(modifier = Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        enabled = resetText == "RESET",
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    resetLocalData(app)
                                }
                                confirmReset = false
                                resetText = ""
                                onBack()
                            }
                        },
                    ) { Text(stringResource(R.string.settings_reset_local_data)) }
                    Spacer(Modifier.width(12.dp))
                    TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
}

/** Clears records and module_kv, keeps modules and assets (spec: reset local data). */
private suspend fun resetLocalData(app: dev.wrey.app.WreyApp) {
    app.db.withTransaction {
        app.db.openHelper.writableDatabase.execSQL("DELETE FROM records")
        app.db.openHelper.writableDatabase.execSQL("DELETE FROM module_kv")
        app.db.openHelper.writableDatabase.execSQL(
            "DELETE FROM app_kv WHERE k IN ('lastRev','lastRecordSeq','lastSyncAt','lastSyncResult')",
        )
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.height(4.dp))
    content()
    Spacer(Modifier.height(12.dp))
}
