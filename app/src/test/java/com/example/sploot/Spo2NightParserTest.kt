package com.example.sploot

import com.example.sploot.data.db.Spo2NightEntity
import com.example.sploot.tailbridge.Spo2NightParser
import com.example.sploot.tailbridge.Spo2ParseException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parser for the TailBridge `/api/v1/spo2/night` payload — exercised against
 * the exact shape the bridge serves (verified live against the real server).
 */
class Spo2NightParserTest {

    // Compact copy of a real response (values from the 2026-12-01 night).
    private val realPayload = """
        {"date":"2026-12-01","start_epoch_ms":1796051340000,"end_epoch_ms":1796079360000,
         "epoch_s":60,"avg":94.0,"lowest":83.0,"highest":99.0,"hr_avg":46.0,
         "sleep_start_epoch_ms":1796051340000,"sleep_end_epoch_ms":1796079360000,
         "samples":[[1796051340000,94,20],[1796051400000,94,22],[1796051460000,93,17],
                    [1796051520000,96,null],[1796051580000,97,29]]}
    """.trimIndent()

    @Test
    fun parsesTheRealBridgeShape() {
        val n = Spo2NightParser.parse(realPayload)
        assertEquals("2026-12-01", n.date)
        assertEquals(1796051340000L, n.startEpochMs)
        assertEquals(1796079360000L, n.endEpochMs)
        assertEquals(60, n.epochS)
        assertEquals(94.0, n.avg, 1e-9)
        assertEquals(83, n.lowest)
        assertEquals(99, n.highest)
        assertEquals(46.0, n.hrAvg!!, 1e-9)
        assertEquals(1796051340000L, n.sleepStartEpochMs)
        assertEquals(5, n.samples.size)
        assertEquals(20, n.samples[0].confidence)
        assertNull("null confidence must survive as null", n.samples[3].confidence)
    }

    @Test
    fun samplesAreSortedByTimeEvenIfServedOutOfOrder() {
        val p = """{"date":"2026-12-01","start_epoch_ms":1,"end_epoch_ms":3,
            "samples":[[3000,95,10],[1000,94,10],[2000,93,10]]}"""
        val n = Spo2NightParser.parse(p)
        assertEquals(listOf(1000L, 2000L, 3000L), n.samples.map { it.epochMs })
        // summary fields fall back to the series when absent
        assertEquals(94.0, n.avg, 1e-9)
        assertEquals(93, n.lowest)
        assertEquals(95, n.highest)
    }

    @Test
    fun malformedRowsAreDroppedButNightStillParses() {
        val p = """{"date":"2026-12-01","start_epoch_ms":1,"end_epoch_ms":2,
            "samples":[[1000,94,10],"foo",[2000,"x"],[3000,150],[4000,96,5]]}"""
        val n = Spo2NightParser.parse(p)
        assertEquals(2, n.samples.size)   // 94 and 96 only (150 is out of 0..100)
        assertEquals(listOf(94, 96), n.samples.map { it.spo2 })
    }

    @Test(expected = Spo2ParseException::class)
    fun emptySamplesIsAnErrorSoTheNightIsRetried() {
        Spo2NightParser.parse("""{"date":"2026-12-01","start_epoch_ms":1,"end_epoch_ms":2,"samples":[]}""")
    }

    @Test(expected = Spo2ParseException::class)
    fun notJsonIsAnError() {
        Spo2NightParser.parse("<html>404 page not found</html>")
    }

    @Test(expected = Spo2ParseException::class)
    fun missingStartIsAnError() {
        Spo2NightParser.parse("""{"date":"2026-12-01","samples":[[1,94]]}""")
    }

    @Test
    fun entityRoundTripIsLossless() {
        val n = Spo2NightParser.parse(realPayload)
        val e: Spo2NightEntity = Spo2NightParser.toEntity(n, fetchedAtEpochMs = 1234567L)
        assertEquals("2026-12-01", e.date)
        assertEquals(1234567L, e.fetchedAtEpochMs)
        val back = Spo2NightParser.fromEntity(e)
        assertNotNull(back)
        assertEquals(n, back)
    }

    @Test
    fun encodedSamplesAreCompact() {
        val n = Spo2NightParser.parse(realPayload)
        val e = Spo2NightParser.toEntity(n, 0L)
        // 5 samples × ~16 chars; no quotes/keys — tiny compared with a JSON object per sample
        assertTrue("encoded size ${e.samplesJson.length}", e.samplesJson.length < 120)
        assertTrue(e.samplesJson.startsWith("[[1796051340000,94,20],"))
    }
}
