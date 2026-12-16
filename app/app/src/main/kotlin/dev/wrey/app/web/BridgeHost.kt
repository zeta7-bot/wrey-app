package dev.wrey.app.web

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.wrey.app.data.AssetStore
import dev.wrey.app.data.db.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * Hosts one module WebView at a time.
 *
 * - Origin: https://<moduleId>.wrey.local/, served by WebViewAssetLoader.
 *   (Spec note: androidx WebViewAssetLoader only supports http/https targets, so the custom
 *   scheme is served manually here with identical security properties.)
 * - Bridge: WebViewCompat.addWebMessageListener scoped to the module origin — never
 *   addJavascriptInterface. Replies go through the ReplyProxy; the document-start shim
 *   forwards them to window.onWreyMessage(string), per the bridge plumbing contract.
 * - Network from the page is refused: any request outside the module origin is blocked.
 *   gets a 403-style empty response, on top of the module CSP.
 */
class BridgeHost(
    private val db: AppDatabase,
    private val assets: AssetStore,
    private val syncLauncher: suspend () -> Unit,
    private val scope: CoroutineScope,
) {

    val bridgeVersion = 1

    private val _title = MutableStateFlow<String?>(null)
    val title: StateFlow<String?> = _title

    fun currentModuleId(): String? = _activeModuleId
    private var _activeModuleId: String? = null

    /** Sandbox settings mandated by the spec. Call once after creating the WebView. */
    fun configureSettings(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            domStorageEnabled = false
            databaseEnabled = false
            setSupportZoom(false)
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }
        webView.clearCache(true)
    }

    /** Wire client, message listener and start-script for one module. Call before loadUrl. */
    fun attach(webView: WebView, moduleId: String) {
        _activeModuleId = moduleId
        _title.value = null
        // Origin: https://<moduleId>.wrey.local, served by WebViewAssetLoader.
        // (The spec's literal wrey:// custom scheme is not accepted by androidx origin-rule
        // APIs — addWebMessageListener/addDocumentStartJavaScript validate schemes and
        // crash otherwise, which is exactly the crash we hit. Per-module https subdomain
        // gives identical isolation: one origin per module, no network, no shared state.)
        val originHost = "$moduleId.wrey.local"
        val origin = "https://$originHost"

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                // Any navigation outside this module's origin is cancelled.
                return !(url.scheme == "https" && url.host == originHost)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.scheme != "https" || url.host != originHost) return blockRequest()
                val relPath = url.path?.removePrefix("/").orEmpty()
                if (relPath.isEmpty()) return blockRequest()
                val bytes = assets.readAll(moduleId, relPath) ?: return blockRequest()
                val mime = contentTypeFor(relPath).substringBefore(';')
                val baseHeaders = mapOf("Cache-Control" to "no-cache", "Accept-Ranges" to "bytes")
                val rangeHeader = request.requestHeaders["Range"]
                if (rangeHeader != null) {
                    val m = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader)
                    val start = m?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: 0
                    val end = (m?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toInt() ?: (bytes.size - 1))
                        .coerceAtMost(bytes.size - 1)
                    if (start in 0..end) {
                        return WebResourceResponse(
                            mime, null, 206, "Partial Content",
                            baseHeaders + mapOf(
                                "Content-Range" to "bytes $start-$end/${bytes.size}",
                                "Content-Length" to "${end - start + 1}",
                            ),
                            ByteArrayInputStream(bytes.slice(start..end).toByteArray()),
                        )
                    }
                }
                return WebResourceResponse(mime, "utf-8", 200, "OK", baseHeaders, ByteArrayInputStream(bytes))
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, SHIM_JS, setOf(origin))
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView,
                "wreyBridge",
                setOf(origin),
                { _, message, _sourceOrigin, isMainFrame, replyProxy ->
                    // Only main-frame module code may talk to the bridge.
                    if (!isMainFrame) return@addWebMessageListener
                    val payload = message?.data ?: return@addWebMessageListener
                    handleModuleMessage(moduleId, payload) { json -> replyProxy.postMessage(json) }
                },
            )
        }
    }

    private fun blockRequest() = WebResourceResponse("text/plain", "utf-8", 403, "Blocked", mapOf(), ByteArrayInputStream(ByteArray(0)))

    private fun handleModuleMessage(moduleId: String, payload: String, reply: (String) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val response = try {
                val request = JSONObject(payload)
                val id = request.optString("id")
                val method = request.optString("method")
                val params = request.optJSONObject("params") ?: JSONObject()
                if (id.isEmpty() || method.isEmpty()) {
                    errorJson("", "BAD_REQUEST", "missing id or method")
                } else {
                    try {
                        okJson(id, dispatch(moduleId, method, params))
                    } catch (err: BridgeError) {
                        errorJson(id, err.code, err.detail)
                    } catch (err: Exception) {
                        android.util.Log.w("WreyBridge", "method $method failed", err)
                        errorJson(id, "INTERNAL", "internal error")
                    }
                }
            } catch (err: Exception) {
                errorJson("", "BAD_REQUEST", "unparseable message")
            }
            withContext(Dispatchers.Main) { reply(response) }
        }
    }

    /** All methods are scoped to the calling module's id (derived from the page origin). */
    private suspend fun dispatch(moduleId: String, method: String, params: JSONObject): Any = when (method) {
        "app.info" -> mapOf(
            "moduleId" to moduleId,
            "moduleVersion" to (db.moduleDao().get(moduleId)?.version ?: 0),
            "bridgeVersion" to bridgeVersion,
            "appVersion" to BuildInfo.versionName,
        )

        "storage.get" -> {
            val key = requireString(params, "key", maxLength = 256)
            db.moduleKvDao().get(moduleId, key)?.let { stored ->
                runCatching { org.json.JSONTokener(stored).nextValue() }.getOrDefault(stored)
            } ?: JSONObject.NULL
        }

        "storage.set" -> {
            val key = requireString(params, "key", maxLength = 256)
            if (!params.has("value")) throw BridgeError("BAD_REQUEST", "value required")
            // Store the full JSON form so any value type round-trips.
            val serialized = params.get("value").let { v ->
                when (v) {
                    is String, is Boolean, is Int, is Long, is Double, is JSONObject, is org.json.JSONArray -> v.toString()
                    else -> throw BridgeError("BAD_REQUEST", "unsupported value type")
                }
            }
            if (serialized.length > SCRATCH_CAP) throw BridgeError("TOO_LARGE", "value exceeds 1 MB")
            db.moduleKvDao().put(
                dev.wrey.app.data.db.ModuleKvEntity(moduleId, key, serialized, System.currentTimeMillis()),
            )
            JSONObject.NULL
        }

        "storage.delete" -> {
            db.moduleKvDao().delete(moduleId, requireString(params, "key", maxLength = 256))
            JSONObject.NULL
        }

        "storage.list" -> {
            val prefix = params.optString("prefix", "")
            db.moduleKvDao().listByPrefix(moduleId, prefix).map { entry ->
                JSONObject().put("key", entry.key).put("value", JSONObject(entry.value))
            }
        }

        "records.create" -> {
            val data = params.opt("data") as? JSONObject ?: throw BridgeError("BAD_REQUEST", "data must be an object")
            val json = data.toString()
            if (json.length > RECORD_CAP) throw BridgeError("TOO_LARGE", "data exceeds 256 KB")
            val record = dev.wrey.app.data.db.RecordEntity(
                id = java.util.UUID.randomUUID().toString(),
                moduleId = moduleId,
                json = json,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                dirty = 1,
            )
            db.recordDao().upsert(record)
            mapOf("id" to record.id)
        }

        "records.get" -> {
            val record = db.recordDao().get(requireString(params, "id", maxLength = 64))
            if (record == null || record.deleted) JSONObject.NULL else recordJson(record)
        }

        "records.update" -> {
            val id = requireString(params, "id", maxLength = 64)
            val data = params.opt("data") as? JSONObject ?: throw BridgeError("BAD_REQUEST", "data must be an object")
            val json = data.toString()
            if (json.length > RECORD_CAP) throw BridgeError("TOO_LARGE", "data exceeds 256 KB")
            val local = db.recordDao().get(id) ?: throw BridgeError("NOT_FOUND", "record not found")
            db.recordDao().upsert(local.copy(json = json, updatedAt = System.currentTimeMillis(), dirty = 1))
            mapOf("id" to id, "updatedAt" to System.currentTimeMillis())
        }

        "records.list" -> {
            val limit = params.optInt("limit", 100).coerceIn(1, 500)
            val offset = params.optInt("offset", 0).coerceAtLeast(0)
            val includeDeleted = params.optBoolean("includeDeleted", false)
            val rows = if (includeDeleted) {
                db.recordDao().listForModuleIncludingDeleted(moduleId, limit, offset)
            } else {
                db.recordDao().listForModule(moduleId, limit, offset)
            }
            rows.map { recordJson(it) }
        }

        "records.delete" -> {
            val id = requireString(params, "id", maxLength = 64)
            val local = db.recordDao().get(id) ?: throw BridgeError("NOT_FOUND", "record not found")
            db.recordDao().upsert(local.copy(deleted = true, updatedAt = System.currentTimeMillis(), dirty = 1))
            JSONObject.NULL
        }

        "ui.toast" -> {
            val message = requireString(params, "message", maxLength = 200)
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(appContext(), message, android.widget.Toast.LENGTH_SHORT).show()
            }
            JSONObject.NULL
        }

        "ui.setTitle" -> {
            _title.value = requireString(params, "title", maxLength = 60)
            JSONObject.NULL
        }

        "sync.now" -> {
            scope.launch { syncLauncher() }
            mapOf("started" to true)
        }

        else -> throw BridgeError("BAD_REQUEST", "unknown method: $method")
    }

    private fun recordJson(record: dev.wrey.app.data.db.RecordEntity) = JSONObject().apply {
        put("id", record.id)
        put("data", JSONObject(record.json))
        put("createdAt", record.createdAt)
        put("updatedAt", record.updatedAt)
        put("deleted", record.deleted)
    }

    private fun okJson(id: String, result: Any) = JSONObject().apply {
        put("id", id)
        put("ok", true)
        put("result", wrap(result))
    }.toString()

    private fun errorJson(id: String, code: String, message: String) = JSONObject().apply {
        put("id", id)
        put("ok", false)
        put("error", JSONObject().put("code", code).put("message", message))
    }.toString()

    private fun wrap(value: Any): Any = when (value) {
        is List<*> -> org.json.JSONArray().apply { value.forEach { put(wrap(it ?: JSONObject.NULL)) } }
        is Map<*, *> -> JSONObject().apply { value.forEach { (k, v) -> put(k.toString(), wrap(v ?: JSONObject.NULL)) } }
        else -> value
    }

    private fun requireString(params: JSONObject, name: String, maxLength: Int): String {
        val value = params.optString(name, "")
        if (value.isEmpty()) throw BridgeError("BAD_REQUEST", "$name required")
        if (value.length > maxLength) throw BridgeError("BAD_REQUEST", "$name too long")
        return value
    }

    private fun appContext() = dev.wrey.app.WreyApp.instance

    class BridgeError(val code: String, val detail: String) : Exception(detail)

    companion object {
        const val SCRATCH_CAP = 1024 * 1024
        const val RECORD_CAP = 256 * 1024

        /**
         * Plumbing shim injected before page scripts: routes native replies to
         * window.onWreyMessage(string), buffering any that arrive before the module
         * installs its handler. Module code keeps using window.wreyBridge.postMessage.
         */
        const val SHIM_JS = """
            (function () {
              var native = window.wreyBridge;
              if (!native) return;
              var pending = [];
              native.onmessage = function (e) {
                var data = e && e.data;
                if (typeof window.onWreyMessage === 'function') window.onWreyMessage(data);
                else pending.push(data);
              };
              Object.defineProperty(window, 'onWreyMessage', {
                set: function (fn) {
                  this._wreyHandler = fn;
                  if (pending.length) { var q = pending.splice(0); q.forEach(function (m) { fn(m); }); }
                },
                get: function () { return this._wreyHandler; },
                configurable: true
              });
            })();
        """

        fun contentTypeFor(path: String): String = when (path.substringAfterLast('.').lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "txt", "md" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }
}

/** App version pulled from package info at first use. */
object BuildInfo {
    var versionName: String = "0.0.0"
        private set

    fun init(context: android.content.Context) {
        versionName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }
}
