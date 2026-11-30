package com.seasonyuu.fnmusic.feature.music

import android.animation.ValueAnimator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.seasonyuu.fnmusic.core.designsystem.FnAccent
import com.seasonyuu.fnmusic.core.model.PlayerState
import com.seasonyuu.fnmusic.core.model.PlaybackTransitionPhase
import kotlin.math.PI
import kotlin.math.sin

internal val LocalMiniPlayerProgressEnabled = compositionLocalOf { false }

@Composable
internal fun transitionGlow(): Float {
    val state = transitionState()
    if (state.phase != PlaybackTransitionPhase.Mixing) return 0f
    // A single slow swell follows the transition; reduced motion uses a steady highlight.
    return if (ValueAnimator.areAnimatorsEnabled()) .65f + .35f * sin(state.progress.coerceIn(0f, 1f) * PI).toFloat() else .8f
}

internal fun DrawScope.drawTransitionGlow(color: Color, left: Float, top: Float, width: Float, height: Float, strength: Float) {
    if (width <= 0 || strength <= 0) return
    for (layer in 3 downTo 1) {
        val spread = layer.dp.toPx()
        drawRoundRect(color.copy(alpha = strength * .07f), Offset(left, top - spread),
            Size(width, height + spread * 2), CornerRadius((height + spread * 2) / 2))
    }
    drawRoundRect(color.copy(alpha = strength * .8f), Offset(left, top), Size(width, height), CornerRadius(height / 2))
}

@Composable
internal fun Modifier.miniTransitionProgress(state: PlayerState): Modifier {
    if (!LocalMiniPlayerProgressEnabled.current) return this
    val strength = transitionGlow()
    val color = FnAccent
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val fraction = if (state.durationMs > 0) (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) else 0f
    return drawWithContent {
        drawContent()
        val margin = 22.dp.toPx()
        val width = (size.width - margin * 2).coerceAtLeast(0f)
        val height = 2.dp.toPx()
        val y = size.height - 3.dp.toPx()
        drawRoundRect(color.copy(alpha = .12f), Offset(margin, y), Size(width, height), CornerRadius(height / 2))
        val filled = width * fraction
        val left = if (rtl) size.width - margin - filled else margin
        drawRoundRect(color.copy(alpha = .5f), Offset(left, y), Size(filled, height), CornerRadius(height / 2))
        drawTransitionGlow(color, left, y, filled, height, strength)
    }
}
