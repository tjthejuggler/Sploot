package com.example.sploot

import com.example.sploot.data.db.SleepStages
import com.example.sploot.data.repo.IbiPoint
import com.example.sploot.data.repo.StagePoint
import com.example.sploot.data.repo.SummaryCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryCalculatorTest {

    private val t0 = 1_700_000_000_000L

    // 8 epochs of 30 s: W W L L D W W R
    private val stages = listOf(0, 0, 1, 1, 2, 0, 0, 3).mapIndexed { i, s ->
        StagePoint(t0 + i * 30_000L, s)
    }

    /**
     * Builds a physically consistent beat series: each timestamp is the end
     * of its own interval (ts[i] = ts[i-1] + ibi[i]), exactly as Polar offline
     * recordings define them — so every consecutive pair is contiguous.
     */
    private fun beats(vararg ms: Int, start: Long = t0): List<IbiPoint> {
        var t = start
        return ms.map { v -> t += v; IbiPoint(t, v) }
    }

    private val ibis = beats(600, 620, 580, 640, 660, 600)

    @Test
    fun `hypnogram metrics hand computed`() {
        val s = SummaryCalculator.calculate(stages, emptyList())

        // TIB = 8 * 30 s = 4 min; Wake = 4 epochs, Light 2, Deep 1, REM 1
        assertEquals(4.0, s.tibMin, 1e-9)
        assertEquals(2.0, s.tstMin, 1e-9)
        assertEquals(50.0, s.sleepEfficiencyPct, 1e-9)
        // first non-wake epoch is index 2 -> SOL = 1 min
        assertEquals(1.0, s.solMin, 1e-9)
        // wake epochs after onset: indices 5,6 -> 1 min, single episode
        assertEquals(1.0, s.wasoMin, 1e-9)
        assertEquals(1, s.wasoEpisodes)
        assertEquals(2.0, s.wakeMin, 1e-9)
        assertEquals(1.0, s.lightMin, 1e-9)
        assertEquals(0.5, s.deepMin, 1e-9)
        assertEquals(0.5, s.remMin, 1e-9)
        // % of TST = 2 min: wake 100%, light 50%, deep 25%, rem 25%
        assertEquals(100.0, s.wakePct, 1e-9)
        assertEquals(50.0, s.lightPct, 1e-9)
        assertEquals(25.0, s.deepPct, 1e-9)
        assertEquals(25.0, s.remPct, 1e-9)
        assertNull(s.lowestRhrBpm)
        assertNull(s.meanRmssdMs)
    }

    @Test
    fun `rmssd hand computed`() {
        // diffs: 20,-40,60,20,-60 -> mean square = 1920 -> sqrt = 43.817..
        val rmssd = SummaryCalculator.rmssd(ibis)!!
        assertEquals(43.8, rmssd, 0.05)
    }

    @Test
    fun `lowest rhr is highest rolling 5-min mean ibi`() {
        val s = SummaryCalculator.calculate(stages, ibis)
        // best 5-min rolling mean = first 5 samples (600+620+580+640+660)/5 = 620
        // -> 60000/620 = 96.77 bpm -> 96.8 after rounding
        assertEquals(96.8, s.lowestRhrBpm!!, 0.05)
        assertEquals(43.8, s.meanRmssdMs!!, 0.05)
    }

    @Test
    fun `rolling window respects 5 minute span`() {
        // two clusters 10 min apart: slow cluster mean 1000 -> 60 bpm
        val slow = beats(*IntArray(10) { 1000 })
        val fast = beats(*IntArray(10) { 500 }, start = t0 + 600_000L)
        val s = SummaryCalculator.calculate(stages, slow + fast)
        assertEquals(60.0, s.lowestRhrBpm!!, 0.01)
    }

    // ---- contiguous-pair rMSSD (2026-12-06 start-of-night spike fix) ----

    @Test
    fun `successive diffs skip pairs that straddle a removed beat`() {
        // 900, 950, then a beat is REMOVED by the artifact filter, then 700.
        // Spacing 700 -> 1700 ms is two beats of ~850: the 900->700 pair must
        // not count as a successive difference.
        val series = beats(900, 950, 850, 700).filterIndexed { i, _ -> i != 2 }
        val diffs = SummaryCalculator.successiveDiffs(series)
        assertEquals(1, diffs.size)
        assertEquals(50.0, diffs[0], 1e-9)
    }

    @Test
    fun `rmssd does not bridge a gap after a steep onset transition`() {
        // Sleep onset: HR drops fast. One beat removed between 900 and 700 ms.
        val withHole = beats(900, 950, 850, 700).filterIndexed { i, _ -> i != 2 }
        // Legacy behaviour (every neighbour pair) would see diffs 50 and -200
        // -> sqrt((2500 + 40000)/2) = 145.8 ms. Contiguous-only sees 50 ms.
        assertEquals(50.0, SummaryCalculator.rmssd(withHole)!!, 1e-6)
    }

    @Test
    fun `successive diffs skip non-monotonic and duplicate timestamps`() {
        val dup = listOf(IbiPoint(t0, 800), IbiPoint(t0, 810), IbiPoint(t0 + 800, 790))
        val diffs = SummaryCalculator.successiveDiffs(dup)
        // the duplicate-timestamp pair is dropped; 800 -> 790 at exact spacing stays
        assertEquals(1, diffs.size)
        assertEquals(-10.0, diffs[0], 1e-9)
    }

    @Test
    fun `rolling curve emits nothing before the window is full`() {
        // Legacy chart emitted a point after only 3 beats — a "5-min rMSSD"
        // over 2 diffs, which was the spike. 100 steady beats (~100 s) must
        // yield no point at all (window < 2 min), and a full night must have
        // its first point at x >= 2 min.
        val steady = beats(*IntArray(100) { 1000 + (it % 3) * 4 })
        assertTrue(SummaryCalculator.rollingRmssdCurve(steady, t0, 8 * 3600_000L).isEmpty())

        val night = beats(*IntArray(3000) { i -> 1000 + ((i * 7) % 11) * 3 })
        val curve = SummaryCalculator.rollingRmssdCurve(night, t0, 8 * 3600_000L)
        assertTrue(curve.isNotEmpty())
        val firstMs = curve.first().first * 8 * 3600_000L
        assertTrue("first point at ${firstMs / 1000}s", firstMs >= SummaryCalculator.ROLLING_MIN_WINDOW_MS - 1500)
    }

    @Test
    fun `rolling curve clamps a residual ectopic instead of spiking`() {
        // Steady 1000 ms night with one 20% filter let-through at the start
        // (a 1150 ms beat is inside the band and passes the median screen).
        val n = 900
        val vals = IntArray(n) { i -> if (i == 40) 1150 else 1000 + ((i * 5) % 7) - 3 }
        val night = beats(*vals)
        val curve = SummaryCalculator.rollingRmssdCurve(night, t0, 8 * 3600_000L)
        assertTrue(curve.isNotEmpty())
        // Unclamped, the window around beat 40 would be ~sqrt((150²·2 + small)/~300)
        // ≈ 12+ ms; a clean night sits around 4–5 ms. Clamped must stay small.
        val peak = curve.maxOf { it.second }
        assertTrue("peak $peak", peak < 9f)
        // No point may dwarf the night's median — the spike signature.
        val median = curve.map { it.second }.sorted()[curve.size / 2]
        assertTrue("peak $peak vs median $median", peak < 3f * median)
    }

    @Test
    fun `rolling curve ignores a gap in the middle of the night`() {
        // Two clean halves separated by a 10-min sensor-off gap: windows that
        // straddle the gap must not bridge it, so no spike appears there.
        val a = beats(*IntArray(600) { 1000 + ((it * 3) % 9) - 4 })
        val b = beats(*IntArray(600) { 1000 + ((it * 3) % 9) - 4 }, start = a.last().timestampMs + 600_000L)
        val curve = SummaryCalculator.rollingRmssdCurve(a + b, t0, 8 * 3600_000L)
        val beforeGap = curve.filter { it.first * 8 * 3600_000L < 700_000L }.map { it.second }
        val afterGap = curve.filter { it.first * 8 * 3600_000L > 1_600_000L }.map { it.second }
        assertEquals(beforeGap.max(), afterGap.max(), 0.5f)
    }

    @Test
    fun `all wake night`() {
        val s = SummaryCalculator.calculate(
            listOf(StagePoint(t0, SleepStages.WAKE)),
            emptyList(),
        )
        assertEquals(0.5, s.tibMin, 1e-9)
        assertEquals(0.0, s.tstMin, 1e-9)
        assertEquals(0.0, s.sleepEfficiencyPct, 1e-9)
        assertEquals(0.5, s.solMin, 1e-9) // no sleep onset -> whole TIB is latency
        assertEquals(0, s.wasoEpisodes)
    }

    @Test
    fun `empty inputs are safe`() {
        val s = SummaryCalculator.calculate(emptyList(), emptyList())
        assertEquals(0.0, s.tibMin, 1e-9)
        assertNull(s.lowestRhrBpm)
        assertNull(s.meanRmssdMs)
    }
}
