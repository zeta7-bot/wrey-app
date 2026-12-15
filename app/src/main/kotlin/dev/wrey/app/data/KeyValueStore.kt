package dev.wrey.app.data

import dev.wrey.app.data.db.AppKvDao
import java.util.UUID

/** Typed access to app_kv. */
class KeyValueStore(private val dao: AppKvDao) {

    suspend fun getString(key: String): String? = dao.get(key)
    suspend fun putString(key: String, value: String) = dao.put(dev.wrey.app.data.db.AppKvEntity(key, value))

    suspend fun serverUrl(): String? = getString(K_SERVER_URL)
    suspend fun setServerUrl(url: String) = putString(K_SERVER_URL, url)

    suspend fun token(): String? = getString(K_TOKEN)
    suspend fun setToken(token: String) = putString(K_TOKEN, token)

    suspend fun lastRev(): Long = getString(K_LAST_REV)?.toLongOrNull() ?: 0L
    suspend fun setLastRev(rev: Long) = putString(K_LAST_REV, rev.toString())

    suspend fun lastRecordSeq(): Long = getString(K_LAST_RECORD_SEQ)?.toLongOrNull() ?: 0L
    suspend fun setLastRecordSeq(seq: Long) = putString(K_LAST_RECORD_SEQ, seq.toString())

    suspend fun lastSyncAt(): Long? = getString(K_LAST_SYNC_AT)?.toLongOrNull()
    suspend fun setLastSyncAt(at: Long) = putString(K_LAST_SYNC_AT, at.toString())

    suspend fun lastSyncResult(): String? = getString(K_LAST_SYNC_RESULT)
    suspend fun setLastSyncResult(result: String) = putString(K_LAST_SYNC_RESULT, result)

    /** Stable per-install device id. */
    suspend fun deviceId(): String {
        getString(K_DEVICE_ID)?.let { return it }
        val id = UUID.randomUUID().toString()
        putString(K_DEVICE_ID, id)
        return id
    }

    companion object {
        const val K_SERVER_URL = "serverUrl"
        const val K_TOKEN = "token"
        const val K_LAST_REV = "lastRev"
        const val K_LAST_RECORD_SEQ = "lastRecordSeq"
        const val K_DEVICE_ID = "deviceId"
        const val K_LAST_SYNC_AT = "lastSyncAt"
        const val K_LAST_SYNC_RESULT = "lastSyncResult"
    }
}
