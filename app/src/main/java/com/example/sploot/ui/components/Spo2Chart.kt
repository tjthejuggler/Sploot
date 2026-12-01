package com.example.sploot.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.example.sploot.tailbridge.Spo2Night
import com.example.sploot.tailbridge.Spo2Stats
import com.example.sploot.tailbridge.Spo2StatsCalculator
import com.example.sploot.ui.dream.DreamFx
import com.example.sploot.ui.dream.rememberDreamTime
import com.example.sploot.ui.theme.GridLine
import com.example.sploot.ui.theme.ScrubLine
import com.example.sploot.ui.theme.Spo2Curve
import com.example.sploot.ui.theme.Spo2LowTint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val hmFmt = DateTimeFormatter.ofPattern("HH:mm")
private val hmsFmt = DateTimeFormatter.ofPattern("HH:mm")

/** A run of consecutive samples with no time gap between them (one polyline). */
internal class Spo2Segment(val startIdx: Int, val endIdx: Int) // inclusive

/**
 * Overnight SpO2 (pulse ox) curve, Garmin Connect-style:
 *
 *  * x = real wall-clock time across the whole recording (not sample index),
 *    so a stretch where the watch did not read shows as an honest GAP
 *    instead of a line silently bridging it;
 *  * y = saturation %, fixed 80–100 so nights are visually comparable and
 *    the clinical 90 % line sits at the same place every night;
 *  * dashed mean line and a tinted band below 90 % so desaturations pop;
 *  * tap / drag to scrub: the clock time and value are reported via [onScrub].
 */
@Composable
fun Spo2Chart(
    night: Spo2Night,
    modifier: Modifier = Modifier,
    onScrub: ((text: String?) -> Unit)? = null,
) {
    val samples = night.samples
    var selected by remember(night.date) { mutableIntStateOf(-1) }
    val dreamT by rememberDreamTime()
    val stats: Spo2Stats = remember(night.date, samples.size) { Spo2StatsCalculator.compute(night) }

    val yMin = 80f
    val yMax = 100f

    // Split into contiguous runs: a gap longer than 2.5 nominal epochs is a
    // stretch where the watch did not read (off-wrist, motion, sync holes)
    // and is drawn as a gap rather than a bridged line.
    val segments: List<Spo2Segment> = remember(night.date, samples.size) {
        val out = ArrayList<Spo2Segment>()
        if (samples.isNotEmpty()) {
            val gapMs = night.epochS * 1000L * 5 / 2 // 2.5 × epoch
            var s = 0
            for (i in 1 until samples.size) {
                if (samples[i].epochMs - samples[i - 1].epochMs > gapMs) {
                    out += Spo2Segment(s, i - 1)
                    s = i
                }
            }
            out += Spo2Segment(s, samples.size - 1)
        }
        out
    }

    val t0 = night.startEpochMs
    val t1 = night.endEpochMs
    val span = (t1 - t0).coerceAtLeast(1L)

    fun xFor(idx: Int, w: Float): Float {
        val frac = ((samples[idx].epochMs - t0).toFloat() / span).coerceIn(0f, 1f)
        return frac * w
    }

    fun idxAt(x: Float, w: Float): Int {
        if (samples.isEmpty() || w <= 0f) return -1
        val target = t0 + ((x / w).toDouble() * span).toLong()
        // nearest sample by time
        var best = 0
        var bestD = Long.MAX_VALUE
        for (i in samples.indices) {
            val d = kotlin.math.abs(samples[i].epochMs - target)
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    Column(modifier) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(170.dp)
                .clip(RoundedCornerShape(16.dp))
                .pointerInput(night.date, samples.size) {
                    detectTapGestures { off ->
                        val i = idxAt(off.x, size.width.toFloat()).also { selected = it }
                        onScrub?.invoke(scrubText(samples.getOrNull(i)))
                    }
                }
                .pointerInput(night.date, samples.size) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val i = idxAt(change.position.x, size.width.toFloat()).also { selected = it }
                        onScrub?.invoke(scrubText(samples.getOrNull(i)))
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            if (samples.isEmpty()) return@Canvas
            val padB = 6.dp.toPx()
            val padT = 8.dp.toPx()
            fun yOf(v: Float): Float {
                val f = ((v - yMin) / (yMax - yMin)).coerceIn(0f, 1f)
                return h - padB - f * (h - padT - padB)
            }

            // gridlines at 100 / 95 / 90 / 85 / 80
            val ys = listOf(100, 95, 90, 85, 80)
            ys.forEach { g ->
                drawLine(GridLine, Offset(0f, yOf(g.toFloat())), Offset(w, yOf(g.toFloat())), strokeWidth = 1f)
            }

            // band below the clinical 90% line — where desaturations live
            val y90 = yOf(90f)
            drawRect(
                color = Spo2LowTint.copy(alpha = 0.07f),
                topLeft = Offset(0f, y90),
                size = androidx.compose.ui.geometry.Size(w, h - padB - y90),
            )
            // the 90% reference line itself, dashed + labelled visually by tint
            drawLine(
                Spo2LowTint.copy(alpha = 0.55f),
                Offset(0f, y90), Offset(w, y90),
                strokeWidth = 1.5f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
            )

            // dashed nightly mean
            val ym = yOf(stats.avg.toFloat())
            var x = 0f
            val meanColor = Spo2MeanDash
            while (x < w) {
                drawLine(meanColor, Offset(x, ym), Offset(minOf(x + 8f, w), ym), strokeWidth = 2f)
                x += 16f
            }

            // curve, one path per contiguous run (gaps stay gaps)
            val lineColor = DreamFx.hueDrift(Spo2Curve, dreamT, seed = 29)
            val dreamAmp = 1.2.dp.toPx()
            for (seg in segments) {
                val path = Path()
                val fill = Path()
                for (i in seg.startIdx..seg.endIdx) {
                    val dx = DreamFx.drift(dreamT, i, dreamAmp, seed = 31).x
                    val dy = DreamFx.drift(dreamT, i, dreamAmp, seed = 31).y
                    val px = xFor(i, w) + dx
                    val py = yOf(samples[i].spo2.toFloat()) + dy
                    if (i == seg.startIdx) {
                        path.moveTo(px, py)
                        fill.moveTo(px, h - padB)
                        fill.lineTo(px, py)
                    } else {
                        path.lineTo(px, py)
                        fill.lineTo(px, py)
                    }
                }
                fill.lineTo(xFor(seg.endIdx, w), h - padB)
                fill.close()
                drawPath(
                    fill,
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(lineColor.copy(alpha = 0.28f), lineColor.copy(alpha = 0.02f)),
                        startY = padT, endY = h - padB,
                    ),
                )
                drawPath(
                    path, lineColor,
                    style = Stroke(width = 2.4f, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round),
                )
            }

            // scrub line + point
            if (selected in samples.indices) {
                val sx = xFor(selected, w)
                drawLine(ScrubLine.copy(alpha = 0.8f), Offset(sx, 0f), Offset(sx, h), strokeWidth = 2f, cap = StrokeCap.Round)
                drawCircle(lineColor, radius = 6f, center = Offset(sx, yOf(samples[selected].spo2.toFloat())))
                drawCircle(Color.White.copy(alpha = 0.9f), radius = 2.5f, center = Offset(sx, yOf(samples[selected].spo2.toFloat())))
            }
        }

        // x axis: start / middle / end clock labels
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(fmt(t0), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(fmt(t0 + span / 2), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(fmt(t1), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("100%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("80%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Muted dash colour for the mean line (the palette's TextMuted). */
private val Spo2MeanDash: Color = Color(0xFFA79FB8)

private fun fmt(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(hmFmt)

private fun scrubText(s: com.example.sploot.tailbridge.Spo2Sample?): String? = s?.let {
    "${Instant.ofEpochMilli(it.epochMs).atZone(ZoneId.systemDefault()).format(hmsFmt)} · ${it.spo2}%"
}
