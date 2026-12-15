package dev.wrey.app.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.wrey.app.wrey
import java.util.concurrent.TimeUnit

/**
 * Periodic + on-demand sync trigger. The engine itself decides "offline" silently;
 * the worker never retries inside the same window beyond WorkManager's own policy.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        when (applicationContext.wrey.syncEngine.sync()) {
            is SyncEngine.SyncResult.Success, is SyncEngine.SyncResult.Offline, is SyncEngine.SyncResult.NotConfigured ->
                return Result.success()
            is SyncEngine.SyncResult.AuthError, is SyncEngine.SyncResult.Failure ->
                return Result.success() // sync errors are surfaced in the UI, not retried aggressively
        }
    }

    companion object {
        private const val PERIODIC_NAME = "wrey_periodic_sync"

        /** 15-minute minimum interval, network-connected constraint, per spec. */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
