package dev.wrey.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "modules")
data class ModuleEntity(
    @PrimaryKey val id: String,
    val version: Int,
    val manifestJson: String,
    val enabled: Boolean = true,
    val installedAt: Long,
    val lastOpenedAt: Long? = null,
)

@Entity(tableName = "assets", primaryKeys = ["moduleId", "path"])
data class AssetEntity(
    val moduleId: String,
    val path: String,
    val contentType: String,
    val sha256: String,
    val size: Long,
    val relPath: String,
)

@Entity(
    tableName = "records",
    indices = [Index(value = ["moduleId", "deleted", "updatedAt"], name = "idx_records_module")],
)
data class RecordEntity(
    @PrimaryKey val id: String,
    val moduleId: String,
    val json: String,
    val createdAt: Long,
    val updatedAt: Long,
    val deleted: Boolean = false,
    val dirty: Int = 0, // 1 = pending push
)

@Entity(tableName = "module_kv", primaryKeys = ["moduleId", "key"])
data class ModuleKvEntity(
    val moduleId: String,
    val key: String,
    val value: String,
    val updatedAt: Long,
)

@Entity(tableName = "app_kv")
data class AppKvEntity(
    @PrimaryKey val k: String,
    val v: String,
)
