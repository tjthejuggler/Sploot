package com.example.sploot.tailbridge

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Minimal HTTP client for the TailBridge — deliberately no OkHttp/Retrofit
 * dependency: two GET endpoints with one header, a few KB of JSON, a handful
 * of calls per night. Uses [HttpURLConnection] on whatever thread the caller
 * chose (the sync coordinator runs it on Dispatchers.IO).
 *
 * Both TailBridge servers expose the SpO2 routes with identical shapes and
 * share the `X-App-Auth` secret:
 *   • Garmin proxy  — port 8000  (`/api/v1/spo2/night`, `/api/v1/spo2/nights`)
 *   • Tail bridge   — port 8001  (same paths)
 * so the configured base URL may point at either.
 */
class TailBridgeClient(
    baseUrl: String,
    apiKey: String,
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 15_000,
) {
    /** Normalised base, e.g. "http://twain:8000" — no trailing slash. */
    private val base: String = baseUrl.trim().trimEnd('/')

    /** Trimmed secret — a stray leading/trailing space would otherwise be a confusing 403. */
    private val apiKey: String = apiKey.trim()

    val isConfigured: Boolean get() = base.isNotEmpty() && apiKey.isNotBlank()

    init {
        require(base.isEmpty() || base.startsWith("http://") || base.startsWith("https://")) {
            "TailBridge URL must start with http:// or https://"
        }
    }

    sealed class NightResult {
        data class Found(val night: Spo2Night) : NightResult()
        /** Bridge answered but has no curve for that night (404). */
        data object NotFound : NightResult()
        /** Wrong/missing key — fix in Settings; retrying will not help. */
        data object Unauthorized : NightResult()
        /** Bridge unreachable / not configured / server error — retry later. */
        data class Unavailable(val reason: String) : NightResult()
        /** Bridge answered with a payload we could not use. */
        data class BadPayload(val reason: String) : NightResult()
    }

    sealed class NightsResult {
        data class Found(val dates: List<String>) : NightsResult()
        data object Unauthorized : NightsResult()
        data class Unavailable(val reason: String) : NightsResult()
    }

    /** GET /api/v1/spo2/night?date=YYYY-MM-DD */
    fun fetchNight(date: String): NightResult {
        if (!isConfigured) return NightResult.Unavailable("TailBridge not configured")
        val (code, body) = try {
            get("/api/v1/spo2/night?date=$date")
        } catch (e: IOException) {
            return NightResult.Unavailable(e.message ?: e.javaClass.simpleName)
        }
        return when (code) {
            200 -> try {
                NightResult.Found(Spo2NightParser.parse(body))
            } catch (e: Spo2ParseException) {
                NightResult.BadPayload(e.message ?: "bad payload")
            }
            404 -> NightResult.NotFound
            401, 403 -> NightResult.Unauthorized
            else -> NightResult.Unavailable("HTTP $code")
        }
    }

    /**
     * GET /api/v1/spo2/nights?start_date=&end_date= — which nights in the
     * inclusive window carry a curve. Cheap: summaries only, no samples.
     */
    fun listNights(startDate: String, endDate: String): NightsResult {
        if (!isConfigured) return NightsResult.Unavailable("TailBridge not configured")
        val (code, body) = try {
            get("/api/v1/spo2/nights?start_date=$startDate&end_date=$endDate")
        } catch (e: IOException) {
            return NightsResult.Unavailable(e.message ?: e.javaClass.simpleName)
        }
        return when (code) {
            200 -> try {
                val root = Json.parseToJsonElement(body).jsonObject
                val dates = (root["nights"] as? JsonArray)?.mapNotNull { n ->
                    (n as? JsonObject)?.get("date")?.let { (it as? JsonPrimitive)?.contentOrNull }
                } ?: emptyList()
                NightsResult.Found(dates)
            } catch (e: Exception) {
                NightsResult.Unavailable("bad nights payload: ${e.message}")
            }
            401, 403 -> NightsResult.Unauthorized
            else -> NightsResult.Unavailable("HTTP $code")
        }
    }

    /** Quick reachability + auth probe for the Settings "Test connection" button. */
    fun probe(): String {
        if (!isConfigured) return "Enter the server URL and API key first."
        return try {
            val (code, _) = get("/api/v1/spo2/nights")
            when (code) {
                200 -> "Connected — bridge reachable, key accepted."
                401, 403 -> "Reached the bridge but the API key was rejected."
                404 -> "Reached a server, but it has no SpO2 routes (old TailBridge?)."
                else -> "Unexpected response: HTTP $code"
            }
        } catch (e: IOException) {
            "Could not reach the bridge: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    // ---- plumbing ----

    private fun get(path: String): Pair<Int, String> {
        val conn = URL(base + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("X-App-Auth", apiKey)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Connection", "close")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to body
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** Default look-back (days) when discovering nights to catch up on. */
        const val CATCHUP_DAYS: Long = 14
    }
}
