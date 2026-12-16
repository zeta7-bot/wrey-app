package dev.wrey.app.sync

import androidx.room.withTransaction
import dev.wrey.app.data.AssetStore
import dev.wrey.app.data.KeyValueStore
import dev.wrey.app.data.db.AppDatabase
import dev.wrey.app.data.db.AssetEntity
import dev.wrey.app.data.db.ModuleEntity
import dev.wrey.app.data.db.RecordEntity
import dev.wrey.app.net.AuthException
import dev.wrey.app.net.NotConfiguredException
import dev.wrey.app.net.Patch
import dev.wrey.app.net.PushRecord
import dev.wrey.app.net.WreyApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Push-before-pull sync. The database is the source of truth; every pull application is
 * transactional and the cursors (lastRev / lastRecordSeq) advance only in the same transaction.
 */
class SyncEngine(
    private val db: AppDatabase,
    private val api: WreyApi,
    private val assets: AssetStore,
    private val kv: KeyValueStore,
) {

    sealed interface SyncResult {
        data object Success : SyncResult
        data class Offline(val cause: String) : SyncResult
        data object AuthError : SyncResult
        data object NotConfigured : SyncResult
        data class Failure(val cause: String) : SyncResult
    }

    suspend fun sync(): SyncResult {
        val startedAt = System.currentTimeMillis()
        val warnings = mutableListOf<String>()
        // Run the whole cycle off the caller's thread: "Sync now" fires this from the UI
        // scope, and neither OkHttp nor disk I/O belongs there.
        return withContext(Dispatchers.IO) {
            runSync(startedAt, warnings)
        }
    }

    private suspend fun runSync(startedAt: Long, warnings: MutableList<String>): SyncResult = try {
            pushDirty(warnings)
            applyPatches(warnings)
            pullRecords()
            val result = if (warnings.isEmpty()) "ok" else "ok; ${warnings.joinToString("; ")}"
            kv.setLastSyncAt(startedAt)
            kv.setLastSyncResult(result)
            SyncResult.Success
        } catch (err: NotConfiguredException) {
            SyncResult.NotConfigured
        } catch (err: AuthException) {
            kv.setLastSyncAt(startedAt)
            kv.setLastSyncResult("auth error")
            SyncResult.AuthError
        } catch (err: IOException) {
            android.util.Log.w("WreySync", "io during sync", err)
            val message = err.message ?: "offline"
            val isHttp = message.startsWith("HTTP ")
            if (isHttp) {
                kv.setLastSyncAt(startedAt)
                kv.setLastSyncResult("error: $message")
                SyncResult.Failure(message)
            } else {
                // Connect/timeout/DNS failures read as "offline"; silent per spec (no dialogs,
                // no retries) — but the indicator still needs the state.
                kv.setLastSyncAt(startedAt)
                kv.setLastSyncResult("offline")
                SyncResult.Offline(message)
            }
        } catch (err: Exception) {
            android.util.Log.e("WreySync", "sync failed", err)
            val detail = "${err.javaClass.simpleName}: ${err.message ?: "<no message>"}"
            kv.setLastSyncAt(startedAt)
            kv.setLastSyncResult("error: $detail")
            SyncResult.Failure(detail)
        }
    }

    /** Push dirty records in batches of 200. Push failure does not block the pull. */
    private suspend fun pushDirty(warnings: MutableList<String>) {
        while (true) {
            val batch = db.recordDao().dirtyBatch()
            if (batch.isEmpty()) return
            val response = api.push(
                batch.map { r -> PushRecord(r.id, r.moduleId, r.json, r.createdAt, r.updatedAt, r.deleted) },
            )
            db.withTransaction {
                // Applied: clear dirty.
                db.recordDao().clearDirty(response.applied)
                // Rejected with a server copy: overwrite local with server version, clear dirty.
                response.rejected.forEach { rejected ->
                    val server = rejected.serverRecord ?: return@forEach
                    val obj = org.json.JSONObject(server)
                    val local = db.recordDao().get(rejected.id) ?: return@forEach
                    db.recordDao().upsert(
                        local.copy(
                            json = obj.optString("json", local.json),
                            updatedAt = if (obj.has("updatedAt")) obj.optLong("updatedAt") else local.updatedAt,
                            deleted = obj.optBoolean("deleted", local.deleted),
                            dirty = 0,
                        ),
                    )
                }
                // Rejected without a server copy (unknown module / sync disabled): keep dirty=0
                // so it stops retrying; the data stays local.
                response.rejected.filter { it.serverRecord == null }.forEach { rejected ->
                    db.recordDao().clearDirty(listOfNotNull(rejected.id))
                }
                kv.setLastRecordSeq(maxOf(kv.lastRecordSeq(), response.serverSeq))
            }
        }
    }

    /** Pull and apply module patches. lastRev advances only after the full patch set is applied. */
    private suspend fun applyPatches(warnings: MutableList<String>) {
        val since = kv.lastRev()
        val response = api.patches(since)
        val upserts = response.patches.filterIsInstance<Patch.Upsert>()
        val deletes = response.patches.filterIsInstance<Patch.Delete>()

        // 1) Download changed assets first; a failure here aborts before any DB change.
        val prepared = mutableListOf<Pair<Patch.Upsert, List<AssetEntity>>>()
        val moduleDao = db.moduleDao()
        val assetDao = db.assetDao()
        for (patch in upserts) {
            val existing = assetDao.forModule(patch.moduleId).associateBy { it.path }
            val entities = patch.assets.map { asset ->
                val prior = existing[asset.path]
                if (prior != null && prior.sha256 == asset.sha256) {
                    prior
                } else {
                    val bytes = api.asset(patch.moduleId, asset.path, asset.sha256)
                    val contentType = contentTypeFor(asset.path)
                    if (!assets.write(patch.moduleId, asset.path, contentType, asset.sha256, bytes)) {
                        throw IOException("asset write failed for ${patch.moduleId}/${asset.path}")
                    }
                    AssetEntity(
                        moduleId = patch.moduleId,
                        path = asset.path,
                        contentType = contentType,
                        sha256 = asset.sha256,
                        size = asset.size,
                        relPath = asset.path,
                    )
                }
            }
            prepared += patch to entities
        }

        // 2) Apply the whole response in one transaction; cursors advance inside it.
        val downgrades = mutableListOf<String>()
        val deletedModuleIds = deletes.map { it.moduleId }
        db.withTransaction {
            for ((patch, assetRows) in prepared) {
                val installed = moduleDao.get(patch.moduleId)
                if (installed != null && patch.version < installed.version) {
                    downgrades += "${patch.moduleId} ${installed.version}→${patch.version}"
                }
                moduleDao.upsert(
                    ModuleEntity(
                        id = patch.moduleId,
                        version = patch.version,
                        manifestJson = patch.manifestJson,
                        enabled = installed?.enabled ?: true,
                        installedAt = installed?.installedAt ?: System.currentTimeMillis(),
                        lastOpenedAt = installed?.lastOpenedAt,
                    ),
                )
                assetDao.deleteForModule(patch.moduleId)
                assetDao.upsertAll(assetRows)
            }
            for (moduleId in deletedModuleIds) {
                moduleDao.delete(moduleId)
                assetDao.deleteForModule(moduleId)
            }
            kv.setLastRev(response.serverRev)
        }

        // 3) Disk pruning after commit: orphan files are harmless and self-heal on the next patch.
        for ((patch, rows) in prepared) {
            assets.prune(patch.moduleId, rows.map { it.relPath }.toSet())
        }
        deletedModuleIds.forEach { assets.deleteModule(it) }
        if (downgrades.isNotEmpty()) warnings += "downgraded: ${downgrades.joinToString(", ")}"
    }

    /** Pull record pages with the record cursor; each page applies atomically. */
    private suspend fun pullRecords() {
        var cursor = kv.lastRecordSeq()
        var pages = 0
        while (pages++ < 100) {
            val page = api.pullRecords(cursor)
            if (page.records.isEmpty()) return
            db.withTransaction {
                for (rec in page.records) {
                    if (db.moduleDao().get(rec.moduleId) == null) continue // unknown module: ignore
                    val local = db.recordDao().get(rec.id)
                    // LWW: incoming wins only when strictly newer.
                    if (local == null || rec.updatedAt > local.updatedAt) {
                        db.recordDao().upsert(
                            RecordEntity(
                                id = rec.id,
                                moduleId = rec.moduleId,
                                json = rec.json,
                                createdAt = rec.createdAt,
                                updatedAt = rec.updatedAt,
                                deleted = rec.deleted,
                                dirty = 0,
                            ),
                        )
                    }
                }
                cursor = maxOf(cursor, page.records.maxOf { it.seq })
                kv.setLastRecordSeq(cursor)
            }
            if (!page.hasMore && cursor >= page.serverSeq) return
        }
    }

    private fun contentTypeFor(path: String): String = when (path.substringAfterLast('.').lowercase()) {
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
