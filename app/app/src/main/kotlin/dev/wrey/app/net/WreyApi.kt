package dev.wrey.app.net

import dev.wrey.app.data.KeyValueStore
import dev.wrey.app.util.sha256Hex
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/** Thrown when serverUrl/token are not configured yet. */
class NotConfiguredException : IOException("server not configured")

class AuthException : IOException("auth error (401)")

/**
 * HTTP client for the Wrey server.
 *
 * Outbound egress is restricted in code to the configured serverUrl host: the manifest allows
 * cleartext (LAN HTTP is intentional), so this interceptor is the single gate that rejects any
 * request aimed at a different host, port or scheme.
 */
class WreyApi(private val kv: KeyValueStore) {

    /** Interceptors run off-coroutine, so the base URL is cached and refreshed per call. */
    @Volatile
    private var cachedBaseUrl: String? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(::hostGuard)
        .build()

    private fun hostGuard(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val allowed = cachedBaseUrl?.let { runCatching { URI(it) }.getOrNull() }
        val ok = allowed != null &&
            request.url.host == allowed.host &&
            request.url.port == allowed.port &&
            request.url.scheme == allowed.scheme
        if (!ok) throw IOException("blocked non-server request to ${request.url.host}:${request.url.port}")
        return chain.proceed(request)
    }

    /** Refresh the cached base URL; call at each public entry so Settings edits take effect. */
    private suspend fun refreshBaseUrl(): String {
        val raw = kv.serverUrl() ?: throw NotConfiguredException()
        val trimmed = raw.trim().trimEnd('/')
        require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) { "server URL must start with http:// or https://" }
        cachedBaseUrl = trimmed
        return trimmed
    }

    fun baseUrl(): String = cachedBaseUrl ?: throw NotConfiguredException()

    private suspend fun bearer(): String = kv.token() ?: throw NotConfiguredException()

    private fun get(path: String) = Request.Builder().url(baseUrl() + path).build()
    private suspend fun getAuthed(path: String) = Request.Builder().url(baseUrl() + path).header("Authorization", "Bearer ${bearer()}").build()

    private suspend fun <T> call(request: Request, parse: (code: Int, body: String) -> T): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401) throw AuthException()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${body.take(200)}")
            parse(resp.code, body)
        }
    }

    /** GET /api/health — unauthenticated; distinguishes "server absent" from "token wrong". */
    suspend fun health(): HealthResult {
        refreshBaseUrl()
        val request = try {
            get("/api/health")
        } catch (err: IllegalArgumentException) {
            throw NotConfiguredException()
        }
        return call(request) { _, body ->
            val obj = JSONObject(body)
            if (obj.optBoolean("ok") != true) throw IOException("bad health response")
            HealthResult(
                rev = obj.optLong("rev", 0L),
                modules = obj.optJSONArray("modules")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
            )
        }
    }

    /** GET /api/patches?rev=N */
    suspend fun patches(since: Long): PatchesResponse {
        refreshBaseUrl()
        val request = getAuthed("/api/patches?rev=$since")
        return call(request) { _, body ->
            val obj = JSONObject(body)
            val patches = obj.optJSONArray("patches")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val p = arr.getJSONObject(i)
                    when (p.optString("action")) {
                        "upsert" -> Patch.Upsert(
                            moduleId = p.getString("moduleId"),
                            version = p.optInt("version"),
                            manifestJson = p.getJSONObject("manifest").toString(),
                            assets = p.optJSONArray("assets")?.let { a ->
                                (0 until a.length()).map { j ->
                                    val asset = a.getJSONObject(j)
                                    PatchAsset(path = asset.getString("path"), sha256 = asset.getString("sha256"), size = asset.optLong("size", 0L))
                                }
                            }.orEmpty(),
                        )
                        "delete" -> Patch.Delete(moduleId = p.getString("moduleId"), version = p.optInt("version", -1))
                        else -> null
                    }
                }
            }.orEmpty()
            PatchesResponse(serverRev = obj.optLong("serverRev", 0L), patches = patches)
        }
    }

    /** GET /api/modules/:id/assets/:path — verifies sha256 of the body. Reads bytes, never String. */
    suspend fun asset(moduleId: String, path: String, expectedSha256: String): ByteArray {
        refreshBaseUrl()
        val request = getAuthed("/api/modules/$moduleId/assets/$path")
        return withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { resp ->
                if (resp.code == 401) throw AuthException()
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} fetching asset $path")
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                val actual = sha256Hex(bytes)
                if (actual != expectedSha256) throw IOException("asset sha256 mismatch for $path (want $expectedSha256 got $actual)")
                bytes
            }
        }
    }

    /** POST /api/records */
    suspend fun push(records: List<PushRecord>): PushResponse {
        refreshBaseUrl()
        val payload = JSONObject().apply {
            put("deviceId", kv.deviceId())
            put("records", JSONArray().apply {
                records.forEach { r ->
                    put(JSONObject().apply {
                        put("id", r.id)
                        put("moduleId", r.moduleId)
                        put("json", r.json)
                        put("createdAt", r.createdAt)
                        put("updatedAt", r.updatedAt)
                        put("deleted", r.deleted)
                    })
                }
            })
        }
        val requestBody = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(baseUrl() + "/api/records")
            .post(requestBody)
            .header("Authorization", "Bearer ${bearer()}")
            .build()
        return call(request) { _, body ->
            val obj = JSONObject(body)
            val rejected = obj.optJSONArray("rejected")?.let { arr ->
                (0 until arr.length()).map { i ->
                    val r = arr.getJSONObject(i)
                    RejectedRecord(id = r.getString("id"), reason = r.optString("reason"), serverRecord = r.optJSONObject("serverRecord")?.toString())
                }
            }.orEmpty()
            PushResponse(
                serverRev = obj.optLong("serverRev", 0L),
                serverSeq = obj.optLong("serverSeq", 0L),
                applied = obj.optJSONArray("applied")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                rejected = rejected,
            )
        }
    }

    /** GET /api/records?since=N */
    suspend fun pullRecords(since: Long): RecordsPage {
        refreshBaseUrl()
        val request = getAuthed("/api/records?since=$since")
        return call(request) { _, body ->
            val obj = JSONObject(body)
            val records = obj.optJSONArray("records")?.let { arr ->
                (0 until arr.length()).map { i ->
                    val r = arr.getJSONObject(i)
                    PulledRecord(
                        id = r.getString("id"),
                        moduleId = r.getString("moduleId"),
                        json = r.getString("json"),
                        createdAt = r.optLong("createdAt", 0L),
                        updatedAt = r.optLong("updatedAt", 0L),
                        deleted = r.optBoolean("deleted", false),
                        seq = r.optLong("seq", 0L),
                    )
                }
            }.orEmpty()
            RecordsPage(serverSeq = obj.optLong("serverSeq", 0L), records = records, hasMore = obj.optBoolean("hasMore", false))
        }
    }
}

data class HealthResult(val rev: Long, val modules: List<String>)
data class PatchAsset(val path: String, val sha256: String, val size: Long)
sealed interface Patch {
    val moduleId: String
    data class Upsert(
        override val moduleId: String,
        val version: Int,
        val manifestJson: String,
        val assets: List<PatchAsset>,
    ) : Patch

    data class Delete(override val moduleId: String, val version: Int) : Patch
}
data class PatchesResponse(val serverRev: Long, val patches: List<Patch>)
data class PushRecord(val id: String, val moduleId: String, val json: String, val createdAt: Long, val updatedAt: Long, val deleted: Boolean)
data class RejectedRecord(val id: String, val reason: String, val serverRecord: String?)
data class PushResponse(val serverRev: Long, val serverSeq: Long, val applied: List<String>, val rejected: List<RejectedRecord>)
data class PulledRecord(val id: String, val moduleId: String, val json: String, val createdAt: Long, val updatedAt: Long, val deleted: Boolean, val seq: Long)
data class RecordsPage(val serverSeq: Long, val records: List<PulledRecord>, val hasMore: Boolean)
