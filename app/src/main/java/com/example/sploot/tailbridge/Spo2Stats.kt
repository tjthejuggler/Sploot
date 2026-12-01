package com.example.sploot.tailbridge

import kotlin.math.abs

/**
 * Derived statistics for one night's SpO2 curve — the numbers shown under
 * the chart. Pure functions over [Spo2Night] so they are trivially testable.
 */
data class Spo2Stats(
    /** Mean saturation over all valid samples, %. */
    val avg: Double,
    /** Lowest single reading, %. */
    val lowest: Int,
    /** Highest single reading, %. */
    val highest: Int,
    /** Median sample, % — robust to a few outlier readings. */
    val median: Int,
    /** Share of the recorded time spent below [Spo2Stats.THRESHOLD] %. */
    val timeBelowThresholdPct: Double,
    /** Minutes spent below the threshold (sample-count × epoch). */
    val minutesBelowThreshold: Double,
    /**
     * Oxygen Desaturation Index — dips of ≥ [Spo2Stats.ODI_DROP] % below the
     * preceding baseline, per hour of recording. The standard ODI-4/ODI-3
     * definition, which is what a sleep clinic reports for pulse oximetry.
     */
    val odi: Double,
    /** Number of desaturation events counted for [odi]. */
    val events: Int,
    /** Recorded duration, hours (first → last sample). */
    val hours: Double,
    /** Samples actually plotted; the series may have gaps where the watch did not read. */
    val sampleCount: Int,
    /** Share of samples with Garmin readingConfidence ≥ [Spo2Stats.GOOD_CONFIDENCE]. */
    val goodConfidencePct: Double,
) {
    companion object {
        /** Clinical "low" line for nocturnal oximetry (SpO2 < 90 %). */
        const val THRESHOLD = 90

        /** A desaturation event = drop of at least this many %. */
        const val ODI_DROP = 4

        /** Garmin readingConfidence at/above which a reading is considered solid. */
        const val GOOD_CONFIDENCE = 20
    }
}

object Spo2StatsCalculator {

    /**
     * Computes the nightly statistics. A night whose samples are all
     * identical (or nearly) still yields sane zeroes rather than NaN.
     */
    fun compute(night: Spo2Night): Spo2Stats {
        val samples = night.samples.filter { it.spo2 in 0..100 }
        if (samples.isEmpty()) {
            return Spo2Stats(0.0, 0, 0, 0, 0.0, 0.0, 0.0, 0, 0.0, 0, 0.0)
        }
        val values = samples.map { it.spo2 }
        val sorted = values.sorted()
        val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2

        val below = samples.count { it.spo2 < Spo2Stats.THRESHOLD }
        val hours = (night.durationMs / 3_600_000.0).coerceAtLeast(0.0)
        // A desaturation event: a reading at least ODI_DROP below the running
        // "baseline" (the max seen since the last event). After an event, the
        // baseline only resets once the saturation has recovered to within
        // ODI_DROP-1 of it, so one long dip is one event, not many.
        var baseline = values.first()
        var events = 0
        var inEvent = false
        for (v in values) {
            if (!inEvent) {
                if (v > baseline) baseline = v
                if (baseline - v >= Spo2Stats.ODI_DROP) {
                    events++
                    inEvent = true
                }
            } else if (v >= baseline - (Spo2Stats.ODI_DROP - 1)) {
                inEvent = false
                baseline = v
            }
        }
        val odi = if (hours > 0.0) events / hours else 0.0
        val minutesBelow = below * night.epochS / 60.0
        val good = samples.count { (it.confidence ?: 0) >= Spo2Stats.GOOD_CONFIDENCE }

        return Spo2Stats(
            avg = night.avg.takeIf { it > 0.0 } ?: values.average(),
            lowest = night.lowest.takeIf { it > 0 } ?: (values.minOrNull() ?: 0),
            highest = night.highest.takeIf { it > 0 } ?: (values.maxOrNull() ?: 0),
            median = median,
            timeBelowThresholdPct = below * 100.0 / samples.size,
            minutesBelowThreshold = minutesBelow,
            odi = odi,
            events = events,
            hours = hours,
            sampleCount = samples.size,
            goodConfidencePct = good * 100.0 / samples.size,
        )
    }

    /**
     * True when [night] covers the given wall-clock window: the Garmin sleep
     * pulse-ox recording is anchored to the sleep the user woke from, so the
     * curve should overlap the Sploot session's own time range. Used to avoid
     * attaching a curve to the wrong night when dates are ambiguous
     * (e.g. a nap session on the same wake-up date).
     */
    fun overlaps(night: Spo2Night, startMs: Long, endMs: Long): Boolean {
        if (endMs <= startMs) return abs(night.startEpochMs - startMs) <= 12 * 3_600_000L
        return night.startEpochMs < endMs && night.endEpochMs > startMs
    }
}
