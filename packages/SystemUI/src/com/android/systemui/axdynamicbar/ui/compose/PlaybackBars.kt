/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.ui.compose

import android.graphics.drawable.Drawable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val BAR_COUNT = 4
private const val LOOP_MS = 3600
// About 30 fps: wait most of a frame interval, then take the next frame.
private const val FRAME_WAIT_MS = 29L
private const val ACCENT_BLEND = 0.30f
private const val TWO_PI = (2 * PI).toFloat()

// Whole cycles per loop, so the loop has no seam.
private val BarCycles = intArrayOf(3, 4, 5, 4)
private val BarPhases = floatArrayOf(0f, 1.9f, 0.7f, 3.1f)
private val BarMin = floatArrayOf(0.22f, 0.30f, 0.26f, 0.18f)
private val BarMax = floatArrayOf(0.82f, 1.00f, 0.92f, 0.78f)
private val BarPaused = floatArrayOf(0.28f, 0.42f, 0.34f, 0.24f)

// Plays while media plays, not tied to the audio. Only the draw reads the clock, at 30 fps.
@Composable
internal fun PlaybackBars(
    color: Color,
    modifier: Modifier = Modifier,
    artwork: Drawable? = null,
    isPlaying: Boolean = true,
    barWidth: Dp = 2.5.dp,
    maxBarHeight: Dp = 13.dp,
    spacing: Dp = 1.6.dp,
) {
    val artworkAccent by rememberArtworkAccent(artwork)
    val accent by animateColorAsState(
        artworkAccent?.let { lerp(color, it, ACCENT_BLEND) } ?: color,
        tween(600),
        label = "bars_accent",
    )
    val clock = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            withFrameMillis { now -> clock.floatValue = (now % LOOP_MS) / LOOP_MS.toFloat() }
            delay(FRAME_WAIT_MS)
        }
    }

    Canvas(modifier.size(barWidth * BAR_COUNT + spacing * (BAR_COUNT - 1), maxBarHeight)) {
        val t = clock.floatValue * TWO_PI
        val barPx = barWidth.toPx()
        val stepPx = barPx + spacing.toPx()
        val maxH = size.height
        val radius = CornerRadius(barPx / 2f)
        val dim = if (isPlaying) 1f else 0.55f
        for (i in 0 until BAR_COUNT) {
            val level =
                if (isPlaying) {
                    val wave = (sin(t * BarCycles[i] + BarPhases[i]) + 1f) / 2f
                    BarMin[i] + (BarMax[i] - BarMin[i]) * wave
                } else {
                    BarPaused[i]
                }
            val barH = maxH * level
            val top = maxH - barH
            val brush = Brush.verticalGradient(
                0f to accent.copy(alpha = (0.65f + level * 0.35f) * accent.alpha * dim),
                1f to color.copy(alpha = (0.22f + level * 0.18f) * color.alpha * dim),
                startY = top,
                endY = maxH,
            )
            drawRoundRect(brush, Offset(i * stepPx, top), Size(barPx, barH), radius)
        }
    }
}

@Composable
private fun rememberArtworkAccent(artwork: Drawable?): State<Color?> =
    produceState<Color?>(null, artwork) {
        value = null
        if (artwork == null) return@produceState
        value = withContext(Dispatchers.Default) {
            runCatching {
                val palette = Palette.from(artwork.toBitmap(64, 64)).generate()
                (palette.vibrantSwatch ?: palette.lightVibrantSwatch
                    ?: palette.mutedSwatch ?: palette.dominantSwatch)?.rgb?.let { Color(it) }
            }.getOrNull()
        }
    }
