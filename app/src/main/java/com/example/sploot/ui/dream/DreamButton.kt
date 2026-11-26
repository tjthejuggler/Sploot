package com.example.sploot.ui.dream

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.sploot.ui.theme.DawnRose
import com.example.sploot.ui.theme.Eucalypt
import com.example.sploot.ui.theme.KoalaFur
import com.example.sploot.ui.theme.OnEucalypt
import com.example.sploot.ui.theme.StarWhite
import kotlin.math.cos
import kotlin.math.sin

// Aurora pill tones: one green, three depths of it.
private val AuroraTop = Color(0xFFD6E8CF)      // sunlit eucalypt
private val AuroraMid = Eucalypt               // brand eucalypt
private val AuroraDeep = Color(0xFF7FA07C)     // shaded eucalypt
private val AuroraNight = Color(0xFF5E7A5F)    // under-canopy green

/**
 * Shared aurora painter: draws the dream button body as stacked light —
 * a luminance ramp for dimension, a moonlight glow that wanders slowly
 * across the surface, a whisper of dawn rose surfacing from below, a
 * glossy top sheen and a soft shaded foot. All parameters breathe on
 * the dream clock in the *draw* phase only (no recomposition churn).
 */
private fun ContentDrawScope.paintAurora(t: Float, enabled: Boolean, pressed: Boolean) {
    val w = size.width
    val h = size.height
    val dim = if (enabled) 1f else 0.38f

    // 1. base luminance ramp — the dimensional body of the pill
    drawRect(
        Brush.verticalGradient(
            listOf(
                AuroraTop.copy(alpha = 0.95f * dim),
                AuroraMid.copy(alpha = 1f * dim),
                AuroraDeep.copy(alpha = 1f * dim),
                AuroraNight.copy(alpha = 0.95f * dim),
            ),
        ),
    )

    // 2. wandering moonlight: a soft glow that drifts across the button
    //    over minutes — the "is that moving?" light of the whole app.
    val gx = w * (0.5f + 0.34f * DreamFx.breathe(t, seed = 71))
    val gy = h * (0.32f + 0.18f * DreamFx.breathe(t, seed = 72))
    drawRect(
        Brush.radialGradient(
            colors = listOf(
                StarWhite.copy(alpha = (if (pressed) 0.30f else 0.20f) * dim),
                Color.Transparent,
            ),
            center = androidx.compose.ui.geometry.Offset(gx, gy),
            radius = h * 1.7f,
        ),
    )

    // 3. dawn rose breathing up from the bottom, felt more than seen
    val rose = 0.5f + 0.5f * DreamFx.breathe(t, seed = 73)
    drawRect(
        Brush.verticalGradient(
            listOf(
                Color.Transparent,
                DawnRose.copy(alpha = 0.10f * rose * dim),
            ),
            startY = h * 0.35f,
            endY = h,
        ),
    )

    // 4. koala-violet haze surfacing and sinking on the sides
    val violet = 0.5f + 0.5f * DreamFx.breathe(t, seed = 74)
    drawRect(
        Brush.linearGradient(
            listOf(
                KoalaFur.copy(alpha = 0.10f * violet * dim),
                Color.Transparent,
                KoalaFur.copy(alpha = 0.08f * (1f - violet) * dim),
            ),
            start = androidx.compose.ui.geometry.Offset(0f, h),
            end = androidx.compose.ui.geometry.Offset(w, 0f),
        ),
    )

    // 5. glossy top sheen over the upper third
    drawRect(
        Brush.verticalGradient(
            listOf(StarWhite.copy(alpha = 0.26f * dim), Color.Transparent),
            startY = 0f,
            endY = h * 0.42f,
        ),
    )

    // 6. soft shaded foot — grounds the pill
    drawRect(
        Brush.verticalGradient(
            listOf(Color.Transparent, Color.Black.copy(alpha = 0.12f * dim)),
            startY = h * 0.62f,
            endY = h,
        ),
    )

    drawContent()
}

/**
 * Dream buttons — drop-in replacements for the flat pastel-green M3
 * buttons. A layered aurora of the brand palette: dimensional eucalypt
 * body, moonlight that wanders across it, dawn rose rising from below,
 * violet haze on the sides, glossy sheen and a grounded foot. Pressed,
 * it sinks slightly and the glow warms — like pressing moss.
 */
@Composable
fun DreamButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val dreamT by rememberDreamTime()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 380f),
        label = "dreamPress",
    )
    val glowFrac by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 200f),
        label = "dreamGlow",
    )
    val shape = RoundedCornerShape(18.dp)

    Box(
    modifier
        // soft halo so the pill floats on the night; it warms (grows)
        // slightly under a finger
        .shadow(
            elevation = (6 + 5 * glowFrac).dp,
            shape = shape,
            clip = false,
        )
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
            .clip(shape)
            .drawWithContent { paintAurora(dreamT, enabled, pressed) }
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    listOf(
                        StarWhite.copy(alpha = if (enabled) 0.45f else 0.10f),
                        StarWhite.copy(alpha = if (enabled) 0.08f else 0.03f),
                    ),
                ),
                shape = shape,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 22.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides OnEucalypt.copy(alpha = if (enabled) 1f else 0.6f),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

/**
 * Quiet sibling: a hazy outline breathing hue around koala fur, with a
 * faint aurora mist gathering inside it on the dream clock.
 */
@Composable
fun DreamOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val dreamT by rememberDreamTime()
    val edge = DreamFx.hueDrift(KoalaFur, dreamT, seed = 61, degrees = 14f)
    val mist = 0.5f + 0.5f * DreamFx.breathe(t = dreamT, seed = 78)
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier
            .clip(shape)
            .drawWithContent {
                // faint interior mist: eucalypt light pooling low, like fog
                drawRect(
                    Brush.verticalGradient(
                        listOf(
                            Color.Transparent,
                            Eucalypt.copy(alpha = 0.05f + 0.06f * mist),
                        ),
                        startY = size.height * 0.25f,
                    ),
                )
                drawContent()
            }
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    listOf(
                        edge.copy(alpha = if (enabled) 0.7f else 0.25f),
                        edge.copy(alpha = if (enabled) 0.3f else 0.12f),
                    ),
                ),
                shape = shape,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            LocalContentColor provides StarWhite.copy(alpha = if (enabled) 0.92f else 0.4f),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}
