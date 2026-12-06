package com.example.sploot

import com.example.sploot.data.db.DailyBaselineDao
import com.example.sploot.data.db.DailyBaselineEntity
import com.example.sploot.data.db.RawIntervalDao
import com.example.sploot.data.db.RawIntervalEntity
import com.example.sploot.data.db.SessionDao
import com.example.sploot.data.db.SessionEntity
import com.example.sploot.data.db.SleepStages
import com.example.sploot.data.db.SplootDatabase
import com.example.sploot.data.db.StageDao
import com.example.sploot.data.db.StageEntity
import com.example.sploot.data.repo.SessionRepository
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Backfill regression for the 2026-12-06 contiguous-pair rMSSD fix: a night
 * whose stored summary was computed by the legacy math (differences across
 * artifact-removed beats) must be recomputed from its untouched raw interval
 * rows, and its baseline row + recovery score must follow.
 */
class SummaryBackfillTest {

    @Test
    fun `legacy inflated rmssd is recomputed from raw intervals`() = runTest {
        val db = BackfillDb()
        val repo = SessionRepository(db)

        // A night with one beat missing right after sleep onset (the spike
        // signature). Raw rows are stored verbatim — the summary must be
        // derivable from them alone.
        var t = 1_700_000_000_000L
        val rows = ArrayList<RawIntervalEntity>()
        val ibis = intArrayOf(900, 950, 700) + IntArray(400) { 1000 + (it % 5) * 2 }
        for (v in ibis) {
            t += v
            rows += RawIntervalEntity("night", t, v, "PPI", false, true, 0)
        }
        db.intervals.rows += rows
        db.sessions.rows["night"] = SessionEntity(
            id = "night",
            startEpochMs = 1_700_000_000_000L,
            endEpochMs = t,
            deviceId = "polar",
            deviceModel = null,
            source = "SNOOP_IMPORT",
            notes = null,
            sleepSummaryJson = null,
        )
        db.stages.rows += StageEntity("night", 0, SleepStages.LIGHT, emptyList(), "fake")
        val wakeDate = SleepDates.nightDate(1_700_000_000_000L, t).toString()
        // Legacy inflated baseline row (what the old math would have stored).
        db.baselines.rows[wakeDate] = DailyBaselineEntity(wakeDate, 999.0, 60.0, null, null)

        val n = repo.recomputeLegacySummaries()

        assertEquals(1, n)
        val summary = repo.summary("night")!!
        // Legacy: diffs 50 and -250 -> sqrt((2500+62500)/2) = 179 ms.
        // Fixed: the 950->700 pair spans the removed beat and is skipped.
        assertTrue("rmssd ${summary.meanRmssdMs}", summary.meanRmssdMs!! < 30)
        val row = db.baselines.rows[wakeDate]!!
        assertEquals(summary.meanRmssdMs!!, row.nocturnalRmssd, 1e-9)
        assertEquals(summary.lowestRhrBpm!!, row.nocturnalRhrMin, 1e-9)
    }

    @Test
    fun `backfill is idempotent`() = runTest {
        val db = BackfillDb()
        val repo = SessionRepository(db)
        var t = 1_700_000_000_000L
        for (v in IntArray(300) { 1000 + (it % 7) * 3 }) {
            t += v
            db.intervals.rows += RawIntervalEntity("night", t, v, "PPI", false, true, 0)
        }
        db.sessions.rows["night"] = SessionEntity(
            id = "night", startEpochMs = 1_700_000_000_000L, endEpochMs = t,
            deviceId = "polar", deviceModel = null, source = "SNOOP_IMPORT",
            notes = null, sleepSummaryJson = null,
        )
        db.stages.rows += StageEntity("night", 0, SleepStages.LIGHT, emptyList(), "fake")

        val first = repo.recomputeLegacySummaries()
        val once = repo.summary("night")!!.meanRmssdMs
        val second = repo.recomputeLegacySummaries()
        assertEquals(1, first)
        assertEquals(1, second)
        assertEquals(once!!, repo.summary("night")!!.meanRmssdMs!!, 0.0)
    }
}

 private class BackfillSessionDao : SessionDao {
    val rows = linkedMapOf<String, SessionEntity>()
    override suspend fun upsert(session: SessionEntity) { rows[session.id] = session }
    override suspend fun byId(id: String): SessionEntity? = rows[id]
    override suspend fun all(): List<SessionEntity> = rows.values.sortedByDescending { it.startEpochMs }
    override suspend fun complete(id: String, endEpochMs: Long, notes: String?) {
        rows[id] = rows[id]!!.copy(endEpochMs = endEpochMs, notes = notes)
    }
    override suspend fun storeSummary(id: String, summaryJson: String) {
        rows[id] = rows[id]!!.copy(sleepSummaryJson = summaryJson)
    }
    override suspend fun delete(id: String) { rows.remove(id) }
}

 private class BackfillStageDao : StageDao {
    val rows = mutableListOf<StageEntity>()
    override suspend fun insertAll(rows: List<StageEntity>) { this.rows += rows }
    override suspend fun forSession(sessionId: String): List<StageEntity> =
        rows.filter { it.sessionId == sessionId }.sortedBy { it.epochIndex }
    override suspend fun deleteForSession(sessionId: String) { rows.removeAll { it.sessionId == sessionId } }
}

 private class BackfillIntervalDao : RawIntervalDao {
    val rows = mutableListOf<RawIntervalEntity>()
    override suspend fun insertAll(rows: List<RawIntervalEntity>) { this.rows += rows }
    override suspend fun forSession(sessionId: String): List<RawIntervalEntity> =
        rows.filter { it.sessionId == sessionId }.sortedBy { it.timestampMs }
    override suspend fun countForSession(sessionId: String): Int = rows.count { it.sessionId == sessionId }
}

 private class BackfillBaselineDao : DailyBaselineDao {
    val rows = mutableMapOf<String, DailyBaselineEntity>()
    override suspend fun upsert(row: DailyBaselineEntity) { rows[row.date] = row }
    override suspend fun byDate(date: String): DailyBaselineEntity? = rows[date]
    override suspend fun range(fromDate: String, toDate: String): List<DailyBaselineEntity> =
        rows.keys.sorted().filter { it in fromDate..toDate }.map { rows.getValue(it) }
    override suspend fun all(): List<DailyBaselineEntity> = rows.values.sortedBy { it.date }
    override suspend fun delete(date: String) { rows.remove(date) }
}

 private class BackfillDb : SplootDatabase() {
    override fun createInvalidationTracker(): androidx.room.InvalidationTracker =
        throw UnsupportedOperationException("fake db")
    override fun clearAllTables() = Unit
    val sessions = BackfillSessionDao()
    val stages = BackfillStageDao()
    val intervals = BackfillIntervalDao()
    val baselines = BackfillBaselineDao()
    override fun sessionDao(): SessionDao = sessions
    override fun stageDao(): StageDao = stages
    override fun rawIntervalDao(): RawIntervalDao = intervals
    override fun dailyBaselineDao(): DailyBaselineDao = baselines
    override fun epochFeatureDao(): com.example.sploot.data.db.EpochFeatureDao =
        throw UnsupportedOperationException("not used")
    override fun comparisonDao(): com.example.sploot.data.db.ComparisonDao =
        throw UnsupportedOperationException("not used")
    override fun spo2NightDao(): com.example.sploot.data.db.Spo2NightDao =
        throw UnsupportedOperationException("not used")
}
