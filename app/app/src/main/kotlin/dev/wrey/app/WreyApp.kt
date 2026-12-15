package dev.wrey.app

import android.app.Application
import android.content.Context
import dev.wrey.app.data.AssetStore
import dev.wrey.app.data.KeyValueStore
import dev.wrey.app.data.db.AppDatabase
import dev.wrey.app.net.WreyApi
import dev.wrey.app.sync.SyncEngine
import dev.wrey.app.sync.SyncWorker
import dev.wrey.app.web.BridgeHost
import dev.wrey.app.web.BuildInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Tiny service locator; no DI framework for an app this size. */
class WreyApp : Application() {

    lateinit var db: AppDatabase
        private set
    lateinit var kv: KeyValueStore
        private set
    lateinit var assets: AssetStore
        private set
    lateinit var api: WreyApi
        private set
    lateinit var syncEngine: SyncEngine
        private set
    lateinit var bridgeHost: BridgeHost
        private set
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        BuildInfo.init(this)
        db = AppDatabase.build(this)
        kv = KeyValueStore(db.appKvDao())
        assets = AssetStore(this)
        api = WreyApi(kv)
        syncEngine = SyncEngine(db, api, assets, kv)
        bridgeHost = BridgeHost(db, assets, { syncEngine.sync() }, appScope)
        appScope.launch { kv.deviceId() } // generate device id early
        SyncWorker.schedulePeriodic(this)
    }

    companion object {
        lateinit var instance: WreyApp
            private set
    }
}

val Context.wrey: WreyApp
    get() = applicationContext as WreyApp
