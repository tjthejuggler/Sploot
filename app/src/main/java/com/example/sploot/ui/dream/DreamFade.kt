package com.example.sploot.ui.dream

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Dream fade — when you navigate, the old screen lingers a beat too long
 * and dissolves *unevenly*: one random corner or edge lets go first and
 * the forgetting sweeps across from there, each transition choosing its
 * own direction, duration and softness. Screens are remembered the way
 * dreams are — from one side, gradually, never all at once.
 */
class DreamFadeController {
    var navCount = 0
        private set
    /** Direction the dissolve sweeps FROM (fade begins at this angle). */
    var angleDeg = 0f
        private set
    /** How long the old screen lingers before it is fully gone. */
    var lingerMs = 1800
        private set

    fun onNavigate() {
        navCount++
        angleDeg = Random.nextFloat() * 360f
        lingerMs = 1500 + Random.nextInt(1400) // 1.5 s .. 2.9 s
    }
}

/**
 * Wraps a screen: while a navigation dissolve is in flight, overlays a
 * background-colored wash whose opacity sweeps in from a random angle,
 * so the outgoing image fades non-uniformly — more in one corner than
 * another, differently every time.
 */
@Composable
fun DreamLinger(
    controller: DreamFadeController,
    content: @Composable () -> Unit,
) {
    val bgColor = MaterialTheme.colorScheme.background
    var progress by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(controller.navCount) {
        if (controller.navCount == 0) return@LaunchedEffect
        animate(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = tween(durationMillis = controller.lingerMs, easing = LinearEasing),
        ) { v, _ -> progress = v }
    }
    Box {
        content()
        if (progress < 1f) {
            val t = progress
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val rad = Math.toRadians(controller.angleDeg.toDouble())
                val dx = cos(rad).toFloat()
                val dy = sin(rad).toFloat()
                // long enough that the gradient spans the whole diagonal
                val len = (abs(dx) * w + abs(dy) * h) * 0.5f
                val c = Offset(w / 2f, h / 2f)
                val start = c - Offset(dx, dy) * len
                val end = c + Offset(dx, dy) * len
                drawRect(
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(
                            // the letting-go corner goes first…
                            0f to bgColor.copy(alpha = t),
                            // …the far side lingers, then follows late
                            (1f - t * 0.8f).coerceIn(0.05f, 0.95f) to bgColor.copy(alpha = t * t * 0.6f),
                            1f to Color.Transparent,
                        ),
                        start = start,
                        end = end,
                    ),
                    size = size,
                )
            }
        }
    }
}
