package com.example.sploot.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.example.sploot.R
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.sploot.data.db.SleepStages
import com.example.sploot.data.repo.IbiPoint
import com.example.sploot.data.repo.SleepSummary
import com.example.sploot.di.AppContainer
import com.example.sploot.SleepDates
import com.example.sploot.ui.components.HypnogramChart
import com.example.sploot.ui.components.NightCard
import com.example.sploot.ui.components.QuietMetric
import com.example.sploot.ui.components.ScoreRing
import com.example.sploot.ui.components.SectionTitle
import com.example.sploot.ui.components.SimpleLineChart
import com.example.sploot.ui.components.StageDurationGrid
import com.example.sploot.ui.components.StageLegend
import com.example.sploot.ui.components.formatEpochClock
import com.example.sploot.tailbridge.Spo2Night
import com.example.sploot.tailbridge.Spo2Stats
import com.example.sploot.tailbridge.Spo2StatsCalculator
import com.example.sploot.ui.components.Spo2Chart
import com.example.sploot.ui.theme.HrCurve
import com.example.sploot.ui.theme.RmssdCurve
import com.example.sploot.ui.theme.stageColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Night detail (Sleep2 day-detail style): header metrics, "Sleep phases"
 * hypnogram card with stage stats, and a "Heart rate" card with the nocturnal
 * HR curve (mean line) plus the 5-min rMSSD curve.
 */
class NightDetailViewModel(private val container: AppContainer) : ViewModel() {

    data class Ui(
        val sessionId: String? = null,
        val startMs: Long = 0,
        val endMs: Long? = null,
        val stages: List<Int> = emptyList(),
        val summary: SleepSummary? = null,
        val hrPoints: List<Pair<Float, Float>> = emptyList(),
        val rmssdPoints: List<Pair<Float, Float>> = emptyList(),
        val avgHr: Double? = null,
        val lowestHr: Double? = null,
        /** Garmin overnight pulse-ox curve for this night's wake-up date, if synced. */
        val spo2: Spo2Night? = null,
        val spo2Stats: Spo2Stats? = null,
        /** True while a one-off fetch for this night's curve is in flight. */
        val spo2Loading: Boolean = false,
    )

    /** Per-session UI state so pager pages can load without clobbering each other. */
    private val _uis = MutableStateFlow<Map<String, Ui>>(emptyMap())
    val uis = _uis.asStateFlow()

    /** All stored nights (newest first) — the day-swipe pager order. */
    private val _nightIds = MutableStateFlow<List<String>>(emptyList())
    val nightIds = _nightIds.asStateFlow()

    init {
        viewModelScope.launch {
            _nightIds.value = container.sessionRepo.sessions()
                .filter { it.endEpochMs != null }
                .sortedByDescending { it.startEpochMs }
                .map { it.id }
        }
    }

    fun load(sessionId: String) {
        viewModelScope.launch {
            val repo = container.sessionRepo
            val session = repo.session(sessionId) ?: return@launch
            val stageRows = repo.hypnogram(sessionId)
            val intervals = repo.intervals(sessionId)
            val summary = repo.summary(sessionId)

            // per-epoch mean HR curve (Sleep2-like nightly HR line)
            val epochMs = 30_000L
            val start = session.startEpochMs
            val hrByEpoch = DoubleArray(stageRows.size.coerceAtLeast(1))
            val cnt = IntArray(stageRows.size.coerceAtLeast(1))
            val ibis = cleanForCharts(intervals).sortedBy { it.timestampMs }
            ibis.forEach {
                val idx = ((it.timestampMs - start) / epochMs).toInt()
                if (idx in hrByEpoch.indices) {
                    hrByEpoch[idx] += 60_000.0 / it.intervalMs
                    cnt[idx]++
                }
            }
            val hrPoints = hrByEpoch.indices.mapNotNull { i ->
                if (cnt[i] > 0) i.toFloat() / hrByEpoch.size.coerceAtLeast(1) to (hrByEpoch[i] / cnt[i]).toFloat() else null
            }

            // rolling 5-min rMSSD
            val rmssdPoints = rollingRmssd(ibis, start, stageRows.size * epochMs)

            _uis.value = _uis.value + (sessionId to Ui(
                sessionId = sessionId,
                startMs = start,
                endMs = session.endEpochMs,
                stages = stageRows.map { it.stage },
                summary = summary,
                hrPoints = hrPoints,
                rmssdPoints = rmssdPoints,
                avgHr = hrPoints.map { it.second }.average().takeIf { hrPoints.isNotEmpty() },
                lowestHr = hrPoints.minByOrNull { it.second }?.second?.toDouble(),
                spo2 = null,
            ))

            // Garmin SpO2 curve for this night. Keyed by the wake-up date
            // (same convention as Garmin's own attribution), and only
            // attached when it actually overlaps the session in time so a
            // nap on the same morning does not adopt the night's curve.
            val date = SleepDates.nightDate(start, session.endEpochMs).toString()
            val local = runCatching { container.spo2Repo.byDate(date) }.getOrNull()
            val night = local?.takeIf { Spo2StatsCalculator.overlaps(it, start, session.endEpochMs ?: start) }
                ?: local // date match alone is still better than nothing when times are odd
            if (night != null) {
                publishSpo2(sessionId, night)
            } else {
                // Not synced yet (bridge was off at breakfast, or this is an
                // older night): try once for this specific date.
                _uis.value = _uis.value.getValue(sessionId).let { cur ->
                    _uis.value + (sessionId to cur.copy(spo2Loading = true))
                }
                val fetched = container.spo2Sync.fetchNight(date)
                if (fetched != null) publishSpo2(sessionId, fetched)
                _uis.value.getValue(sessionId).let { cur ->
                    _uis.value = _uis.value + (sessionId to cur.copy(spo2Loading = false))
                }
            }
        }
    }

    private fun publishSpo2(sessionId: String, night: Spo2Night) {
        val cur = _uis.value.getValue(sessionId)
        _uis.value = _uis.value + (sessionId to cur.copy(
            spo2 = night,
            spo2Stats = Spo2StatsCalculator.compute(night),
            spo2Loading = false,
        ))
    }

    /**
     * Chart-grade cleaning of the persisted raw intervals: the DB keeps every
     * sample (flagged included) for forensics/export, but plotting them raw is
     * what produced the HR/HRV spikes Sleep2 doesn't show. Mirrors
     * [com.example.sploot.signal.ArtifactFilter]: flag rejection (blocker bit,
     * skin contact, large PPI error estimate), physiological bounds, and a
     * Kubios-style 20% deviation vs the local 5-beat moving median.
     */
    private fun cleanForCharts(rows: List<com.example.sploot.data.db.RawIntervalEntity>): List<IbiPoint> {
        val sorted = rows.sortedBy { it.timestampMs }
        val pass1 = sorted.filter {
            it.blockerBit != true &&
                it.skinContact != false &&
                (it.error == null || it.error <= 100) &&
                it.intervalMs in 300..2000
        }
        val vals = pass1.map { it.intervalMs.toDouble() }
        val keep = BooleanArray(pass1.size) { true }
        for (i in pass1.indices) {
            val w = ((i - 2).coerceAtLeast(0)..(i + 2).coerceAtMost(pass1.size - 1))
                .map { vals[it] }.sorted()
            val med = if (w.size % 2 == 1) w[w.size / 2] else (w[w.size / 2 - 1] + w[w.size / 2]) / 2
            if (med > 0 && kotlin.math.abs(vals[i] - med) > 0.20 * med) keep[i] = false
        }
        return pass1.filterIndexed { i, r -> keep[i] }.map { IbiPoint(it.timestampMs, it.intervalMs) }
    }

    private fun rollingRmssd(ibis: List<IbiPoint>, startMs: Long, totalMs: Long): List<Pair<Float, Float>> {
        if (ibis.size < 3 || totalMs <= 0) return emptyList()
        val windowMs = 300_000L
        val out = ArrayList<Pair<Float, Float>>()
        var lo = 0
        var hi = 0
        while (hi < ibis.size) {
            while (ibis[hi].timestampMs - ibis[lo].timestampMs > windowMs) lo++
            val slice = ibis.subList(lo, hi + 1)
            if (slice.size >= 3) {
                var sumSq = 0.0
                for (i in 1 until slice.size) {
                    val d = (slice[i].intervalMs - slice[i - 1].intervalMs).toDouble()
                    sumSq += d * d
                }
                val frac = ((slice.first().timestampMs - startMs).toFloat() / totalMs).coerceIn(0f, 1f)
                out.add(frac to sqrt(sumSq / (slice.size - 1)).toFloat())
            }
            hi++
        }
        return out
    }

    companion object {
        fun factory(container: AppContainer) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = NightDetailViewModel(container) as T
        }
    }
}

private val dayFmt = SimpleDateFormat("EEEE, MMMM d", Locale.getDefault())

@Composable
fun NightDetailScreen(
    viewModel: NightDetailViewModel,
    sessionId: String,
) {
    // Day swiping: page horizontally through every stored night, newest first.
    val nightIds by viewModel.nightIds.collectAsState()
    val initialPage = nightIds.indexOf(sessionId)
    if (nightIds.isEmpty() || initialPage < 0) {
        NightDetailPage(viewModel, sessionId)
        return
    }
    val pagerState = rememberPagerState(initialPage = initialPage) { nightIds.size }
    HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize(),
        key = { nightIds[it] },
    ) { page ->
        NightDetailPage(viewModel, nightIds[page])
    }
}

@Composable
private fun NightDetailPage(viewModel: NightDetailViewModel, pageId: String) {
    val all by viewModel.uis.collectAsState()
    val ui = all[pageId] ?: NightDetailViewModel.Ui(sessionId = pageId)
    LaunchedEffect(pageId) { viewModel.load(pageId) }
    var scrub by remember { mutableStateOf<String?>(null) }

    val listState = rememberLazyListState()

    // Multi-layer parallax: dreamy mist and a faint koala drift slower than
    // the content as the night scrolls by — subtle, never loud.
    Box(Modifier.fillMaxSize()) {
        val parallax = listState.firstVisibleItemIndex * 800 + listState.firstVisibleItemScrollOffset
        Image(
            painter = painterResource(R.drawable.img_mist),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .height(420.dp)
                .graphicsLayer { translationY = -parallax * 0.22f }
                .alpha(0.06f),
        )
        Image(
            painter = painterResource(R.drawable.img_koala_ghost),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .height(560.dp)
                .graphicsLayer { translationY = 120f - parallax * 0.40f }
                .alpha(0.05f),
        )
        LazyColumn(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
        item { Spacer(Modifier.height(10.dp)) }

        // Header: wake-date title (sleep2 convention) + time range + duration
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f)) {
                    Text(
                        SleepDates.nightDate(ui.startMs, ui.endMs).let { dayFmt.format(Date.from(it.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant())) },
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                    )
                    val dur = ui.summary?.let { " · ${fmtDur(it.tibMin)} in bed" } ?: ""
                    Text(
                        "${fmtHm(ui.startMs)} – ${fmtHm(ui.endMs ?: ui.startMs)}$dur",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Hero on the page background: efficiency ring + key stats (sleep2-style)
        item {
            ui.summary?.let { s ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    ScoreRing(
                        score = s.sleepEfficiencyPct.toInt(),
                        label = "efficiency",
                        modifier = Modifier.size(124.dp),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Metric("asleep", fmtDur(s.tstMin))
                        s.lowestRhrBpm?.let { Metric("lowest rhr", "${it.toInt()} bpm") }
                        s.meanRmssdMs?.let { Metric("rmssd", "${it.toInt()} ms") }
                    }
                }
            }
        }

        // ---- Sleep phases card ----
        if (ui.stages.isNotEmpty()) {
            item {
                NightCard(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            SectionTitle("Sleep phases")
                            scrub?.let {
                                Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        StageLegend()
                        val epochStartMs = remember(ui.stages.size) {
                            List(ui.stages.size) { i -> ui.startMs + i * 30_000L }
                        }
                        HypnogramChart(
                            stages = ui.stages,
                            epochStartMs = epochStartMs,
                            onScrub = { idx ->
                                scrub = "${formatEpochClock(ui.startMs + idx * 30_000L)} · ${SleepStages.name(ui.stages[idx]).lowercase()}"
                            },
                        )
                        ui.summary?.let {
                            StageDurationGrid(
                                lightMin = it.lightMin,
                                deepMin = it.deepMin,
                                remMin = it.remMin,
                                wakeMin = it.wakeMin + it.solMin,
                            )
                        }
                    }
                }
            }

        }

        // ---- Heart rate card ----
        if (ui.hrPoints.isNotEmpty()) {
            item {
                NightCard(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionTitle("Heart rate")
                        // Prefer interval-derived stats from the summary (exact,
                        // interval-weighted); fall back to the plotted curve.
                        val s = ui.summary
                        val avg = s?.avgHrBpm ?: ui.avgHr
                        val minHr = s?.minHrBpm ?: ui.hrPoints.minByOrNull { it.second }?.second?.toDouble()
                        val maxHr = s?.maxHrBpm ?: ui.hrPoints.maxByOrNull { it.second }?.second?.toDouble()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PanelMetric("average", "${avg?.toInt() ?: "--"} bpm", Modifier.weight(1f))
                            PanelMetric("lowest", "${minHr?.toInt() ?: "--"} bpm", Modifier.weight(1f))
                            PanelMetric("highest", "${maxHr?.toInt() ?: "--"} bpm", Modifier.weight(1f))
                        }
                        SimpleLineChart(
                            ui.hrPoints,
                            lineColor = HrCurve,
                            minMaxLabel = { "%.0f".format(it) },
                            fillCurve = true,
                            smooth = true,
                        )
                    }
                }
            }
        }

        // ---- HRV card ----
        if (ui.rmssdPoints.isNotEmpty()) {
            item {
                NightCard(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionTitle("Heart rate variability")
                        ui.summary?.let { s ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PanelMetric("rmssd", "${s.meanRmssdMs?.toInt() ?: "--"} ms", Modifier.weight(1f))
                                s.avgSdnnMs?.let { PanelMetric("sdnn", "$it ms", Modifier.weight(1f)) }
                            }
                        }
                        SimpleLineChart(
                            ui.rmssdPoints,
                            lineColor = RmssdCurve,
                            minMaxLabel = { "%.0f".format(it) },
                            fillCurve = true,
                            smooth = true,
                            showMean = false,
                        )
                    }
                }
            }
        }

        // ---- Oxygen (Garmin SpO2) card ----
        val spo2 = ui.spo2
        if (spo2 != null) {
            item {
                NightCard(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            SectionTitle("Oxygen (SpO₂)")
                            scrub?.let {
                                Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        ui.spo2Stats?.let { s ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PanelMetric("average", "${s.avg.toInt()}%", Modifier.weight(1f))
                                PanelMetric("lowest", "${s.lowest}%", Modifier.weight(1f))
                                PanelMetric("< 90%", "${s.timeBelowThresholdPct.toInt()}%", Modifier.weight(1f))
                                PanelMetric("ODI", "%.1f".format(s.odi), Modifier.weight(1f))
                            }
                        }
                        Spo2Chart(night = spo2, onScrub = { scrub = it })
                        ui.spo2Stats?.let { s ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PanelMetric("median", "${s.median}%", Modifier.weight(1f))
                                PanelMetric("desats", "${s.events}", Modifier.weight(1f))
                                PanelMetric("recorded", "%.1fh".format(s.hours), Modifier.weight(1f))
                            }
                            Text(
                                "Garmin watch via TailBridge · ${s.sampleCount} readings" +
                                    (if (s.minutesBelowThreshold > 0.5) " · ${s.minutesBelowThreshold.toInt()} min below 90%" else "") +
                                    " · solid-confidence readings ${s.goodConfidencePct.toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        } else if (ui.spo2Loading) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp))
                    Text(
                        "Fetching tonight's oxygen curve from the TailBridge…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ---- Sleep metrics card ----
        ui.summary?.let { s ->
            item {
                NightCard(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionTitle("Sleep metrics")
                        MetricRow("Bedtime", fmtHm(ui.startMs))
                        MetricRow("Woke up", fmtHm(ui.endMs ?: ui.startMs))
                        MetricRow("Time in bed", fmtDur(s.tibMin))
                        MetricRow("Asleep", fmtDur(s.tstMin))
                        MetricRow("Fell asleep in", fmtDur(s.solMin))
                        MetricRow("Awake during", "${fmtDur(s.wasoMin)} · ${s.wasoEpisodes}×")
                        s.meanRmssdMs?.let { MetricRow("rMSSD (avg)", "$it ms") }
                        s.avgSdnnMs?.let { MetricRow("SDNN (avg)", "$it ms") }
                        s.lowestRhrBpm?.let { MetricRow("Resting HR (lowest 5-min)", "$it bpm") }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(56.dp)) }
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
    }
}

/** Sleep2-style inset panel metric: value raised on a lighter rounded panel. */
@Composable
private fun PanelMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

private fun fmtHm(ms: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

private fun fmtDur(min: Double): String =
    if (min >= 60) "${(min / 60).toInt()}h ${"%02d".format(min.toInt() % 60)}m" else "${min.toInt()}m"
