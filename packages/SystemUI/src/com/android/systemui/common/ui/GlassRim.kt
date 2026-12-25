/*
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.common.ui

import android.content.Context
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shared glass rim helper for SystemUI surfaces (QS, brightness, notifications,
 * volume dialog, and Dynamic Bar). Registers a single process-wide
 * [ContentObserver] for [Settings.System.QS_GLASS_RIM_ENABLED].
 */
object GlassRim {

    val DefaultWidth: Dp = 0.75.dp
    const val TRANSLUCENT_FILL_ALPHA: Float = 0.78f

    @Volatile
    private var initialized = false
    private val enabledState = mutableStateOf(true)
    private val axBlurEnabledState = mutableStateOf(false)

    // UI-thread scratch objects to avoid per-frame allocations during scroll.
    private val scratchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val scratchPath = Path()
    private val scratchRect = RectF()
    private var cachedTop = Float.NaN
    private var cachedBottom = Float.NaN
    private var cachedDark = false
    private var cachedShader: LinearGradient? = null

    private fun readSetting(context: Context): Boolean =
        try {
            Settings.System.getIntForUser(
                context.contentResolver,
                Settings.System.QS_GLASS_RIM_ENABLED,
                1,
                UserHandle.USER_CURRENT,
            ) != 0
        } catch (_: Throwable) {
            true
        }

    private fun readAxBlurSetting(context: Context): Boolean =
        try {
            Settings.Secure.getIntForUser(
                context.contentResolver,
                Settings.Secure.AX_BLUR_ENABLED,
                0,
                UserHandle.USER_CURRENT,
            ) != 0
        } catch (_: Throwable) {
            false
        }

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appContext = context.applicationContext ?: context
            enabledState.value = readSetting(appContext)
            axBlurEnabledState.value = readAxBlurSetting(appContext)
            try {
                val observer =
                    object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            enabledState.value = readSetting(appContext)
                            axBlurEnabledState.value = readAxBlurSetting(appContext)
                        }
                    }
                appContext.contentResolver.registerContentObserver(
                    Settings.System.getUriFor(Settings.System.QS_GLASS_RIM_ENABLED),
                    false,
                    observer,
                    UserHandle.USER_ALL,
                )
                appContext.contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.AX_BLUR_ENABLED),
                    false,
                    observer,
                    UserHandle.USER_ALL,
                )
            } catch (_: Throwable) {
                // Safe fallback in unit tests or restricted contexts.
            }
            initialized = true
        }
    }

    @JvmStatic
    fun isAxBlurEnabled(context: Context): Boolean {
        ensureInitialized(context)
        return axBlurEnabledState.value
    }

    @Composable
    fun rememberAxBlurEnabled(): Boolean {
        val context = LocalContext.current
        remember(context) { ensureInitialized(context) }
        return axBlurEnabledState.value
    }

    @JvmStatic
    fun isEnabled(context: Context): Boolean {
        ensureInitialized(context)
        return enabledState.value
    }

    @Composable
    fun rememberEnabled(): Boolean {
        val context = LocalContext.current
        remember(context) { ensureInitialized(context) }
        return enabledState.value
    }

    fun activeBrush(dark: Boolean, alpha: Float = 1f): Brush =
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = (if (dark) 0.32f else 0.46f) * alpha),
            0.48f to Color.White.copy(alpha = 0.06f * alpha),
            1f to Color.White.copy(alpha = (if (dark) 0.14f else 0.10f) * alpha),
        )

    fun inactiveBrush(dark: Boolean, alpha: Float = 1f): Brush =
        Brush.verticalGradient(
            0f to (if (dark) Color.White.copy(alpha = 0.30f * alpha)
            else Color.White.copy(alpha = 0.55f * alpha)),
            0.42f to (if (dark) Color.White.copy(alpha = 0.06f * alpha)
            else Color.Black.copy(alpha = 0.05f * alpha)),
            1f to (if (dark) Color.White.copy(alpha = 0.14f * alpha)
            else Color.Black.copy(alpha = 0.10f * alpha)),
        )

    fun pillBrush(alpha: Float = 1f): Brush =
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = 0.36f * alpha),
            0.45f to Color.White.copy(alpha = 0.08f * alpha),
            1f to Color.White.copy(alpha = 0.20f * alpha),
        )

    @Composable
    fun Modifier.rimBorder(
        shape: Shape,
        isActive: Boolean = false,
        enabled: Boolean = rememberEnabled(),
        width: Dp = DefaultWidth,
        alpha: Float = 1f,
    ): Modifier {
        if (!enabled) return this
        val dark = isSystemInDarkTheme()
        val brush = if (isActive) activeBrush(dark, alpha) else inactiveBrush(dark, alpha)
        return this.border(width = width, brush = brush, shape = shape)
    }

    @JvmStatic
    fun isDarkTheme(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * Draws a crisp 0.75 dp specular rounded-rect rim on a Canvas (UI thread only).
     */
    @JvmStatic
    fun drawRoundedRim(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radii: FloatArray,
        dark: Boolean,
        density: Float,
    ) {
        if (right <= left || bottom <= top || radii.size < 8) return
        val strokeWidth = 0.75f * density
        val inset = strokeWidth * 0.5f
        val l = left + inset
        val t = top + inset
        val r = right - inset
        val b = bottom - inset
        if (r <= l || b <= t) return

        val shader =
            if (cachedShader != null && cachedTop == t && cachedBottom == b && cachedDark == dark) {
                cachedShader
            } else {
                val colors =
                    if (dark) {
                        intArrayOf(0x4DFFFFFF, 0x0FFFFFFF, 0x24FFFFFF)
                    } else {
                        intArrayOf(0x8CFFFFFF.toInt(), 0x0D000000, 0x1A000000)
                    }
                val s = LinearGradient(
                    0f, t, 0f, b,
                    colors,
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
                cachedTop = t
                cachedBottom = b
                cachedDark = dark
                cachedShader = s
                s
            }

        scratchPaint.strokeWidth = strokeWidth
        scratchPaint.shader = shader
        scratchRect.set(l, t, r, b)
        val insetRadii = FloatArray(8) { idx -> (radii[idx] - inset).coerceAtLeast(0f) }
        scratchPath.reset()
        scratchPath.addRoundRect(scratchRect, insetRadii, Path.Direction.CW)
        canvas.drawPath(scratchPath, scratchPaint)
    }

    /**
     * Lightweight foreground drawable that paints the shared glass rim over a View
     * without touching or replacing its background drawable.
     */
    class RimDrawable(
        private val context: Context,
        private val cornerRadiusPx: () -> Float,
    ) : Drawable() {

        private val radii = FloatArray(8)

        override fun draw(canvas: Canvas) {
            if (!isEnabled(context)) return
            val b = bounds
            if (b.isEmpty) return
            val r = cornerRadiusPx().coerceAtLeast(0f)
            radii.fill(r)
            drawRoundedRim(
                canvas = canvas,
                left = b.left.toFloat(),
                top = b.top.toFloat(),
                right = b.right.toFloat(),
                bottom = b.bottom.toFloat(),
                radii = radii,
                dark = isDarkTheme(context),
                density = context.resources.displayMetrics.density,
            )
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
