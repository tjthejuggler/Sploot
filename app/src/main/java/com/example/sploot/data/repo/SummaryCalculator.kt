package com.example.sploot.data.repo

import com.example.sploot.data.db.SleepStages
import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One scored 30 s epoch. */
data class StagePoint(val epochStartMs: Long, val stage: Int)

/** One inter-beat interval. */
data class IbiPoint(val timestampMs: Long, val intervalMs: Int)

/**
 * Computed nightly sleep summary. All minutes are rounded to 1 decimal,
 * percentages of TIB (sleep efficiency) or TST (stage breakdown) to 1 decimal.
 */
@Serializable
data class SleepSummary(
    /** Time in bed: total epochs * 30 s. */
    val tibMin: Double,
    /** Total sleep time: non-Wake epochs * 30 s. */
    val tstMin: Double,
    /** Sleep efficiency: TST / TIB * 100. */
    val sleepEfficiencyPct: Double,
    /** Sleep onset latency: epochs from first epoch to first non-Wake epoch. */
    val solMin: Double,
    /** Wake after sleep onset: Wake epochs after first sleep epoch. */
    val wasoMin: Double,
    /** Number of contiguous WASO runs (>= 1 wake epoch) after sleep onset. */
    val wasoEpisodes: Int,
    val wakeMin: Double,
    val lightMin: Double,
    val deepMin: Double,
    val remMin: Double,
    /** Stage minutes as % of TST. */
    val wakePct: Double,
    val lightPct: Double,
    val deepPct: Double,
    val remPct: Double,
    /** Highest 5-minute rolling mean IBI expressed as bpm (resting heart rate). */
    val lowestRhrBpm: Double?,
    /** rMSSD over the night's IBI series (successive-difference RMS, in ms). */
    val meanRmssdMs: Double?,
    /** Lowest instantaneous HR over the night (60 000 / max IBI), bpm. */
    val minHrBpm: Double? = null,
    /** Highest instantaneous HR over the night (60 000 / min IBI), bpm. */
    val maxHrBpm: Double? = null,
    /** Mean HR over the night (beats weighted by their intervals), bpm. */
    val avgHrBpm: Double? = null,
    /** Mean SDNN over the night (ms) — overall HRV magnitude. */
    val avgSdnnMs: Double? = null,
)

/**
 * Pure-Kotlin nightly summary computation — no Android dependencies, fully
 * unit-testable.
 *
 * Definitions used:
 *  - Epochs are 30 s AASM epochs, ordered by [StagePoint.epochStartMs].
 *  - SOL = index of first non-Wake epoch * 30 s (0 if already asleep in epoch 0).
 *  - WASO counts every Wake epoch after the first non-Wake epoch, including
 *    trailing wake (kept simple by design; episodes = contiguous Wake runs).
 *  - "Lowest 5-min RHR": the highest 5-minute rolling mean of IBI (longer
 *    intervals = lower heart rate) converted to bpm via 60000 / meanMs.
 *    Windows slide sample-by-sample over timestamp-ordered IBIs and require
 *    at least [MIN_IBIS_IN_WINDOW] samples.
 *  - rMSSD = sqrt(mean((IBI[i+1] - IBI[i])^2)) over the timestamp-ordered
 *    night series, over **contiguous** beat pairs only (see [successiveDiffs]).
 */
object SummaryCalculator {

    const val EPOCH_MS = 30_000L
    const val RHR_WINDOW_MS = 300_000L
    const val MIN_IBIS_IN_WINDOW = 3
    const val MIN_IBIS_FOR_RMSSD = 3

    /**
     * Two beats are a contiguous pair when the time between them is no longer
     * than [GAP_FACTOR] × the first beat's own interval — i.e. no beat was
     * dropped between them by the artifact filter (or the sensor). A pair
     * spanning a removed beat is NOT a successive difference: its diff mostly
     * encodes the missing beat's duration, which inflated rMSSD at sleep onset
     * (steep HR trend + rejected beats) and produced the giant spike at the
     * start of the nightly HRV charts.
     */
    const val GAP_FACTOR = 1.5

    fun calculate(stages: List<StagePoint>, ibis: List<IbiPoint>): SleepSummary {
        val ordered = stages.sortedBy { it.epochStartMs }
        val tibMin = ordered.size * EPOCH_MS / 60_000.0

        val firstSleepIdx = ordered.indexOfFirst { it.stage != SleepStages.WAKE }
        val solMin = if (ordered.isEmpty() || firstSleepIdx < 0) tibMin
        else firstSleepIdx * EPOCH_MS / 60_000.0

        val stageCount = IntArray(SleepStages.NAMES.size)
        ordered.forEach { if (it.stage in 0..3) stageCount[it.stage]++ }

        val tstMin = (ordered.size - stageCount[SleepStages.WAKE]) * EPOCH_MS / 60_000.0
        val wasoWake = if (firstSleepIdx < 0) 0
        else ordered.drop(firstSleepIdx + 1).count { it.stage == SleepStages.WAKE }
        val wasoEpisodes = if (firstSleepIdx < 0) 0 else countWakeRuns(ordered.drop(firstSleepIdx + 1))

        // Physiological band 300..2000 ms (30..200 bpm) plus a Kubios-style
        // 20% ectopic screen vs the local 5-beat moving median: drops artifact
        // beats that would poison rMSSD/SDNN/lowest-RHR and the HR min/max
        // stats (raw 30/172 bpm extremes on 2026-11-02 were ectopics inside
        // the band).
        val bandIbis = ibis
            .sortedBy { it.timestampMs }
            .filter { it.intervalMs in 300..2000 }
        val ectopicFlags = BooleanArray(bandIbis.size) { false }
        for (i in bandIbis.indices) {
            val w = ((i - 2).coerceAtLeast(0)..(i + 2).coerceAtMost(bandIbis.size - 1))
                .map { bandIbis[it].intervalMs.toDouble() }.sorted()
            val med = if (w.size % 2 == 1) w[w.size / 2] else (w[w.size / 2 - 1] + w[w.size / 2]) / 2
            if (med > 0 && kotlin.math.abs(bandIbis[i].intervalMs - med) > 0.20 * med) {
                ectopicFlags[i] = true
            }
        }
        val cleanIbis = bandIbis.filterIndexed { i, _ -> !ectopicFlags[i] }

        // Instantaneous HR from each beat's own interval.
        val hrValues = cleanIbis.map { 60_000.0 / it.intervalMs }
        val avgHr = if (hrValues.isEmpty()) null
        else hrValues.sum() / hrValues.size // interval-weighted mean HR
        val minHr = hrValues.minOrNull()   // slowest beat
        val maxHr = hrValues.maxOrNull()   // fastest beat

        return SleepSummary(
            tibMin = round1(tibMin),
            tstMin = round1(tstMin),
            sleepEfficiencyPct = if (tibMin > 0) round1(tstMin / tibMin * 100) else 0.0,
            solMin = round1(solMin),
            wasoMin = round1(wasoWake * EPOCH_MS / 60_000.0),
            wasoEpisodes = wasoEpisodes,
            wakeMin = round1(stageCount[SleepStages.WAKE] * EPOCH_MS / 60_000.0),
            lightMin = round1(stageCount[SleepStages.LIGHT] * EPOCH_MS / 60_000.0),
            deepMin = round1(stageCount[SleepStages.DEEP] * EPOCH_MS / 60_000.0),
            remMin = round1(stageCount[SleepStages.REM] * EPOCH_MS / 60_000.0),
            wakePct = pctOfTst(stageCount[SleepStages.WAKE], tstMin),
            lightPct = pctOfTst(stageCount[SleepStages.LIGHT], tstMin),
            deepPct = pctOfTst(stageCount[SleepStages.DEEP], tstMin),
            remPct = pctOfTst(stageCount[SleepStages.REM], tstMin),
            lowestRhrBpm = lowestRhr(cleanIbis)?.let { round1(it) },
            meanRmssdMs = rmssd(cleanIbis)?.let { round1(it) },
            minHrBpm = minHr?.let { round1(it) },
            maxHrBpm = maxHr?.let { round1(it) },
            avgHrBpm = avgHr?.let { round1(it) },
            avgSdnnMs = sdnn(cleanIbis)?.let { round1(it) },
        )
    }

    /**
     * Night SDNN in ms: standard deviation of NN intervals over the whole
     * timestamp-ordered series (classic time-domain HRV), or null if too few.
     */
    fun sdnn(ibis: List<IbiPoint>): Double? {
        if (ibis.size < MIN_IBIS_FOR_RMSSD) return null
        val n = ibis.size
        val mean = ibis.sumOf { it.intervalMs }.toDouble() / n
        var ss = 0.0
        for (b in ibis) {
            val d = b.intervalMs - mean
            ss += d * d
        }
        return sqrt(ss / (n - 1))
    }

    /** rMSSD in ms over timestamp-ordered IBIs, or null if fewer than 3 samples. */
    fun rmssd(ibis: List<IbiPoint>): Double? {
        val diffs = successiveDiffs(ibis)
        if (diffs.isEmpty()) return null
        var sumSq = 0.0
        for (d in diffs) sumSq += d * d
        return sqrt(sumSq / diffs.size)
    }

    /**
     * Successive differences over **contiguous** beat pairs only.
     *
     * [IbiPoint.timestampMs] marks the END of each interval (the R-peak), so
     * for two adjacent beats `b[i].ts - b[i-1].ts == b[i].intervalMs` holds
     * exactly (Polar offline recordings) or to within a few ms (live PPI
     * frames). When the artifact filter removes a beat, the remaining
     * neighbours are one or more beats apart and their difference mostly
     * measures the dropped beat, not autonomic modulation. Those pairs are
     * skipped here. Pairs whose spacing is implausibly short (duplicate or
     * overlapping timestamps) are skipped too.
     *
     * @return diffs in ms (signed), in timestamp order; empty when no pair qualifies.
     */
    fun successiveDiffs(ibis: List<IbiPoint>): DoubleArray {
        if (ibis.size < 2) return DoubleArray(0)
        val out = DoubleArray(ibis.size - 1)
        var n = 0
        var prev: IbiPoint? = null
        for (cur in ibis) {
            val p = prev
            // A beat whose timestamp does not advance (duplicate, clock adjust,
            // bad decode) is dropped outright: it is not a valid tachogram
            // sample and must not serve as either side of a pair.
            if (p != null && cur.timestampMs <= p.timestampMs) continue
            if (p != null) {
                val spacing = (cur.timestampMs - p.timestampMs).toDouble()
                val contiguous = spacing <= GAP_FACTOR * p.intervalMs && spacing >= p.intervalMs / GAP_FACTOR
                if (contiguous) out[n++] = (cur.intervalMs - p.intervalMs).toDouble()
            }
            prev = cur
        }
        return out.copyOf(n)
    }

    /**
     * Rolling rMSSD curve for the nightly HRV chart, in the same units and
     * with the same contiguous-pair rule as [rmssd] so the curve and the
     * headline number agree.
     *
     * Differences between two rolling windows are evaluated over the beats
     * *inside* each window, so a window that straddles a data gap never bridges
     * it. Each point is only emitted once the window has been genuinely full
     * ([minWindowMs] of signal AND at least [minPairs] contiguous pairs): the
     * first seconds of a night would otherwise produce a 2–3 sample "rMSSD"
     * that is orders of magnitude too large, which was the spike at the start
     * of every chart.
     *
     * Per-window robust clamp: single differences larger than
     * [MAX_DIFF_SIGMA] × the window's robust σ (mean |diff| × √(π/2)) are
     * treated as residual ectopics the 20% filter let through and are limited
     * to that bound. rMSSD
     * is a squared statistic, so one 200 ms diff among 300 normal ones would
     * otherwise still dominate the window.
     *
     * @param ibis timestamp-ordered, artifact-filtered beats.
     * @param startMs night start (x = 0).
     * @param totalMs night length for the x fraction.
     * @return (xFraction 0..1, rMSSD ms) points, one per beat once warmed up.
     */
    fun rollingRmssdCurve(
        ibis: List<IbiPoint>,
        startMs: Long,
        totalMs: Long,
        windowMs: Long = RHR_WINDOW_MS,
        minWindowMs: Long = ROLLING_MIN_WINDOW_MS,
        minPairs: Int = ROLLING_MIN_PAIRS,
    ): List<Pair<Float, Float>> {
        if (ibis.size < 3 || totalMs <= 0) return emptyList()
        val out = ArrayList<Pair<Float, Float>>(ibis.size)
        var lo = 0
        var hi = 0
        while (hi < ibis.size) {
            while (ibis[hi].timestampMs - ibis[lo].timestampMs > windowMs) lo++
            val spanOk = ibis[hi].timestampMs - ibis[lo].timestampMs >= minWindowMs
            if (spanOk) {
                var n = 0
                val absDiffs = DoubleArray(hi - lo)
                var prev: IbiPoint? = null
                for (i in lo..hi) {
                    val cur = ibis[i]
                    val p = prev
                    // Same rules as [successiveDiffs]: drop non-advancing
                    // beats entirely; only contiguous pairs contribute.
                    if (p != null && cur.timestampMs <= p.timestampMs) continue
                    if (p != null) {
                        val spacing = (cur.timestampMs - p.timestampMs).toDouble()
                        if (spacing <= GAP_FACTOR * p.intervalMs && spacing >= p.intervalMs / GAP_FACTOR) {
                            absDiffs[n++] = kotlin.math.abs((cur.intervalMs - p.intervalMs).toDouble())
                        }
                    }
                    prev = cur
                }
                if (n >= minPairs) {
                    var absSum = 0.0
                    for (i in 0 until n) absSum += absDiffs[i]
                    // Robust spread proxy: mean |diff| (cheap, no sort) × sqrt(pi/2) ≈ σ.
                    val sigma = (absSum / n) * 1.2533
                    val cap = MAX_DIFF_SIGMA * sigma
                    var clampedSq = 0.0
                    for (i in 0 until n) {
                        val a = if (absDiffs[i] > cap) cap else absDiffs[i]
                        clampedSq += a * a
                    }
                    val frac = ((ibis[hi].timestampMs - startMs).toFloat() / totalMs).coerceIn(0f, 1f)
                    out.add(frac to sqrt(clampedSq / n).toFloat())
                }
            }
            hi++
        }
        return out
    }

    const val ROLLING_MIN_WINDOW_MS = 120_000L
    const val ROLLING_MIN_PAIRS = 30
    const val MAX_DIFF_SIGMA = 4.0

    /**
     * Lowest resting heart rate in bpm: highest 5-min rolling mean IBI
     * (window = [RHR_WINDOW_MS] by timestamp), converted via 60000/mean.
     */
    fun lowestRhr(ibis: List<IbiPoint>): Double? {
        if (ibis.size < MIN_IBIS_IN_WINDOW) return null
        var best = 0.0
        var lo = 0
        var sum = 0L
        for (hi in ibis.indices) {
            sum += ibis[hi].intervalMs
            while (ibis[hi].timestampMs - ibis[lo].timestampMs >= RHR_WINDOW_MS) {
                sum -= ibis[lo].intervalMs
                lo++
            }
            val count = hi - lo + 1
            if (count >= MIN_IBIS_IN_WINDOW) {
                best = max(best, sum.toDouble() / count)
            }
        }
        return if (best <= 0) null else 60_000.0 / best
    }

    private fun countWakeRuns(epochs: List<StagePoint>): Int {
        var runs = 0
        var inRun = false
        for (e in epochs) {
            val wake = e.stage == SleepStages.WAKE
            if (wake && !inRun) runs++
            inRun = wake
        }
        return runs
    }

    private fun pctOfTst(count: Int, tstMin: Double): Double =
        if (tstMin > 0) round1(count * EPOCH_MS / 60_000.0 / tstMin * 100) else 0.0

    private fun round1(v: Double): Double = (v * 10).roundToInt() / 10.0
}
