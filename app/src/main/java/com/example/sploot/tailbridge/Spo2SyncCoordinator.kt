package com.example.sploot.tailbridge

import com.example.sploot.di.SettingsStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pulls Garmin overnight SpO2 curves from the TailBridge into the local DB.
 *
 * Design rules (battery + offline tolerance):
 *  * **Pull-only, never poll.** Runs when the app opens and once a day from
 *    a WorkManager job; each run makes ONE discovery request plus ONE request
 *    per night that is actually missing — a night already stored is never
 *    fetched again.
 *  * **Catches up automatically.** Discovery asks the bridge which nights in
 *    the last [TailBridgeClient.CATCHUP_DAYS] carry a curve; any that are not
 *    stored locally are fetched. So a week away from the laptop/VPS heals in
 *    one run with no user action.
 *  * **A night Garmin doesn't have yet is not an error.** The watch syncs on
 *    its own schedule; if the bridge says 404 for last night the night is
 *    simply left missing and the next run picks it up. To avoid re-asking
 *    every app-open we remember the 404 per day and skip re-querying that
 *    date for a few hours.
 *  * **Unreachable bridge is silent.** Nothing is surfaced beyond a one-line
 *    status in Settings; the next run just tries again.
 */
class Spo2SyncCoordinator(
    private val clientProvider: () -> TailBridgeClient?,
    private val repo: Spo2Repository,
    private val settings: SettingsStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    sealed class Outcome {
        data class Synced(val fetched: List<String>) : Outcome() {
            override fun message() = if (fetched.size == 1) {
                "Synced ${fetched.first()}'s SpO2 night"
            } else {
                "Synced ${fetched.size} SpO2 nights (${fetched.first()}…${fetched.last()})"
            }
        }
        data object UpToDate : Outcome() {
            override fun message() = "SpO2 nights are up to date"
        }
        data object NotConfigured : Outcome() {
            override fun message() = "TailBridge not configured"
        }
        data object Disabled : Outcome() {
            override fun message() = "SpO2 auto-sync is off"
        }
        data object Unauthorized : Outcome() {
            override fun message() = "TailBridge rejected the API key — check Settings"
        }
        data class Unreachable(val reason: String) : Outcome() {
            override fun message() = "TailBridge unreachable — will retry later ($reason)"
        }
        abstract fun message(): String
    }

    private val mutex = Mutex()

    /** Per-date epoch ms of the last "bridge has nothing for this night" answer. */
    private val notFoundCache = HashMap<String, Long>()

    /**
     * Runs one sync. [force] bypasses the "nothing new" short-circuit so a
     * Settings "Sync now" always contacts the bridge.
     */
    suspend fun sync(force: Boolean = false): Outcome {
        if (!mutex.tryLock()) return Outcome.UpToDate // a sync is already in flight
        try {
            val client = clientProvider() ?: return Outcome.NotConfigured
            if (!client.isConfigured) return Outcome.NotConfigured
            if (!force && !settings.spo2AutoSync.first()) return Outcome.Disabled
            return withContext(Dispatchers.IO) { syncLocked(client, force) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Outcome.Unreachable(e.message ?: e.javaClass.simpleName)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun syncLocked(client: TailBridgeClient, force: Boolean): Outcome {
        val today = LocalDate.now()
        val start = today.minusDays(TailBridgeClient.CATCHUP_DAYS - 1)

        // 1. What does the bridge have?
        val available = when (val r = client.listNights(start.toString(), today.toString())) {
            is TailBridgeClient.NightsResult.Found -> r.dates
            TailBridgeClient.NightsResult.Unauthorized -> return Outcome.Unauthorized
            is TailBridgeClient.NightsResult.Unavailable -> return Outcome.Unreachable(r.reason)
        }
        if (available.isEmpty()) return Outcome.UpToDate

        // 2. Which of those are we missing?
        val have = repo.dates()
        val missing = available.filter { it !in have }.sorted()
        if (missing.isEmpty()) return Outcome.UpToDate

        // 3. Fetch only the missing ones, skipping dates the bridge just told
        //    us it has nothing for (unless forced).
        val now = clock()
        val fetched = ArrayList<String>()
        var unreachable: String? = null
        for (date in missing) {
            if (!force && notFoundCache[date]?.let { now - it < NOT_FOUND_RETRY_MS } == true) continue
            when (val r = client.fetchNight(date)) {
                is TailBridgeClient.NightResult.Found -> {
                    repo.upsert(r.night, now)
                    notFoundCache.remove(date)
                    fetched += date
                }
                TailBridgeClient.NightResult.NotFound -> notFoundCache[date] = now
                TailBridgeClient.NightResult.Unauthorized -> return Outcome.Unauthorized
                is TailBridgeClient.NightResult.Unavailable -> {
                    unreachable = r.reason
                    break // bridge went away mid-run: stop, retry next time
                }
                is TailBridgeClient.NightResult.BadPayload -> notFoundCache[date] = now
            }
        }
        return when {
            fetched.isNotEmpty() -> Outcome.Synced(fetched)
            unreachable != null -> Outcome.Unreachable(unreachable)
            else -> Outcome.UpToDate
        }
    }

    /** Fetch a single night (used when a night's detail page is open and its curve is missing). */
    suspend fun fetchNight(date: String): Spo2Night? {
        val client = clientProvider() ?: return null
        if (!client.isConfigured) return null
        return try {
            when (val r = withContext(Dispatchers.IO) { client.fetchNight(date) }) {
                is TailBridgeClient.NightResult.Found -> {
                    repo.upsert(r.night, clock())
                    r.night
                }
                else -> null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** How long a "no curve for that night" answer is trusted before re-asking. */
        const val NOT_FOUND_RETRY_MS: Long = 3 * 60 * 60 * 1000L // 3 h

        fun todayLabel(): String = LocalDate.now().toString()

        fun formatSyncTime(epochMs: Long): String? = epochMs.takeIf { it > 0 }?.let {
            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        }
    }
}
