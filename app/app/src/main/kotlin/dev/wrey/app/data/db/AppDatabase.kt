package dev.wrey.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [ModuleEntity::class, AssetEntity::class, RecordEntity::class, ModuleKvEntity::class, AppKvEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun moduleDao(): ModuleDao
    abstract fun assetDao(): AssetDao
    abstract fun recordDao(): RecordDao
    abstract fun moduleKvDao(): ModuleKvDao
    abstract fun appKvDao(): AppKvDao

    companion object {
        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "wrey.db")
                .fallbackToDestructiveMigrationOnDowngrade()
                .build()
    }
}
