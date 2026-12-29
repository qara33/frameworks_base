/*
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.common.ui

import android.app.ActivityManager
import android.app.UserSwitchObserver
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
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import android.view.CrossWindowBlurListeners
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
import java.util.LinkedHashMap
import java.util.function.Consumer
import kotlin.math.roundToInt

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
    @Volatile
    private var enabledValue = true
    @Volatile
    private var axBlurEnabledValue = false
    @Volatile
    private var crossWindowBlurEnabledValue = false
    private val enabledState = mutableStateOf(true)
    private val axBlurEnabledState = mutableStateOf(false)

    // UI-thread scratch objects to avoid per-frame allocations during scroll.
    private val scratchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val scratchPath = Path()
    private val scratchBgPath = Path()
    private val scratchRingerPath = Path()
    private val scratchUnionPath = Path()
    private val scratchRect = RectF()
    private val scratchBgRect = RectF()
    private val scratchRingerRect = RectF()
    private val scratchRadii = FloatArray(8)
    private val scratchBgRadii = FloatArray(8)
    private val scratchRingerRadii = FloatArray(8)
    private val shaderCache =
        object : LinkedHashMap<Long, LinearGradient>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Long, LinearGradient>?
            ): Boolean = size > 16
        }

    private const val KEY_SYSTEM_BLUR_RADIUS_PCT = "system_blur_radius_pct"

    private fun updateAxBlurState(
        settingEnabled: Boolean,
        crossWindowEnabled: Boolean,
        blurRadiusPct: Float,
    ) {
        val effective = settingEnabled && crossWindowEnabled && blurRadiusPct > 0f
        axBlurEnabledValue = effective
        axBlurEnabledState.value = effective
    }

    private fun readCrossWindowBlurEnabled(): Boolean =
        CrossWindowBlurListeners.CROSS_WINDOW_BLUR_SUPPORTED &&
            ActivityManager.isHighEndGfx() &&
            !SystemProperties.getBoolean("persist.sysui.disableBlur", false) &&
            try {
                CrossWindowBlurListeners.getInstance().isCrossWindowBlurEnabled
            } catch (_: RuntimeException) {
                false
            }

    private fun readBlurRadiusPct(context: Context): Float =
        try {
            Settings.Secure.getFloatForUser(
                context.contentResolver,
                KEY_SYSTEM_BLUR_RADIUS_PCT,
                100f,
                UserHandle.USER_CURRENT,
            )
        } catch (_: Throwable) {
            100f
        }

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
            val initialEnabled = readSetting(appContext)
            val initialAxBlurSetting = readAxBlurSetting(appContext)
            val initialBlurRadiusPct = readBlurRadiusPct(appContext)
            val initialCrossWindow = readCrossWindowBlurEnabled()
            enabledValue = initialEnabled
            crossWindowBlurEnabledValue = initialCrossWindow
            enabledState.value = initialEnabled
            updateAxBlurState(initialAxBlurSetting, initialCrossWindow, initialBlurRadiusPct)
            try {
                val mainHandler = Handler(Looper.getMainLooper())
                val observer =
                    object : ContentObserver(mainHandler) {
                        override fun onChange(selfChange: Boolean) {
                            val enabled = readSetting(appContext)
                            val axBlur = readAxBlurSetting(appContext)
                            val radiusPct = readBlurRadiusPct(appContext)
                            enabledValue = enabled
                            enabledState.value = enabled
                            updateAxBlurState(axBlur, crossWindowBlurEnabledValue, radiusPct)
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
                appContext.contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(KEY_SYSTEM_BLUR_RADIUS_PCT),
                    false,
                    observer,
                    UserHandle.USER_ALL,
                )
                if (CrossWindowBlurListeners.CROSS_WINDOW_BLUR_SUPPORTED &&
                    ActivityManager.isHighEndGfx() &&
                    !SystemProperties.getBoolean("persist.sysui.disableBlur", false)
                ) {
                    CrossWindowBlurListeners.getInstance().addListener(
                        appContext.mainExecutor,
                        Consumer { blurEnabled ->
                            crossWindowBlurEnabledValue = blurEnabled
                            updateAxBlurState(
                                readAxBlurSetting(appContext),
                                blurEnabled,
                                readBlurRadiusPct(appContext),
                            )
                        },
                    )
                }
                ActivityManager.getService().registerUserSwitchObserver(
                    object : UserSwitchObserver() {
                        override fun onUserSwitchComplete(newUserId: Int) {
                            mainHandler.post {
                                val enabled = readSetting(appContext)
                                val axBlur = readAxBlurSetting(appContext)
                                val radiusPct = readBlurRadiusPct(appContext)
                                enabledValue = enabled
                                enabledState.value = enabled
                                updateAxBlurState(axBlur, crossWindowBlurEnabledValue, radiusPct)
                            }
                        }
                    },
                    "GlassRim",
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
        return axBlurEnabledValue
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
        return enabledValue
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

    private fun getVerticalShader(top: Float, bottom: Float, dark: Boolean): LinearGradient {
        val tInt = top.roundToInt()
        val bInt = bottom.roundToInt()
        val key = ((tInt.toLong() and 0xFFFFFFL) shl 25) or
            ((bInt.toLong() and 0xFFFFFFL) shl 1) or
            (if (dark) 1L else 0L)
        shaderCache[key]?.let { return it }
        val colors =
            if (dark) {
                intArrayOf(0x4DFFFFFF, 0x0FFFFFFF, 0x24FFFFFF)
            } else {
                intArrayOf(0x8CFFFFFF.toInt(), 0x0D000000, 0x1A000000)
            }
        return LinearGradient(
            0f, tInt.toFloat(), 0f, bInt.toFloat(),
            colors,
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        ).also { shaderCache[key] = it }
    }

    /**
     * Draws a crisp 0.75 dp specular rounded-rect rim on a Canvas (UI thread only).
     * When [skipTopEdge] is true, leaves the top edge open so a stacked pill (such as
     * the volume dialog ringer drawer) does not get cut by a flat inner seam line.
     */
    @JvmStatic
    @JvmOverloads
    fun drawRoundedRim(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radii: FloatArray,
        dark: Boolean,
        density: Float,
        skipTopEdge: Boolean = false,
    ) {
        if (right <= left || bottom <= top || radii.size < 8) return
        val strokeWidth = 0.75f * density
        val inset = strokeWidth * 0.5f
        val l = left + inset
        val t = top + inset
        val r = right - inset
        val b = bottom - inset
        if (r <= l || b <= t) return

        scratchPaint.strokeWidth = strokeWidth
        scratchPaint.shader = getVerticalShader(t, b, dark)
        scratchRect.set(l, t, r, b)
        for (idx in 0 until 8) {
            scratchRadii[idx] = (radii[idx] - inset).coerceAtLeast(0f)
        }
        scratchPath.reset()
        if (skipTopEdge) {
            val maxR = minOf((r - l) * 0.5f, b - t).coerceAtLeast(0f)
            val br = scratchRadii[4].coerceIn(0f, maxR)
            val bl = scratchRadii[6].coerceIn(0f, maxR)
            scratchPath.moveTo(r, t)
            scratchPath.lineTo(r, b - br)
            if (br > 0f) {
                scratchPath.arcTo(r - br * 2f, b - br * 2f, r, b, 0f, 90f, false)
            }
            scratchPath.lineTo(l + bl, b)
            if (bl > 0f) {
                scratchPath.arcTo(l, b - bl * 2f, l + bl * 2f, b, 90f, 90f, false)
            }
            scratchPath.lineTo(l, t)
        } else {
            scratchPath.addRoundRect(scratchRect, scratchRadii, Path.Direction.CW)
        }
        canvas.drawPath(scratchPath, scratchPaint)
    }

    /**
     * Draws a single continuous 0.75 dp specular rim around the outer silhouette formed
     * by the union of the volume dialog panel and its attached ringer drawer (UI thread only).
     */
    @JvmStatic
    fun drawUnionRoundedRim(
        canvas: Canvas,
        bgLeft: Float,
        bgTop: Float,
        bgRight: Float,
        bgBottom: Float,
        bgRadii: FloatArray,
        hasRinger: Boolean,
        ringerLeft: Float,
        ringerTop: Float,
        ringerRight: Float,
        ringerBottom: Float,
        ringerRadii: FloatArray,
        dark: Boolean,
        density: Float,
    ) {
        if (bgRight <= bgLeft || bgBottom <= bgTop || bgRadii.size < 8) return
        if (!hasRinger || ringerRight <= ringerLeft || ringerBottom <= ringerTop || ringerRadii.size < 8) {
            drawRoundedRim(canvas, bgLeft, bgTop, bgRight, bgBottom, bgRadii, dark, density)
            return
        }
        val strokeWidth = 0.75f * density
        val inset = strokeWidth * 0.5f

        val coversFullTopEdge =
            ringerLeft <= bgLeft &&
                ringerRight >= bgRight &&
                ringerTop <= bgTop &&
                ringerBottom >= bgTop

        val bl = bgLeft + inset
        val bt = if (coversFullTopEdge) bgTop else bgTop + inset
        val br = bgRight - inset
        val bb = bgBottom - inset
        val rl = ringerLeft + inset
        val rt = ringerTop + inset
        val rr = ringerRight - inset
        val rb = ringerBottom - inset
        if (br <= bl || bb <= bt || rr <= rl || rb <= rt) return

        for (idx in 0 until 8) {
            scratchBgRadii[idx] = (bgRadii[idx] - inset).coerceAtLeast(0f)
            scratchRingerRadii[idx] = (ringerRadii[idx] - inset).coerceAtLeast(0f)
        }
        scratchBgRect.set(bl, bt, br, bb)
        scratchRingerRect.set(rl, rt, rr, rb)
        scratchBgPath.reset()
        scratchBgPath.addRoundRect(scratchBgRect, scratchBgRadii, Path.Direction.CW)
        scratchRingerPath.reset()
        scratchRingerPath.addRoundRect(scratchRingerRect, scratchRingerRadii, Path.Direction.CW)
        scratchUnionPath.reset()
        if (!scratchUnionPath.op(scratchBgPath, scratchRingerPath, Path.Op.UNION)) {
            scratchUnionPath.set(scratchBgPath)
        }

        val unionTop = minOf(bt, rt)
        val unionBottom = maxOf(bb, rb)
        scratchPaint.strokeWidth = strokeWidth
        scratchPaint.shader = getVerticalShader(unionTop, unionBottom, dark)
        canvas.drawPath(scratchUnionPath, scratchPaint)
    }

    /**
     * Lightweight foreground drawable that paints the shared glass rim over a View
     * without touching or replacing its background drawable.
     */
    class RimDrawable
    private constructor(
        private val context: Context,
        private val cornerRadiiProvider: (FloatArray) -> Unit,
        private val skipTopEdgeProvider: ((FloatArray) -> Boolean)? = null,
    ) : Drawable() {

        constructor(
            context: Context,
            cornerRadiusPx: () -> Float,
        ) : this(
            context = context,
            cornerRadiiProvider = { out ->
                out.fill(cornerRadiusPx().coerceAtLeast(0f))
            },
            skipTopEdgeProvider = null,
        )

        private val radii = FloatArray(8)

        override fun draw(canvas: Canvas) {
            if (!isEnabled(context)) return
            val b = bounds
            if (b.isEmpty) return
            cornerRadiiProvider(radii)
            for (idx in 0 until 8) {
                radii[idx] = radii[idx].coerceAtLeast(0f)
            }
            val skipTop = skipTopEdgeProvider?.invoke(radii) ?: false
            drawRoundedRim(
                canvas = canvas,
                left = b.left.toFloat(),
                top = b.top.toFloat(),
                right = b.right.toFloat(),
                bottom = b.bottom.toFloat(),
                radii = radii,
                dark = isDarkTheme(context),
                density = context.resources.displayMetrics.density,
                skipTopEdge = skipTop,
            )
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        companion object {
            @JvmStatic
            @JvmOverloads
            fun withCornerRadii(
                context: Context,
                cornerRadiiProvider: (FloatArray) -> Unit,
                skipTopEdgeProvider: ((FloatArray) -> Boolean)? = null,
            ): RimDrawable = RimDrawable(context, cornerRadiiProvider, skipTopEdgeProvider)
        }
    }
}
