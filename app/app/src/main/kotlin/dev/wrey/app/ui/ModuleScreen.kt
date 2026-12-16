package dev.wrey.app.ui

import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.wrey.app.R
import dev.wrey.app.WreyApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class ModuleOpen(val entry: String?, val name: String, val cspMissing: Boolean)

/**
 * Full-screen WebView host for exactly one module. Exactly one WebView is alive at a time —
 * the AndroidView is created on open and destroyed on back (onRelease).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModuleScreen(moduleId: String, onBack: () -> Unit) {
    val app = WreyApp.instance
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf(ModuleOpen(entry = null, name = "?", cspMissing = false)) }
    var reload by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }

    // Read manifest + entry + enforce mandatory CSP.
    LaunchedEffect(moduleId, reload) {
        withContext(Dispatchers.IO) {
            app.db.moduleDao().markOpened(moduleId, System.currentTimeMillis())
            val manifestJson = app.db.moduleDao().manifestJson(moduleId)
            val manifest = manifestJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            val entry = manifest?.optString("entry", "index.html")?.takeIf { it.isNotEmpty() } ?: "index.html"
            val html = app.assets.readAll(moduleId, entry)?.toString(Charsets.UTF_8)
            val open = ModuleOpen(
                entry = if (html != null) entry else null,
                name = manifest?.optString("name", moduleId)?.takeIf { it.isNotEmpty() } ?: moduleId,
                cspMissing = html != null && !html.contains("Content-Security-Policy", ignoreCase = true),
            )
            info = open
            failed = false
        }
    }

    val bridgeTitle by app.bridgeHost.title.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(bridgeTitle ?: info.name) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        when {
            info.cspMissing -> ErrorCard(
                title = stringResource(R.string.module_error_title),
                message = stringResource(R.string.module_csp_missing),
                onRetry = { reload++ },
                onDisable = {
                    scope.launch { app.db.moduleDao().setEnabled(moduleId, false) }
                    onBack()
                },
            )
            info.entry == null || failed -> ErrorCard(
                title = stringResource(R.string.module_error_title),
                message = "",
                onRetry = { reload++ },
                onDisable = {
                    scope.launch { app.db.moduleDao().setEnabled(moduleId, false) }
                    onBack()
                },
            )
            else -> AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        app.bridgeHost.configureSettings(this)
                        app.bridgeHost.attach(this, moduleId)
                        loadUrl("https://$moduleId.wrey.local/${info.entry}")
                    }
                },
                onRelease = { it.destroy() },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        }
    }
}

@Composable
private fun ErrorCard(title: String, message: String, onRetry: () -> Unit, onDisable: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (message.isNotEmpty()) {
            Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth().padding(top = 24.dp)) {
            Text(stringResource(R.string.module_error_retry))
        }
        OutlinedButton(onClick = onDisable, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(stringResource(R.string.module_error_disable))
        }
    }
}
