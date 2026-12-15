package dev.wrey.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ModuleDao {
    @Query("SELECT * FROM modules WHERE enabled = 1 ORDER BY manifestJson LIMIT 999")
    fun observeAll(): Flow<List<ModuleEntity>>

    @Query("SELECT * FROM modules WHERE id = :id")
    suspend fun get(id: String): ModuleEntity?

    @Query("SELECT manifestJson FROM modules WHERE id = :id")
    suspend fun manifestJson(id: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(module: ModuleEntity)

    @Query("DELETE FROM modules WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE modules SET lastOpenedAt = :at WHERE id = :id")
    suspend fun markOpened(id: String, at: Long)

    @Query("UPDATE modules SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("SELECT * FROM modules")
    suspend fun all(): List<ModuleEntity>

    @Query("SELECT COUNT(*) FROM modules")
    suspend fun count(): Int
}

@Dao
interface AssetDao {
    @Query("SELECT * FROM assets WHERE moduleId = :moduleId")
    suspend fun forModule(moduleId: String): List<AssetEntity>

    @Query("SELECT * FROM assets WHERE moduleId = :moduleId AND path = :path")
    suspend fun get(moduleId: String, path: String): AssetEntity?

    @Query("SELECT * FROM assets WHERE moduleId = :moduleId AND path = :path")
    fun observeEntry(moduleId: String, path: String): Flow<AssetEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(assets: List<AssetEntity>)

    @Query("DELETE FROM assets WHERE moduleId = :moduleId")
    suspend fun deleteForModule(moduleId: String)
}

@Dao
interface RecordDao {
    @Query("SELECT * FROM records WHERE id = :id")
    suspend fun get(id: String): RecordEntity?

    @Query("SELECT * FROM records WHERE moduleId = :moduleId AND deleted = 0 ORDER BY updatedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun listForModule(moduleId: String, limit: Int, offset: Int): List<RecordEntity>

    @Query("SELECT * FROM records WHERE moduleId = :moduleId ORDER BY updatedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun listForModuleIncludingDeleted(moduleId: String, limit: Int, offset: Int): List<RecordEntity>

    @Query("SELECT * FROM records WHERE moduleId = :moduleId AND deleted = 0 ORDER BY updatedAt DESC LIMIT 1")
    suspend fun newestForModule(moduleId: String): RecordEntity?

    @Query("SELECT COUNT(*) FROM records WHERE moduleId = :moduleId AND deleted = 0")
    fun observeCount(moduleId: String): Flow<Int>

    @Query("SELECT * FROM records WHERE dirty = 1 LIMIT :limit")
    suspend fun dirtyBatch(limit: Int = 200): List<RecordEntity>

    @Query("SELECT COUNT(*) FROM records WHERE dirty = 1")
    suspend fun dirtyCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: RecordEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(records: List<RecordEntity>)

    @Query("UPDATE records SET dirty = 0 WHERE id IN (:ids)")
    suspend fun clearDirty(ids: List<String>)

    @Query("UPDATE records SET dirty = 1 WHERE id = :id")
    suspend fun markDirty(id: String)

    @Query("DELETE FROM records WHERE moduleId = :moduleId")
    suspend fun deleteForModule(moduleId: String)

    /** One record upsert + dirty flag in a transaction is handled by callers wrapping calls. */
}

@Dao
interface ModuleKvDao {
    @Query("SELECT value FROM module_kv WHERE moduleId = :moduleId AND key = :key")
    suspend fun get(moduleId: String, key: String): String?

    @Query("SELECT * FROM module_kv WHERE moduleId = :moduleId AND key LIKE :prefix || '%' ORDER BY key")
    suspend fun listByPrefix(moduleId: String, prefix: String): List<ModuleKvEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: ModuleKvEntity)

    @Query("DELETE FROM module_kv WHERE moduleId = :moduleId AND key = :key")
    suspend fun delete(moduleId: String, key: String)

    @Query("DELETE FROM module_kv WHERE moduleId = :moduleId")
    suspend fun deleteForModule(moduleId: String)
}

@Dao
interface AppKvDao {
    @Query("SELECT v FROM app_kv WHERE k = :key")
    fun observe(key: String): kotlinx.coroutines.flow.Flow<String?>

    @Query("SELECT v FROM app_kv WHERE k = :key")
    suspend fun get(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: AppKvEntity)

    @Query("DELETE FROM app_kv WHERE k = :key")
    suspend fun delete(key: String)
}
