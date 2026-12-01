package com.example.sploot

import com.example.sploot.tailbridge.Spo2Night
import com.example.sploot.tailbridge.Spo2Sample
import com.example.sploot.tailbridge.Spo2StatsCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nightly SpO2 statistics: ODI, time below 90 %, median, confidence share. */
class Spo2StatsTest {

    private fun night(vararg values: Int, epochS: Int = 60, start: Long = 0L, confidence: Int = 30): Spo2Night {
        val samples = values.mapIndexed { i, v ->
            Spo2Sample(start + i * epochS * 1000L, v, confidence)
        }
        val t0 = samples.first().epochMs
        val t1 = samples.last().epochMs + epochS * 1000L
        return Spo2Night(
            date = "2026-12-01", startEpochMs = t0, endEpochMs = t1,
            sleepStartEpochMs = t0, sleepEndEpochMs = t1, epochS = epochS,
            avg = values.average(), lowest = values.min(), highest = values.max(), hrAvg = null,
            samples = samples,
        )
    }

    @Test
    fun flatNightHasZeroEventsAndZeroTimeBelow() {
        val s = Spo2StatsCalculator.compute(night(*IntArray(120) { 95 }))
        assertEquals(95.0, s.avg, 1e-9)
        assertEquals(95, s.median)
        assertEquals(0.0, s.timeBelowThresholdPct, 1e-9)
        assertEquals(0, s.events)
        assertEquals(0.0, s.odi, 1e-9)
        assertEquals(2.0, s.hours, 0.02)
        assertEquals(120, s.sampleCount)
        assertEquals(100.0, s.goodConfidencePct, 1e-9)
    }

    @Test
    fun oneDipIsOneEventNotMany() {
        // baseline 96, a 6-minute dip to 88 (≥4 drop), recovery → exactly 1 event
        val v = IntArray(60) { 96 } + IntArray(6) { 88 } + IntArray(54) { 96 }
        val s = Spo2StatsCalculator.compute(night(*v))
        assertEquals(1, s.events)
        assertEquals(88, s.lowest)
        // 6 samples below 90 of 120 → 5 %
        assertEquals(5.0, s.timeBelowThresholdPct, 0.01)
        assertEquals(6.0, s.minutesBelowThreshold, 0.01)
        // 1 event over 2 h → 0.5 /h
        assertEquals(0.5, s.odi, 0.01)
    }

    @Test
    fun shallowDipBelowThresholdIsNotAnOdiEvent() {
        // 94 → 89 is a 5-drop → event; but 91 → 89 is only 2 → below 90 but no ODI event
        val v = intArrayOf(91, 91, 89, 89, 91, 91)
        val s = Spo2StatsCalculator.compute(night(*v))
        assertEquals(0, s.events)
        assertTrue(s.timeBelowThresholdPct > 0)
    }

    @Test
    fun lastNightsRealTraceMatchesGarminsFigures() {
        // The 310-sample trace of the 2026-12-01 night as recorded by the
        // watch (Garmin: avg 94, lowest 83, highest 99). Reconstructed here
        // so the statistics stay anchored to real data.
        val trace = "94 94 93 96 97 97 98 99 98 97 97 97 96 97 96 96 94 92 92 95 94 94 95 95 94 94 95 95 95 94 93 93 95 95 93 92 94 94 93 93 93 94 93 93 92 92 94 94 92 92 93 94 97 97 97 97 97 97 98 98 97 98 98 97 96 96 95 95 96 96 96 96 96 96 96 97 98 97 95 91 91 91 93 94 92 91 91 90 90 92 91 91 92 92 91 93 94 92 91 93 91 90 92 94 94 90 92 91 90 91 93 93 92 93 93 93 94 93 92 92 93 96 94 96 96 97 97 97 97 92 88 88 88 88 90 96 97 91 86 87 83 83 83 84 84 84 86 97 98 96 98 98 97 96 92 91 93 93 94 94 94 94 93 93 94 94 94 94 94 95 94 95 93 95 94 95 96 95 96 93 95 96 96 95 96 96 95 94 95 94 95 97 97 94 96 95 95 96 97 99 97 97 97 98 97 97 96 97 97 95 95 95 95 94 94 96 95 96 97 96 95 95 96 95 95 93 94 95 96 96 92 92 94 91 92 91 93 93 93 93 95 95 95 95 96 96 96 94 94 94 94 95 95 95 95 95 96 96 96 92 90 92 92 93 93 93 93 94 95 95 95 96 96 96 96 95 94 95 95 95 94 94 94 93 94 95 95 95 95 94 93 93 95 96 95 98 94 95 97 97 97 95 92 92 92 92 93 95 96 97"
            .split(" ").map { it.toInt() }.toIntArray()
        val n = night(*trace)
        val s = Spo2StatsCalculator.compute(n)
        assertEquals(310, s.sampleCount)
        assertEquals(83, s.lowest)
        assertEquals(99, s.highest)
        // plain sample mean ≈ Garmin's reported 94.0 (Garmin's own figure is
        // used in production when present; here the fixture has the mean)
        assertEquals(94.0, s.avg, 0.2)
        // median sits above the mean on a night with desaturations (left skew)
        assertEquals(95, s.median)
        // 13 of the 310 one-minute readings are below 90 % → 4.19 % / ~13 min
        assertEquals(13.0, s.sampleCount * s.timeBelowThresholdPct / 100.0, 0.01)
        assertEquals(13.0, s.minutesBelowThreshold, 0.01)
        // a night with 83 % dips must register desaturations
        assertTrue("events=${s.events}", s.events >= 3)
        assertTrue("odi=${s.odi}", s.odi > 1.0)
    }

    @Test
    fun overlapsMatchesTheSessionWindow() {
        // an 8 h night: 480 one-minute samples starting at t0
        val t0 = 1_796_051_340_000L
        val n = night(*IntArray(480) { 94 }, start = t0)
        // a session inside the night overlaps
        assertTrue(Spo2StatsCalculator.overlaps(n, t0 + 600_000, t0 + 3_600_000))
        // a session the next afternoon does not
        assertFalse(Spo2StatsCalculator.overlaps(n, t0 + 20 * 3_600_000L, t0 + 21 * 3_600_000L))
        // a session that starts before the night but runs into it overlaps
        assertTrue(Spo2StatsCalculator.overlaps(n, t0 - 3_600_000L, t0 + 3_600_000L))
    }

    @Test
    fun lowConfidenceReadingsAreCountedSeparately() {
        val samples = listOf(
            Spo2Sample(0, 95, 5), Spo2Sample(60_000, 95, 50), Spo2Sample(120_000, 95, 0),
        )
        val n = Spo2Night("d", 0, 180_000, 0, 180_000, 60, 95.0, 95, 95, null, samples)
        val s = Spo2StatsCalculator.compute(n)
        assertEquals(33.33, s.goodConfidencePct, 0.1)
    }
}
