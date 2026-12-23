/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.res.Resources
import android.gui.EarlyWakeupInfo
import android.os.Binder
import android.os.Build
import android.os.SystemProperties
import android.os.Trace
import android.os.Trace.TRACE_TAG_APP
import android.os.UserHandle
import android.util.IndentingPrintWriter
import android.util.Log
import android.util.MathUtils
import android.view.CrossWindowBlurListeners
import android.view.CrossWindowBlurListeners.CROSS_WINDOW_BLUR_SUPPORTED
import android.view.SurfaceControl
import android.view.SyncRtSurfaceTransactionApplier
import android.view.ViewRootImpl
import androidx.annotation.VisibleForTesting
import com.android.systemui.Dumpable
import com.android.systemui.Flags
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.dump.DumpManager
import com.android.systemui.keyguard.ui.transitions.BlurConfig
import com.android.systemui.res.R
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingsProxyExt.observerFlow
import java.io.PrintWriter
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

@SysUISingleton
open class BlurUtils
@Inject
constructor(
    @Main resources: Resources,
    blurConfig: BlurConfig,
    private val crossWindowBlurListeners: CrossWindowBlurListeners,
    dumpManager: DumpManager,
    private val secureSettings: SecureSettings,
) : Dumpable {
    val minBlurRadius = resources.getDimensionPixelSize(R.dimen.min_window_blur_radius).toFloat()
    private val defaultMaxBlurRadius =
        if (Flags.notificationShadeBlur()) {
            blurConfig.maxBlurRadiusPx
        } else {
            resources.getDimensionPixelSize(R.dimen.max_window_blur_radius).toFloat()
        }
    @Volatile
    private var cachedCustomBlurRadius: Float = Float.NaN

    val maxBlurRadius: Float
        get() {
            var custom = cachedCustomBlurRadius
            if (custom.isNaN()) {
                custom = readCustomBlurRadius()
                cachedCustomBlurRadius = custom
            }
            return if (custom.isFinite() && custom > 0f) {
                custom.coerceAtMost(MAX_CUSTOM_BLUR_RADIUS_PX)
            } else {
                defaultMaxBlurRadius
            }
        }

    val maxBlurRadiusFlow: Flow<Float> =
        secureSettings
            .observerFlow("system_blur_radius")
            .onStart { emit(Unit) }
            .map {
                val custom = readCustomBlurRadius()
                cachedCustomBlurRadius = custom
                if (custom.isFinite() && custom > 0f) {
                    custom.coerceAtMost(MAX_CUSTOM_BLUR_RADIUS_PX)
                } else {
                    defaultMaxBlurRadius
                }
            }
            .distinctUntilChanged()

    private fun readCustomBlurRadius(): Float =
        secureSettings.getFloatForUser("system_blur_radius", 0f, UserHandle.USER_CURRENT)

    private var lastAppliedBlur = 0
    private var lastAppliedOpaque = false
    private var lastAppliedScale = 1.0f
    private var hasAppliedBlurState = false
    private var lastAppliedSurfaceControl: SurfaceControl? = null
    private var lastAppliedSurfaceLayerId = -1
    private var lastTargetViewRootImpl: ViewRootImpl? = null
    private var _transactionApplier = SyncRtSurfaceTransactionApplier(null)
    @VisibleForTesting
    open val transactionApplier: SyncRtSurfaceTransactionApplier
        get() = _transactionApplier

    private var earlyWakeupEnabled = false

    /** Token for early wakeup requests to SurfaceFlinger. */
    private val earlyWakeupInfo = EarlyWakeupInfo()

    /** When this is true, early wakeup flag is not reset on surface flinger when blur drops to 0 */
    private var persistentEarlyWakeupRequired = false

    init {
        dumpManager.registerDumpable(this)
        earlyWakeupInfo.token = Binder()
    }

    @VisibleForTesting
    open fun createTransaction(): SurfaceControl.Transaction = SurfaceControl.Transaction()

    /** Translates a ratio from 0 to 1 to a blur radius in pixels. */
    fun blurRadiusOfRatio(ratio: Float): Float {
        if (ratio == 0f) {
            return 0f
        }
        return MathUtils.lerp(minBlurRadius, maxBlurRadius, ratio)
    }

    /**
     * Translates a ratio from 0 to 1 to a blur radius in pixels for AOD. We use half of the
     * maxBlurRadius for AOD wallpaper blur.
     */
    fun blurRadiusOfRatioForAod(ratio: Float): Float {
        if (ratio == 0f) {
            return 0f
        }
        return MathUtils.lerp(minBlurRadius, maxBlurRadius / 2, ratio)
    }

    /** Translates a blur radius in pixels to a ratio between 0 to 1. */
    fun ratioOfBlurRadius(blur: Float): Float {
        if (blur == 0f) {
            return 0f
        }
        return MathUtils.map(
            minBlurRadius,
            maxBlurRadius,
            0f /* maxStart */,
            1f /* maxStop */,
            blur,
        )
    }

    /**
     * This method should be called before [applyBlur] so that, if needed, we can set the
     * early-wakeup flag in SurfaceFlinger.
     */
    fun prepareBlur(radius: Int) {
        if (!shouldBlur(radius) || earlyWakeupEnabled) return

        if (lastAppliedBlur == 0 && radius != 0) {
            immediateEarlyWakeupStart(PREPARE_BLUR_TRACE_NAME)
        }
    }

    /**
     * Applies background blurs to a {@link ViewRootImpl}.
     *
     * @param viewRootImpl The window root.
     * @param radius blur radius in pixels.
     * @param opaque if surface is opaque, regardless or having blurs or no.
     * @param scale blur scale effect relative to 1.0
     */
    fun applyBlur(viewRootImpl: ViewRootImpl?, radius: Int, opaque: Boolean, scale: Float = 1.0f) {
        val surfaceControl = viewRootImpl?.surfaceControl
        if (surfaceControl == null || !surfaceControl.isValid) {
            if (
                earlyWakeupEnabled &&
                    lastAppliedBlur != 0 &&
                    radius == 0 &&
                    !persistentEarlyWakeupRequired
            ) {
                immediateEarlyWakeupEnd(APPLY_BLUR_TRACE_NAME)
            }
            hasAppliedBlurState = false
            lastAppliedBlur = 0
            lastAppliedSurfaceControl = null
            lastAppliedSurfaceLayerId = -1
            return
        }
        val surfaceLayerId = surfaceControl.layerId
        val willApplyBlur = shouldBlur(radius)
        val effectiveRadius = if (willApplyBlur) radius else lastAppliedBlur
        val scaleUnchanged = kotlin.math.abs(lastAppliedScale - scale) < 0.0005f
        if (
            hasAppliedBlurState &&
                lastAppliedSurfaceControl === surfaceControl &&
                lastAppliedSurfaceLayerId == surfaceLayerId &&
                lastAppliedBlur == effectiveRadius &&
                lastAppliedOpaque == opaque &&
                scaleUnchanged
        ) {
            return
        }
        updateTransactionApplier(viewRootImpl)
        val builder =
            SyncRtSurfaceTransactionApplier.SurfaceParams.Builder(surfaceControl)
        if (willApplyBlur) {
            builder.withBackgroundBlurRadius(radius)
            builder.withBackgroundBlurScale(scale)
            if (lastAppliedBlur == 0 && radius != 0) {
                Trace.instantForTrack(TRACE_TAG_APP, TRACK_NAME, "notifyRendererForGpuLoadUp")
                viewRootImpl.notifyRendererForGpuLoadUp("applyBlur")

                if (!earlyWakeupEnabled) {
                    earlyWakeupStartNextFrame(builder, APPLY_BLUR_TRACE_NAME)
                }
            }
            if (
                earlyWakeupEnabled &&
                    lastAppliedBlur != 0 &&
                    radius == 0 &&
                    !persistentEarlyWakeupRequired
            ) {
                earlyWakeupEndNextFrame(builder, APPLY_BLUR_TRACE_NAME)
            }
            lastAppliedBlur = radius
        }
        lastAppliedOpaque = opaque
        lastAppliedScale = scale
        lastAppliedSurfaceControl = surfaceControl
        lastAppliedSurfaceLayerId = surfaceLayerId
        hasAppliedBlurState = true
        builder.withOpaque(opaque)
        transactionApplier.scheduleApply(builder.build())
    }

    private fun updateTransactionApplier(viewRootImpl: ViewRootImpl) {
        if (lastTargetViewRootImpl == viewRootImpl) return
        _transactionApplier = SyncRtSurfaceTransactionApplier(viewRootImpl.view)
        lastTargetViewRootImpl = viewRootImpl
    }

    private fun v(verboseLog: String) {
        if (isLoggable) Log.v(TAG, verboseLog)
    }

    @SuppressLint("MissingPermission")
    private fun immediateEarlyWakeupStart(traceName: String) {
        earlyWakeupInfo.trace = traceName
        Trace.asyncTraceForTrackBegin(TRACE_TAG_APP, TRACK_NAME, "immediateEarlyWakeupStart", 0)
        Trace.instantForTrack(TRACE_TAG_APP, TRACK_NAME, "immediateEarlyWakeupStart")
        // Using a sync transaction to switch surfaceflinger work duration immediately before the
        // first frame of non-zero blur is applied. Relying on SyncRtSurfaceTransactionApplier might
        // make this switch happen on the first non-zero blur frame.
        createTransaction().setEarlyWakeupStart(earlyWakeupInfo).apply()
        earlyWakeupEnabled = true
    }

    @SuppressLint("MissingPermission")
    private fun immediateEarlyWakeupEnd(traceName: String) {
        earlyWakeupInfo.trace = traceName
        Trace.asyncTraceForTrackEnd(TRACE_TAG_APP, TRACK_NAME, 0)
        Trace.instantForTrack(TRACE_TAG_APP, TRACK_NAME, "immediateEarlyWakeupEnd")
        createTransaction().setEarlyWakeupEnd(earlyWakeupInfo).apply()
        earlyWakeupEnabled = false
    }

    @SuppressLint("MissingPermission")
    private fun earlyWakeupStartNextFrame(
        builder: SyncRtSurfaceTransactionApplier.SurfaceParams.Builder,
        traceName: String,
    ) {
        v("earlyWakeupStart from $traceName")
        earlyWakeupInfo.trace = traceName
        Trace.asyncTraceForTrackBegin(TRACE_TAG_APP, TRACK_NAME, "earlyWakeupStartNextFrame", 0)
        Trace.instantForTrack(TRACE_TAG_APP, TRACK_NAME, "earlyWakeupStartNextFrame")
        builder.withEarlyWakeupStart(earlyWakeupInfo)
        earlyWakeupEnabled = true
    }

    @SuppressLint("MissingPermission")
    private fun earlyWakeupEndNextFrame(
        builder: SyncRtSurfaceTransactionApplier.SurfaceParams.Builder,
        traceName: String,
    ) {
        v("earlyWakeupEnd from $traceName")
        earlyWakeupInfo.trace = traceName
        Trace.asyncTraceForTrackEnd(TRACE_TAG_APP, TRACK_NAME, 0)
        Trace.instantForTrack(TRACE_TAG_APP, TRACK_NAME, "earlyWakeupEndNextFrame")
        builder.withEarlyWakeupEnd(earlyWakeupInfo)
        earlyWakeupEnabled = false
    }

    private fun shouldBlur(radius: Int): Boolean {
        return supportsBlursOnWindows() ||
            ((Flags.notificationShadeBlur() || Flags.bouncerUiRevamp()) &&
                supportsBlursOnWindowsBase() &&
                lastAppliedBlur > 0 &&
                radius == 0)
    }

    /**
     * If this device can render blurs.
     *
     * @return {@code true} when supported.
     * @see android.view.SurfaceControl.Transaction#setBackgroundBlurRadius(SurfaceControl, int)
     */
    open fun supportsBlursOnWindows(): Boolean {
        return supportsBlursOnWindowsBase() &&
            crossWindowBlurListeners != null &&
            crossWindowBlurListeners.isCrossWindowBlurEnabled
    }

    private fun supportsBlursOnWindowsBase(): Boolean {
        return CROSS_WINDOW_BLUR_SUPPORTED &&
            ActivityManager.isHighEndGfx() &&
            !SystemProperties.getBoolean("persist.sysui.disableBlur", false)
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        IndentingPrintWriter(pw, "  ").let {
            it.println("BlurUtils:")
            it.increaseIndent()
            it.println("minBlurRadius: $minBlurRadius")
            it.println("maxBlurRadius: $maxBlurRadius")
            it.println("supportsBlursOnWindows: ${supportsBlursOnWindows()}")
            it.println("CROSS_WINDOW_BLUR_SUPPORTED: $CROSS_WINDOW_BLUR_SUPPORTED")
            it.println("isHighEndGfx: ${ActivityManager.isHighEndGfx()}")
        }
    }

    /**
     * Enables/disables the early wakeup flag on surface flinger. Keeps the early wakeup flag on
     * until it reset by passing false to this method.
     */
    fun setPersistentEarlyWakeup(persistentWakeup: Boolean, viewRootImpl: ViewRootImpl?) {
        persistentEarlyWakeupRequired = persistentWakeup
        if (viewRootImpl == null || !supportsBlursOnWindows()) return

        if (persistentEarlyWakeupRequired) {
            if (earlyWakeupEnabled) return
            Trace.instantForTrack(
                TRACE_TAG_APP,
                TRACK_NAME,
                "setPersistentEarlyWakeup earlyWakeupStart",
            )
            immediateEarlyWakeupStart(SET_PERSISTENT_EARLY_WAKEUP_TRACE_NAME)
        } else {
            if (!earlyWakeupEnabled) return
            if (lastAppliedBlur > 0) {
                Log.w(
                    TAG,
                    "resetEarlyWakeup invoked when lastAppliedBlur $lastAppliedBlur is " +
                        "non-zero, this means that the early wakeup signal was reset while blur" +
                        " was still active",
                )
            }
            Trace.instantForTrack(
                TRACE_TAG_APP,
                TRACK_NAME,
                "setPersistentEarlyWakeup earlyWakeupEnd",
            )
            immediateEarlyWakeupEnd(SET_PERSISTENT_EARLY_WAKEUP_TRACE_NAME)
        }
    }

    companion object {
        const val TRACK_NAME = "BlurUtils"
        private const val TAG = "BlurUtils"
        private const val MAX_CUSTOM_BLUR_RADIUS_PX = 300f
        private val PREPARE_BLUR_TRACE_NAME = BlurUtils::class.java.name + "::prepareBlur"
        private val APPLY_BLUR_TRACE_NAME = BlurUtils::class.java.name + "::applyBlur"
        private val SET_PERSISTENT_EARLY_WAKEUP_TRACE_NAME =
            BlurUtils::class.java.name + "::setPersistentEarlyWakeup"
        private val isLoggable = Log.isLoggable(TAG, Log.VERBOSE) || Build.IS_ENG
    }
}
