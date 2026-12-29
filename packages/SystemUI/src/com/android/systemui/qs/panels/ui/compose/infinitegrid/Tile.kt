/*
 * Copyright (C) 2024 The Android Open Source Project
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

@file:OptIn(ExperimentalFoundationApi::class)

package com.android.systemui.qs.panels.ui.compose.infinitegrid

import android.app.ActivityManager
import android.app.UserSwitchObserver
import android.content.Context
import android.content.res.Resources
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.Trace
import android.os.UserHandle
import android.provider.Settings
import android.service.quicksettings.Tile.STATE_ACTIVE
import android.service.quicksettings.Tile.STATE_INACTIVE
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Arrangement.spacedBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.trace
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.compose.animation.Expandable
import com.android.compose.animation.bounceable
import com.android.compose.animation.rememberExpandableController
import com.android.compose.animation.scene.ContentScope
import com.android.compose.modifiers.thenIf
import com.android.compose.theme.LocalAndroidColorScheme
import com.android.mechanics.compose.modifier.verticalFadeContentReveal
import com.android.mechanics.compose.modifier.verticalTactileSurfaceReveal
import com.android.mechanics.effects.VerticalTactileSurfaceRevealEffect
import com.android.systemui.Flags
import com.android.systemui.animation.Expandable
import com.android.systemui.animation.TransitionAnimator.Companion.dynamicTargetResolutionEnabled
import com.android.systemui.common.shared.model.Icon
import com.android.axion.blur.AxBlurSurfaceDefaults
import com.android.axion.blur.axBlurBackground
import com.android.systemui.common.ui.GlassRim
import com.android.systemui.common.ui.GlassRim.rimBorder
import com.android.systemui.compose.modifiers.sysuiResTag
import com.android.systemui.haptics.msdl.qs.TileHapticsViewModel
import com.android.systemui.lifecycle.rememberViewModel
import com.android.systemui.qs.flags.QsDetailedView
import com.android.systemui.qs.panels.ui.compose.BounceableInfo
import com.android.systemui.qs.panels.ui.compose.Tooltip
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.ActiveIconCornerRadius
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.ActiveTileCornerRadius
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.InactiveIconCornerRadius
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.InactiveTileCornerRadius
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.TileHeight
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.longPressLabelMoreDetails
import com.android.systemui.qs.panels.ui.compose.infinitegrid.CommonTileDefaults.longPressLabelSettings
import com.android.systemui.qs.panels.ui.viewmodel.AccessibilityUiState
import com.android.systemui.qs.panels.ui.viewmodel.DetailsViewModel
import com.android.systemui.qs.panels.ui.viewmodel.IconProvider
import com.android.systemui.qs.panels.ui.viewmodel.TileUiState
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.qs.pipeline.shared.TileSpec
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.qs.ui.composable.QuickSettingsShade
import com.android.systemui.qs.ui.compose.borderOnFocus
import com.android.systemui.res.R
import kotlinx.coroutines.CoroutineScope
import platform.test.motion.compose.values.MotionTestValueKey
import platform.test.motion.compose.values.motionTestValues

private val TileViewModel.traceName
    get() = spec.toString().takeLast(Trace.MAX_SECTION_NAME_LEN)

/**
 * This composable function is responsible for rendering a tile based on the provided
 * [TileViewModel]. It handles different states of the tile (e.g., available, unavailable),
 * interactions (click, long click), and visual styles (icon only or large tile).
 *
 * @param tile The [TileViewModel] containing the data and logic for the tile.
 * @param iconOnly A boolean indicating whether to display only the icon of the tile or the full
 *   tile content (false for large tiles).
 * @param squishiness The float value representing the current squishiness factor of the tile, used
 *   for animations.
 * @param coroutineScope The [CoroutineScope] to launch coroutines for animations.
 * @param tileHapticsViewModelFactory A factory for creating a [TileHapticsViewModel] instance, used
 *   for haptic feedback.
 * @param modifier An optional [Modifier] to be applied to the root composable of the tile.
 * @param isVisible Whether the tile is currently visible. Defaults to true.
 * @param requestToggleTextFeedback A lambda function that is invoked when a toggleable icon only
 *   tile is clicked, used to request the feedback text.
 * @param detailsViewModel An optional [DetailsViewModel] used to handle navigation to a detailed
 *   view when a tile is clicked, if applicable.
 * @param enableRevealEffect If `true`, the tiles will animate using the reveal animation.
 */
@Composable
fun ContentScope.Tile(
    tile: TileViewModel,
    iconOnly: Boolean,
    squishiness: () -> Float,
    coroutineScope: CoroutineScope,
    bounceableInfo: BounceableInfo,
    tileHapticsViewModelFactory: TileHapticsViewModel.Factory,
    modifier: Modifier = Modifier,
    isVisible: () -> Boolean = { true },
    requestToggleTextFeedback: (TileSpec) -> Unit = {},
    detailsViewModel: DetailsViewModel?,
    enableRevealEffect: Boolean = false,
) {
    trace(tile.traceName) {
        val currentBounceableInfo by rememberUpdatedState(bounceableInfo)
        val resources = resources()

        /*
         * Use produce state because [QSTile.State] doesn't have well defined equals (due to
         * inheritance). This way, even if tile.state changes, uiState may not change and lead to
         * recomposition.
         */
        val uiState by
            produceState(tile.currentState.toUiState(resources), tile, resources) {
                tile.state.collect { value = it.toUiState(resources) }
            }
        val isClickable = uiState.handlesMainClick

        val icon by
            produceState(tile.currentState.toIconProvider(), tile) {
                tile.state.collect { value = it.toIconProvider() }
            }

        val glassEnabled = GlassRim.rememberEnabled()
        val axBlurEnabled = GlassRim.rememberAxBlurEnabled()
        val colors = TileDefaults.getColorForState(uiState, iconOnly, glassEnabled && axBlurEnabled)
        val hapticsViewModel: TileHapticsViewModel =
            rememberViewModel(traceName = "TileHapticsViewModel") {
                tileHapticsViewModelFactory.create(tile)
            }

        // TODO(b/361789146): Draw the shapes instead of clipping
        val classicStyle = rememberQSPanelStyle()
        val iconShapeKey = rememberQSTileIconShapeKey()
        val labelHide = classicStyle && rememberQSTileLabelHide()
        val tileHeight = if (!classicStyle || labelHide) {
            CommonTileDefaults.TileHeight
        } else {
            CommonTileDefaults.TileHeight + 38.dp
        }
        val shapeMode = if (classicStyle) 0 else rememberTileShapeMode()
        val tileShape by TileDefaults.animateTileShapeAsState(uiState, shapeMode)
        val animatedColor by animateColorAsState(colors.background, label = "QSTileBackgroundColor")
        val isDualTarget = uiState.handlesToggleClick
        val interactionSource = remember { MutableInteractionSource() }

        val surfaceRevealModifier: Modifier
        val contentRevealModifier: Modifier
        if (enableRevealEffect) {
            val marginBottom =
                with(LocalDensity.current) { QuickSettingsShade.Dimensions.VerticalPadding.toPx() }

            val animatedCornerRadius by animateDpAsState(TileDefaults.tileRadius(uiState, shapeMode))

            val inactiveCornerRadius = tileShapeCornerRadius(shapeMode, InactiveIconCornerRadius)
            surfaceRevealModifier =
                Modifier.verticalTactileSurfaceReveal(
                    deltaY = marginBottom,
                    effectSpec =
                        remember(inactiveCornerRadius) {
                            VerticalTactileSurfaceRevealEffect(
                                maxCornerSize = { animatedCornerRadius },
                                phase1MarginX = inactiveCornerRadius,
                            )
                        },
                    label = tile.traceName,
                )

            contentRevealModifier =
                Modifier.verticalFadeContentReveal(deltaY = marginBottom, label = tile.traceName)
        } else {
            surfaceRevealModifier = Modifier
            contentRevealModifier = Modifier
        }

        val expandable =
            if (dynamicTargetResolutionEnabled()) tile.expandable
            else remember { Expandable(mutableSetOf()) }
        Tooltip(
            text = uiState.label,
            modifier = modifier,
            enabled = Flags.enableQsTileTooltips(),
        ) { modifier ->
            val useAxBlur = !classicStyle && axBlurEnabled
            val isSquishVisible = isVisible() && squishiness() > 0.5f
            val tileBlurRadius = TileDefaults.tileRadius(uiState, shapeMode)
            val outerColor: () -> Color =
                if (classicStyle || (useAxBlur && isSquishVisible)) {
                    { Color.Transparent }
                } else {
                    { animatedColor }
                }
            val axBlurModifier =
                if (useAxBlur) {
                    Modifier
                        .clip(tileShape)
                        .axBlurBackground(
                            enabled = isSquishVisible,
                            fallbackColor = animatedColor,
                            tintColor = AxBlurSurfaceDefaults.tintColor(animatedColor),
                            cornerRadius = tileBlurRadius,
                            highlight = null,
                            highlightWidth = 0.dp,
                        )
                } else {
                    Modifier
                }
            TileExpandable(
                expandable = expandable,
                color = outerColor,
                shape = tileShape,
                squishiness = squishiness,
                hapticsViewModel = hapticsViewModel,
                classicStyle = classicStyle,
                innerModifier = axBlurModifier,
                modifier =
                    modifier
                        .then(surfaceRevealModifier)
                        .then(
                            if (!classicStyle) {
                                Modifier.rimBorder(
                                    shape = tileShape,
                                    isActive = uiState.visualState == STATE_ACTIVE && !isDualTarget,
                                    enabled = glassEnabled,
                                )
                            } else {
                                Modifier
                            }
                        )
                        .borderOnFocus(
                            color = MaterialTheme.colorScheme.secondary,
                            tileShape.topEnd,
                        )
                        .sysuiResTag("tile_expandable")
                        .fillMaxWidth()
                        .height(tileHeight)
                        .bounceable(
                            currentBounceableInfo.bounceable,
                            currentBounceableInfo.previousTile,
                            currentBounceableInfo.nextTile,
                            orientation = Orientation.Horizontal,
                            bounceEnd = currentBounceableInfo.bounceEnd,
                            interactionSource = interactionSource,
                        ),
            ) { expandable ->
                // Use main click on long press for small, available dual target tiles.
                // Open settings otherwise.
                val useLongClickToSettings = !(iconOnly && isDualTarget && isClickable)
                val longClick: (() -> Unit)? =
                    {
                            hapticsViewModel.setTileInteractionState(
                                TileHapticsViewModel.TileInteractionState.LONG_CLICKED
                            )

                            if (useLongClickToSettings) {
                                tile.settingsClick(expandable)
                            } else {
                                val hasDetails =
                                    QsDetailedView.isEnabled &&
                                        detailsViewModel?.onTileClicked(tile.spec) == true
                                if (!hasDetails) {
                                    tile.mainClick(expandable)
                                }
                            }
                        }
                        .takeIf { !useLongClickToSettings || uiState.handlesSettingsClick }

                // Bounce the tile's container if it is toggleable and is not a large
                // dual target tile. These don't toggle on main click.
                val bounceContainer = uiState.isToggleable && (iconOnly || !isDualTarget)
                TileContainer(
                    interactionSource = interactionSource.takeIf { bounceContainer },
                    height = tileHeight,
                    onClick = onClick@{
                            if (!isClickable) return@onClick

                            if (iconOnly && isDualTarget) {
                                tile.toggleClick()
                            } else {
                                val hasDetails =
                                    QsDetailedView.isEnabled &&
                                        detailsViewModel?.onTileClicked(tile.spec) == true
                                if (hasDetails) return@onClick

                                // For those tile's who doesn't have a detailed view, process with
                                // their `onClick` behavior.
                                tile.mainClick(expandable)
                            }

                            // Side effects of the click
                            hapticsViewModel.setTileInteractionState(
                                TileHapticsViewModel.TileInteractionState.CLICKED
                            )

                            coroutineScope.launch {
                                // Bounce the content of the tile if we're not animating the
                                // container.
                                if (!bounceContainer) {
                                    currentBounceableInfo.bounceable.animateContentBounce(iconOnly)
                                }
                            }
                            if (uiState.isToggleable && iconOnly) {
                                // And show footer text feedback for icons
                                requestToggleTextFeedback(tile.spec)
                            }
                        },
                    onLongClick = longClick,
                    accessibilityUiState = uiState.accessibilityUiState,
                    iconOnly = iconOnly,
                    isDualTarget = isDualTarget,
                    modifier = contentRevealModifier,
                ) {
                    val iconProvider: Context.() -> Icon = { getTileIcon(icon = icon) }
                    if (classicStyle) {
                        ClassicTileContent(
                            label = uiState.label,
                            secondaryLabel = uiState.secondaryLabel,
                            iconProvider = iconProvider,
                            iconShapeKey = iconShapeKey,
                            colors = colors,
                            labelHide = labelHide,
                            modifier =
                                Modifier.align(Alignment.TopCenter).bounceScale {
                                    currentBounceableInfo.bounceable.iconBounceScale
                                },
                        )
                    } else if (iconOnly) {
                        SmallTileContent(
                            iconProvider = iconProvider,
                            color = colors.icon,
                            modifier =
                                Modifier.align(Alignment.Center).bounceScale {
                                    currentBounceableInfo.bounceable.iconBounceScale
                                },
                        )
                    } else {
                        val iconShape by TileDefaults.animateIconShapeAsState(uiState, shapeMode)
                        val secondaryClick: (() -> Unit)? =
                            {
                                    hapticsViewModel.setTileInteractionState(
                                        TileHapticsViewModel.TileInteractionState.CLICKED
                                    )
                                    tile.toggleClick()
                                }
                                .takeIf { isDualTarget }
                        LargeTileContent(
                            label = uiState.label,
                            secondaryLabel = uiState.secondaryLabel,
                            iconProvider = iconProvider,
                            sideDrawable = uiState.sideDrawable,
                            colors = colors,
                            iconShape = iconShape,
                            toggleClick = secondaryClick,
                            onLongClick = longClick,
                            accessibilityUiState = uiState.accessibilityUiState,
                            squishiness = squishiness,
                            isVisible = isVisible,
                            textScale = { currentBounceableInfo.bounceable.textBounceScale },
                            modifier =
                                Modifier.largeTilePadding(
                                    isDualTarget = uiState.handlesSettingsClick
                                ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TileExpandable(
    expandable: Expandable,
    color: () -> Color,
    shape: Shape,
    squishiness: () -> Float,
    hapticsViewModel: TileHapticsViewModel?,
    classicStyle: Boolean,
    innerModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
    content: @Composable (Expandable) -> Unit,
) {
    Expandable(
        expandable = expandable,
        controller = rememberExpandableController(color = color, shape = shape),
        modifier =
            modifier
                .motionTestValues { squishiness() exportAs TileMotionTestKeys.Squishness }
                .verticalSquish(squishiness)
                .then(innerModifier)
                .thenIf(!classicStyle) { Modifier.clip(shape) },
        useModifierBasedImplementation = true,
    ) {
        content(hapticsViewModel?.createStateAwareExpandable(it) ?: it)
    }
}

@Composable
fun TileContainer(
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
    accessibilityUiState: AccessibilityUiState,
    iconOnly: Boolean,
    isDualTarget: Boolean,
    interactionSource: MutableInteractionSource?,
    modifier: Modifier = Modifier,
    height: Dp = TileHeight,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier =
            modifier
                .height(height)
                .fillMaxWidth()
                .tileCombinedClickable(
                    onClick = onClick ?: {},
                    onLongClick = onLongClick,
                    accessibilityUiState = accessibilityUiState,
                    iconOnly = iconOnly,
                    isDualTarget = isDualTarget,
                    interactionSource = interactionSource,
                )
                .tileTestTag(iconOnly),
        content = content,
    )
}

@Composable
fun SmallStaticTile(
    uiState: TileUiState,
    iconProvider: IconProvider,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val glassEnabled = GlassRim.rememberEnabled()
    val shapeMode = rememberTileShapeMode()
    val colors = TileDefaults.getColorForState(uiState = uiState, iconOnly = true, glassEnabled = false)
    val tileShape = TileDefaults.animateTileShapeAsState(uiState, shapeMode).value

    Box(
        modifier
            .clip(tileShape)
            .background(colors.background)
            .rimBorder(
                shape = tileShape,
                isActive = uiState.visualState == STATE_ACTIVE,
                enabled = glassEnabled,
            )
            .size(TileHeight)
            .clickable(onClick = onClick)
    ) {
        SmallTileContent(
            iconProvider = { getTileIcon(icon = iconProvider) },
            color = colors.icon,
            modifier = Modifier.align(Alignment.Center),
        )
    }
}

@Composable
fun LargeStaticTile(
    uiState: TileUiState,
    iconProvider: IconProvider,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val glassEnabled = GlassRim.rememberEnabled()
    val shapeMode = rememberTileShapeMode()
    val colors = TileDefaults.getColorForState(uiState = uiState, iconOnly = false, glassEnabled = false)
    val tileShape = TileDefaults.animateTileShapeAsState(uiState, shapeMode).value

    Box(
        modifier
            .clip(tileShape)
            .background(colors.background)
            .rimBorder(
                shape = tileShape,
                isActive = uiState.visualState == STATE_ACTIVE,
                enabled = glassEnabled,
            )
            .height(TileHeight)
            .clickable(onClick = onClick)
            .largeTilePadding()
    ) {
        LargeTileContent(
            label = uiState.label,
            secondaryLabel = "",
            iconProvider = { getTileIcon(icon = iconProvider) },
            sideDrawable = null,
            colors = colors,
            squishiness = { 1f },
        )
    }
}

private fun Context.getTileIcon(icon: IconProvider): Icon {
    return icon.icon?.let {
        if (it is QSTileImpl.ResourceIcon) {
            Icon.Resource(it.resId, null)
        } else {
            Icon.Loaded(it.getDrawable(this), null)
        }
    } ?: Icon.Resource(R.drawable.ic_error_outline, null)
}

fun tileHorizontalArrangement(): Arrangement.Horizontal {
    return spacedBy(space = CommonTileDefaults.TileArrangementPadding, alignment = Alignment.Start)
}

@Composable
fun Modifier.tileCombinedClickable(
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    accessibilityUiState: AccessibilityUiState,
    interactionSource: MutableInteractionSource?,
    iconOnly: Boolean,
    isDualTarget: Boolean,
): Modifier {
    val longPressLabel =
        if (iconOnly && isDualTarget) longPressLabelMoreDetails() else longPressLabelSettings()
    return combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
            onClickLabel = accessibilityUiState.clickLabel,
            onLongClickLabel = longPressLabel,
            hapticFeedbackEnabled = false, // Haptics handled separately
            interactionSource = interactionSource,
        )
        .semantics {
            val accessibilityRole =
                if (iconOnly && isDualTarget) {
                    Role.Switch
                } else {
                    accessibilityUiState.accessibilityRole
                }
            if (accessibilityRole == Role.Switch) {
                accessibilityUiState.toggleableState?.let { toggleableState = it }
            }
            role = accessibilityRole
            stateDescription = accessibilityUiState.stateDescription
        }
        .thenIf(iconOnly) {
            Modifier.semantics { contentDescription = accessibilityUiState.contentDescription }
        }
}

data class TileColors(
    val background: Color,
    val iconBackground: Color,
    val label: Color,
    val secondaryLabel: Color,
    val icon: Color,
    val outline: Color,
    val classicLabel: Color,
    val classicSecondaryLabel: Color,
)

@VisibleForTesting
object TileMotionTestKeys {
    val Squishness = MotionTestValueKey<Float>("tile_squishiness")
}

private object TileDefaults {
    /** An active tile uses the active color as background */
    @Composable
    @ReadOnlyComposable
    fun activeTileColors(): TileColors =
        TileColors(
            background = MaterialTheme.colorScheme.primary,
            iconBackground = MaterialTheme.colorScheme.primary,
            label = MaterialTheme.colorScheme.onPrimary,
            secondaryLabel = MaterialTheme.colorScheme.onPrimary,
            icon = MaterialTheme.colorScheme.onPrimary,
            outline = MaterialTheme.colorScheme.primary,
            classicLabel = MaterialTheme.colorScheme.onSurface,
            classicSecondaryLabel = MaterialTheme.colorScheme.onSurface,
        )

    /** An active tile with dual target only show the active color on the icon */
    @Composable
    @ReadOnlyComposable
    fun activeDualTargetTileColors(glassEnabled: Boolean = true): TileColors {
        val base = LocalAndroidColorScheme.current.surfaceEffect1
        return TileColors(
            background = if (glassEnabled) base.copy(alpha = GlassRim.TRANSLUCENT_FILL_ALPHA) else base,
            iconBackground = MaterialTheme.colorScheme.primary,
            label = MaterialTheme.colorScheme.onSurface,
            secondaryLabel = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.onPrimary,
            outline = MaterialTheme.colorScheme.primary,
            classicLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = .9f),
            classicSecondaryLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = .8f),
        )
    }

    @Composable
    @ReadOnlyComposable
    fun inactiveDualTargetTileColors(glassEnabled: Boolean = true): TileColors {
        val base = LocalAndroidColorScheme.current.surfaceEffect1
        return TileColors(
            background = if (glassEnabled) base.copy(alpha = GlassRim.TRANSLUCENT_FILL_ALPHA) else base,
            iconBackground = LocalAndroidColorScheme.current.surfaceEffect2,
            label = MaterialTheme.colorScheme.onSurface,
            secondaryLabel = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.onSurface,
            outline = MaterialTheme.colorScheme.onSurface,
            classicLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = .9f),
            classicSecondaryLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = .8f),
        )
    }

    @Composable
    @ReadOnlyComposable
    fun inactiveTileColors(glassEnabled: Boolean = true): TileColors {
        val base = LocalAndroidColorScheme.current.surfaceEffect1
        return TileColors(
            background = if (glassEnabled) base.copy(alpha = GlassRim.TRANSLUCENT_FILL_ALPHA) else base,
            iconBackground = Color.Transparent,
            label = MaterialTheme.colorScheme.onSurface,
            secondaryLabel = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.onSurface,
            outline = MaterialTheme.colorScheme.onSurface,
            classicLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = .9f),
            classicSecondaryLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = .8f),
        )
    }

    @Composable
    @ReadOnlyComposable
    fun unavailableTileColors(): TileColors {
        val surfaceColor = MaterialTheme.colorScheme.surface.copy(alpha = .18f)
        val onSurfaceVariantColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f)
        return TileColors(
            background = surfaceColor,
            iconBackground = surfaceColor,
            label = onSurfaceVariantColor,
            secondaryLabel = onSurfaceVariantColor,
            icon = onSurfaceVariantColor,
            outline = onSurfaceVariantColor,
            classicLabel = onSurfaceVariantColor,
            classicSecondaryLabel = onSurfaceVariantColor,
        )
    }

    @Composable
    @ReadOnlyComposable
    fun getColorForState(
        uiState: TileUiState,
        iconOnly: Boolean,
        glassEnabled: Boolean = true,
    ): TileColors {
        return when (uiState.visualState) {
            STATE_ACTIVE -> {
                if (uiState.handlesToggleClick && !iconOnly) {
                    activeDualTargetTileColors(glassEnabled)
                } else {
                    activeTileColors()
                }
            }

            STATE_INACTIVE -> {
                if (uiState.handlesToggleClick && !iconOnly) {
                    inactiveDualTargetTileColors(glassEnabled)
                } else {
                    inactiveTileColors(glassEnabled)
                }
            }

            else -> unavailableTileColors()
        }
    }

    @Composable
    fun iconRadius(uiState: TileUiState, shapeMode: Int = 0): Dp {
        val defaultRadius = when (uiState.visualState) {
            STATE_ACTIVE -> ActiveIconCornerRadius
            STATE_INACTIVE -> InactiveIconCornerRadius
            else -> InactiveIconCornerRadius
        }
        return when (shapeMode) {
            1 -> if (uiState.visualState == STATE_ACTIVE) 10.dp else 14.dp
            2 -> 4.dp
            3 -> 50.dp
            else -> defaultRadius
        }
    }

    @Composable
    fun tileRadius(uiState: TileUiState, shapeMode: Int = 0): Dp {
        val defaultRadius = when (uiState.visualState) {
            STATE_ACTIVE -> ActiveTileCornerRadius
            STATE_INACTIVE -> InactiveTileCornerRadius
            else -> InactiveTileCornerRadius
        }
        return tileShapeCornerRadius(shapeMode, defaultRadius)
    }

    @Composable
    fun animateIconShapeAsState(
        uiState: TileUiState,
        shapeMode: Int = 0,
    ): State<RoundedCornerShape> {
        return animateShapeAsState(
            targetValue = iconRadius(uiState, shapeMode),
            label = "QSTileIconCornerRadius",
        )
    }

    @Composable
    fun animateTileShapeAsState(
        uiState: TileUiState,
        shapeMode: Int = 0,
    ): State<RoundedCornerShape> {
        return animateShapeAsState(
            targetValue = tileRadius(uiState, shapeMode),
            label = "QSTileCornerRadius",
        )
    }

    @Composable
    fun animateShapeAsState(targetValue: Dp, label: String): State<RoundedCornerShape> {
        val animatedCornerRadius by animateDpAsState(targetValue = targetValue, label = label)

        return remember {
            val corner =
                object : CornerSize {
                    override fun toPx(shapeSize: Size, density: Density): Float {
                        return with(density) { animatedCornerRadius.toPx() }
                    }
                }
            mutableStateOf(RoundedCornerShape(corner))
        }
    }
}

/**
 * Shared observer for [Settings.System.QS_TILE_SHAPE] (single process-wide listener).
 * Modes: 0 = default, 1 = rounded square, 2 = square, 3 = circle.
 */
private object QsTileShapeState {
    @Volatile private var initialized = false
    val mode = mutableIntStateOf(0)

    private fun read(context: Context): Int =
        try {
            Settings.System.getIntForUser(
                context.contentResolver,
                Settings.System.QS_TILE_SHAPE,
                0,
                UserHandle.USER_CURRENT,
            )
        } catch (_: Throwable) {
            0
        }

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext ?: context
            mode.intValue = read(appCtx)
            try {
                val uri = Settings.System.getUriFor(Settings.System.QS_TILE_SHAPE)
                val mainHandler = Handler(Looper.getMainLooper())
                val observer =
                    object : ContentObserver(mainHandler) {
                        override fun onChange(selfChange: Boolean) {
                            mode.intValue = read(appCtx)
                        }
                    }
                appCtx.contentResolver.registerContentObserver(
                    uri,
                    false,
                    observer,
                    UserHandle.USER_ALL,
                )
                ActivityManager.getService().registerUserSwitchObserver(
                    object : UserSwitchObserver() {
                        override fun onUserSwitchComplete(newUserId: Int) {
                            mainHandler.post { mode.intValue = read(appCtx) }
                        }
                    },
                    "QsTileShapeState",
                )
            } catch (_: Throwable) {
                // Safe fallback in unit tests or restricted contexts.
            }
            initialized = true
        }
    }
}

@Composable
internal fun rememberTileShapeMode(): Int {
    val context = LocalContext.current
    remember(context) { QsTileShapeState.ensureInitialized(context) }
    return QsTileShapeState.mode.intValue
}

/**
 * Shared observer for classic QS panel settings (single process-wide listener).
 */
private object QsClassicStyleState {
    @Volatile private var initialized = false
    val classicStyle = mutableStateOf(false)
    val labelHide = mutableStateOf(false)
    val iconShapeKey = mutableStateOf("circle")

    private fun refresh(context: Context) {
        val cr = context.contentResolver
        classicStyle.value = try {
            Settings.System.getIntForUser(
                cr, Settings.System.QS_PANEL_STYLE, 0, UserHandle.USER_CURRENT
            ) != 0
        } catch (_: Throwable) { false }
        labelHide.value = try {
            Settings.System.getIntForUser(
                cr, Settings.System.QS_TILE_LABEL_HIDE, 0, UserHandle.USER_CURRENT
            ) != 0
        } catch (_: Throwable) { false }
        iconShapeKey.value = try {
            Settings.System.getStringForUser(
                cr, Settings.System.QS_TILE_ICON_SHAPE, UserHandle.USER_CURRENT
            ) ?: "circle"
        } catch (_: Throwable) { "circle" }
    }

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext ?: context
            refresh(appCtx)
            try {
                val mainHandler = Handler(Looper.getMainLooper())
                val observer = object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        refresh(appCtx)
                    }
                }
                val cr = appCtx.contentResolver
                for (key in listOf(
                    Settings.System.QS_PANEL_STYLE,
                    Settings.System.QS_TILE_LABEL_HIDE,
                    Settings.System.QS_TILE_ICON_SHAPE,
                )) {
                    cr.registerContentObserver(
                        Settings.System.getUriFor(key),
                        false,
                        observer,
                        UserHandle.USER_ALL,
                    )
                }
                ActivityManager.getService().registerUserSwitchObserver(
                    object : UserSwitchObserver() {
                        override fun onUserSwitchComplete(newUserId: Int) {
                            mainHandler.post { refresh(appCtx) }
                        }
                    },
                    "QsClassicStyleState",
                )
            } catch (_: Throwable) {
                // Safe fallback in unit tests or restricted contexts.
            }
            initialized = true
        }
    }
}

@Composable
internal fun rememberQSPanelStyle(): Boolean {
    val context = LocalContext.current
    remember(context) { QsClassicStyleState.ensureInitialized(context) }
    return QsClassicStyleState.classicStyle.value
}

@Composable
internal fun rememberQSTileLabelHide(): Boolean {
    val context = LocalContext.current
    remember(context) { QsClassicStyleState.ensureInitialized(context) }
    return QsClassicStyleState.labelHide.value
}

@Composable
internal fun rememberQSTileIconShapeKey(): String {
    val context = LocalContext.current
    remember(context) { QsClassicStyleState.ensureInitialized(context) }
    return QsClassicStyleState.iconShapeKey.value
}

internal fun tileShapeCornerRadius(shapeMode: Int, defaultRadius: Dp): Dp =
    when (shapeMode) {
        1 -> 14.dp
        2 -> 4.dp
        3 -> 50.dp
        else -> defaultRadius
    }

/**
 * A composable function that returns the [Resources]. It will be recomposed when [Configuration]
 * gets updated.
 */
@Composable
@ReadOnlyComposable
private fun resources(): Resources {
    LocalConfiguration.current
    return LocalResources.current
}
