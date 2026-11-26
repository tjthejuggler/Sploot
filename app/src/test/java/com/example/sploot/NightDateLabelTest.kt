package com.example.sploot

import com.example.sploot.ble.IbiSample
import com.example.sploot.ble.IbiSource
import com.example.sploot.ble.snoop.PolarOfflineRecordingPuller
import com.example.sploot.ble.snoop.nightDateLabel
import com.polar.sdk.api.PolarBleApi.PolarDeviceDataType
import com.polar.sdk.api.model.PolarOfflineRecordingEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The "downloading … night" status must carry the SAME date the diary list
 * shows for that night: the wake-up morning (sleep² convention), never the
 * evening the recording started.
 */
class NightDateLabelTest {

    private lateinit var prevZone: TimeZone
    private lateinit var prevLocale: Locale

    @Before
    fun pinEnvironment() {
        prevZone = TimeZone.getDefault()
        prevLocale = Locale.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneId.of("Asia/Kuala_Lumpur")))
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreEnvironment() {
        TimeZone.setDefault(prevZone)
        Locale.setDefault(prevLocale)
    }

    private fun entry(startMs: Long) = PolarOfflineRecordingEntry(
        "/RAW/251125AA.REC",
        143_000L,
        Date(startMs),
        PolarDeviceDataType.PPI,
    )

    private fun ibi(tsMs: Long) = IbiSample(tsMs, 1000, IbiSource.PPI)

    @Test
    fun `label is the wake-up morning not the recording start`() {
        // 22:30 on Nov 25 → last beat 06:15 on Nov 26 (UTC+8).
        val zone = ZoneId.of("Asia/Kuala_Lumpur")
        val startMs = LocalDate.of(2026, 11, 25).atTime(22, 30).atZone(zone).toInstant().toEpochMilli()
        val endMs = LocalDate.of(2026, 11, 26).atTime(6, 15).atZone(zone).toInstant().toEpochMilli()
        val rec = PolarOfflineRecordingPuller.Recovered(entry(startMs), listOf(ibi(startMs), ibi(endMs)))

        val label = nightDateLabel(rec)

        assertEquals("Thursday, November 26", label)
    }

    @Test
    fun `label falls back to the start date when no samples were decoded`() {
        val zone = ZoneId.of("Asia/Kuala_Lumpur")
        val startMs = LocalDate.of(2026, 11, 25).atTime(22, 30).atZone(zone).toInstant().toEpochMilli()
        val rec = PolarOfflineRecordingPuller.Recovered(entry(startMs), emptyList())

        assertEquals("Wednesday, November 25", nightDateLabel(rec))
    }
}
