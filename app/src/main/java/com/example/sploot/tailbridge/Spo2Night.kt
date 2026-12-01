package com.example.sploot.tailbridge

import com.example.sploot.data.db.Spo2NightEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * One Garmin overnight SpO2 sample: wall-clock time (UTC epoch ms), the
 * saturation reading in percent, and Garmin's readingConfidence (higher is
 * better; null when Garmin did not report one).
 */
data class Spo2Sample(val epochMs: Long, val spo2: Int, val confidence: Int?)

/** A parsed overnight SpO2 curve — what the chart and stats consume. */
data class Spo2Night(
    /** Wake-up morning, ISO local date (same date as the Sploot session it belongs to). */
    val date: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val sleepStartEpochMs: Long?,
    val sleepEndEpochMs: Long?,
    val epochS: Int,
    val avg: Double,
    val lowest: Int,
    val highest: Int,
    val hrAvg: Double?,
    val samples: List<Spo2Sample>,
) {
    val durationMs: Long get() = (endEpochMs - startEpochMs).coerceAtLeast(0L)
}

/**
 * Parses the TailBridge `/api/v1/spo2/night` JSON into a [Spo2Night], and
 * converts to/from the Room row. Kept free of Android types so the JVM unit
 * tests cover exactly the production code path.
 *
 * Wire shape (served by both the Garmin proxy :8000 and the bridge :8001):
 * ```
 * { "date": "2026-12-01", "start_epoch_ms": 1796051340000, "end_epoch_ms": ...,
 *   "epoch_s": 60, "avg": 94.0, "lowest": 83.0, "highest": 99.0, "hr_avg": 46.0,
 *   "sleep_start_epoch_ms": ..., "sleep_end_epoch_ms": ...,
 *   "samples": [[1796051340000, 94, 20], [1796051400000, 94, 22], ...] }
 * ```
 */
object Spo2NightParser {

    /**
     * @throws Spo2ParseException when the payload is not a usable night. A
     *   night with no samples is an error on purpose: the caller must not
     *   store an empty curve, otherwise the night would be considered
     *   "synced" and never retried once Garmin has the data.
     */
    fun parse(payload: String): Spo2Night {
        val root = try {
            json.parseToJsonElement(payload).jsonObject
        } catch (e: Exception) {
            throw Spo2ParseException("not JSON: ${e.message}")
        }

        fun dbl(key: String): Double? = (root[key] as? JsonPrimitive)?.doubleOrNull
        fun lng(key: String): Long? = (root[key] as? JsonPrimitive)?.longOrNull
        fun int(key: String): Int? = dbl(key)?.let { Math.round(it).toInt() }

        val start = lng("start_epoch_ms") ?: throw Spo2ParseException("missing start_epoch_ms")
        val end = lng("end_epoch_ms") ?: throw Spo2ParseException("missing end_epoch_ms")
        val samples = (root["samples"] as? JsonArray)
            ?.mapNotNull { (it as? JsonArray)?.let(::sample) }
            ?.sortedBy { it.epochMs }
            ?: throw Spo2ParseException("missing samples")
        if (samples.isEmpty()) throw Spo2ParseException("no samples")

        val values = samples.map { it.spo2 }
        return Spo2Night(
            date = (root["date"] as? JsonPrimitive)?.contentOrNull?.take(10) ?: "",
            startEpochMs = start,
            endEpochMs = end,
            sleepStartEpochMs = lng("sleep_start_epoch_ms"),
            sleepEndEpochMs = lng("sleep_end_epoch_ms"),
            epochS = int("epoch_s") ?: 60,
            avg = dbl("avg") ?: values.average(),
            lowest = int("lowest") ?: (values.minOrNull() ?: 0),
            highest = int("highest") ?: (values.maxOrNull() ?: 0),
            hrAvg = dbl("hr_avg"),
            samples = samples,
        )
    }

    /** `[epochMs, spo2, confidence?]` → [Spo2Sample]; null for malformed rows. */
    private fun sample(row: JsonArray): Spo2Sample? {
        if (row.size < 2) return null
        val ts = (row[0] as? JsonPrimitive)?.longOrNull ?: return null
        val v = (row[1] as? JsonPrimitive)?.doubleOrNull?.let { Math.round(it).toInt() } ?: return null
        if (v !in 0..100) return null
        val c = (row.getOrNull(2) as? JsonPrimitive)?.takeUnless { it is JsonNull }?.intOrNull
        return Spo2Sample(ts, v, c)
    }

    // ---- Room row conversion ----

    fun toEntity(night: Spo2Night, fetchedAtEpochMs: Long): Spo2NightEntity = Spo2NightEntity(
        date = night.date,
        startEpochMs = night.startEpochMs,
        endEpochMs = night.endEpochMs,
        sleepStartEpochMs = night.sleepStartEpochMs,
        sleepEndEpochMs = night.sleepEndEpochMs,
        epochS = night.epochS,
        avg = night.avg,
        lowest = night.lowest,
        highest = night.highest,
        hrAvg = night.hrAvg,
        samplesJson = encodeSamples(night.samples),
        fetchedAtEpochMs = fetchedAtEpochMs,
    )

    fun fromEntity(e: Spo2NightEntity): Spo2Night? {
        val samples = decodeSamples(e.samplesJson)
        if (samples.isEmpty()) return null
        return Spo2Night(
            date = e.date,
            startEpochMs = e.startEpochMs,
            endEpochMs = e.endEpochMs,
            sleepStartEpochMs = e.sleepStartEpochMs,
            sleepEndEpochMs = e.sleepEndEpochMs,
            epochS = e.epochS,
            avg = e.avg,
            lowest = e.lowest,
            highest = e.highest,
            hrAvg = e.hrAvg,
            samples = samples,
        )
    }

    /** Compact `[[ms, spo2, conf], ...]`; confidence omitted when null to save space. */
    internal fun encodeSamples(samples: List<Spo2Sample>): String {
        val sb = StringBuilder(samples.size * 16)
        sb.append('[')
        samples.forEachIndexed { i, s ->
            if (i > 0) sb.append(',')
            sb.append('[').append(s.epochMs).append(',').append(s.spo2)
            s.confidence?.let { sb.append(',').append(it) }
            sb.append(']')
        }
        sb.append(']')
        return sb.toString()
    }

    internal fun decodeSamples(jsonText: String): List<Spo2Sample> = try {
        (json.parseToJsonElement(jsonText) as? JsonArray)
            ?.mapNotNull { (it as? JsonArray)?.let(::sample) }
            ?.sortedBy { it.epochMs }
            ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
}

/** Thrown when a `/api/v1/spo2/night` payload cannot be turned into a curve. */
class Spo2ParseException(message: String) : Exception(message)
