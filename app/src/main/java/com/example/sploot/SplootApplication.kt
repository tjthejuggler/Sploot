package com.example.sploot

import android.app.Application
import com.example.sploot.di.AppContainer
import com.example.sploot.tailbridge.Spo2SyncCoordinator
import com.example.sploot.tailbridge.Spo2SyncWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Application entry: owns the manual-DI [AppContainer] singleton. */
class SplootApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Daily safety net for the Garmin SpO2 catch-up (idempotent).
        runCatching { Spo2SyncWorker.schedule(this) }
            .onFailure { android.util.Log.w(TAG, "spo2 worker schedule failed", it) }
        container.appScope.launch {
            runCatching { container.settingsStore.warmCache() }
                .onFailure { android.util.Log.w(TAG, "settings warmCache failed", it) }
            // Garmin SpO2 (TailBridge): pull last night's curve on app open —
            // one discovery request + one per missing night, never polling.
            // Runs alongside the Polar capture; a bridge that is off or
            // unreachable is a silent no-op retried next open / by the worker.
            runCatching {
                container.refreshTailBridgeClient()
                val outcome = container.spo2Sync.sync()
                val msg = outcome.message()
                if (outcome !is Spo2SyncCoordinator.Outcome.NotConfigured &&
                    outcome !is Spo2SyncCoordinator.Outcome.Disabled
                ) {
                    container.settingsStore.recordSpo2Sync(
                        msg,
                        success = outcome is Spo2SyncCoordinator.Outcome.Synced ||
                            outcome is Spo2SyncCoordinator.Outcome.UpToDate,
                    )
                }
            }.onFailure { android.util.Log.w(TAG, "spo2 app-open sync failed", it) }
            // One-shot migration: re-stage nights still staged by the legacy
            // heuristic engine with the raw-IBI network (2026-11-14). Skips
            // silently when everything is already on the target engine.
            runCatching {
                if (container.restageAll.hasLegacyStagedNights(container.settingsStore.cachedEngineId)) {
                    container.restageAll.restageAll()
                }
            }
            // One-shot migration (2026-12-06): recompute every stored night's
            // summary with gap-aware rMSSD/SDNN. Older summaries were inflated
            // by successive differences spanning artifact-removed beats — the
            // same defect behind the spike at the start of the HRV charts. Raw
            // intervals were always stored verbatim, so this is pure recompute.
            runCatching {
                if (!container.settingsStore.summariesBackfilled.first()) {
                    val n = container.sessionRepo.recomputeLegacySummaries()
                    container.settingsStore.markSummariesBackfilled()
                    android.util.Log.i(TAG, "summary backfill: recomputed $n night(s)")
                }
            }
            runCatching { container.deviceRepo.loadLastKnownDevice() }
            // Automatic morning flow — only when today's night is missing: if a
            // session already exists with today's wake-up date there is nothing
            // to fetch, so we don't even connect to the sensor.
            val today = java.time.LocalDate.now().toString()
            val hasTodayNight = runCatching {
                container.sessionRepo.sessions().any {
                    it.endEpochMs != null &&
                        SleepDates.nightDate(it.startEpochMs, it.endEpochMs).toString() == today
                }
            }.getOrDefault(false)
            if (!hasTodayNight) {
                runCatching { container.morningCapture.maybeAutoCapture() }
            }
        }
    }

    companion object {
        private const val TAG = "SplootApp"
    }
}
