package com.example.sploot.tailbridge

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.sploot.SplootApplication
import java.util.concurrent.TimeUnit

/**
 * Once-a-day safety net for the SpO2 sync. The primary trigger is app-open
 * ([com.example.sploot.SplootApplication]); this worker only matters when the
 * phone never opens Sploot for a day or two — e.g. the laptop was off at
 * breakfast and the night was missed — so the curve is already there next
 * time the diary is opened.
 *
 * Battery: network-constrained, 24 h period, flex window lets Android batch
 * it with other work. [doWork] makes one discovery request and one request
 * per missing night, then exits — nothing polls.
 */
class Spo2SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as SplootApplication).container
        container.settingsStore.warmCache()
        container.refreshTailBridgeClient()
        return when (val outcome = container.spo2Sync.sync()) {
            is Spo2SyncCoordinator.Outcome.Unreachable -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        private const val UNIQUE_NAME = "spo2-nightly-sync"

        /** Schedules (idempotently) the daily catch-up. Call from the Application. */
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<Spo2SyncWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                // Run in the first few hours of the window — shortly after a
                // typical wake-up rather than at an arbitrary moment.
                .setInitialDelay(1, TimeUnit.HOURS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        /** One-off immediate run — the Settings "Sync now" button. */
        fun runNow(context: Context) {
            val request = androidx.work.OneTimeWorkRequestBuilder<Spo2SyncWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
