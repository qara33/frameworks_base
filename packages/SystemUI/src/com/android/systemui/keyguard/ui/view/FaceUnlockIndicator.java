/*
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.ui.view;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.hardware.biometrics.BiometricSourceType;
import android.view.View;
import android.widget.ImageView;

import com.android.keyguard.KeyguardUpdateMonitor;
import com.android.keyguard.KeyguardUpdateMonitorCallback;
import com.android.systemui.Dependency;
import com.android.systemui.res.R;

/**
 * Minimal lockscreen face unlock indicator positioned ~10% from the top of the screen.
 */
public final class FaceUnlockIndicator extends ImageView {

    private static final int COLOR_IDLE = Color.WHITE;
    private static final int COLOR_SUCCESS = Color.parseColor("#4CAF50");
    private static final int COLOR_FAIL = Color.parseColor("#F44336");

    private ObjectAnimator mPulseAnimator;
    private KeyguardUpdateMonitor mUpdateMonitor;
    private boolean mKeyguardVisible;

    private final KeyguardUpdateMonitorCallback mCallback = new KeyguardUpdateMonitorCallback() {
        @Override
        public void onKeyguardVisibilityChanged(boolean visible) {
            mKeyguardVisible = visible;
            if (!visible) {
                hideNow();
            }
        }

        @Override
        public void onBiometricRunningStateChanged(boolean running,
                BiometricSourceType biometricSourceType) {
            if (biometricSourceType != BiometricSourceType.FACE) {
                return;
            }
            if (running && mKeyguardVisible) {
                showScanning();
            } else if (!running && getAlpha() > 0f && mPulseAnimator != null) {
                hideDelayed(150);
            }
        }

        @Override
        public void onBiometricAuthenticated(int userId, BiometricSourceType biometricSourceType,
                boolean isStrongBiometric) {
            if (biometricSourceType != BiometricSourceType.FACE) {
                return;
            }
            stopPulse();
            setColorFilter(COLOR_SUCCESS);
            setVisibility(View.VISIBLE);
            animate().alpha(1f).scaleX(1.12f).scaleY(1.12f).setDuration(140)
                    .withEndAction(() -> hideDelayed(260)).start();
        }

        @Override
        public void onBiometricAuthFailed(BiometricSourceType biometricSourceType) {
            if (biometricSourceType != BiometricSourceType.FACE || !mKeyguardVisible) {
                return;
            }
            stopPulse();
            setColorFilter(COLOR_FAIL);
            setVisibility(View.VISIBLE);
            setAlpha(1f);
            ObjectAnimator shake = ObjectAnimator.ofFloat(FaceUnlockIndicator.this,
                    View.TRANSLATION_X, 0f, -14f, 14f, -10f, 10f, -5f, 5f, 0f);
            shake.setDuration(320);
            shake.start();
            hideDelayed(700);
        }
    };

    public FaceUnlockIndicator(Context context) {
        super(context);
        setImageResource(R.drawable.ic_face_unlock_indicator);
        setColorFilter(COLOR_IDLE);
        setClickable(false);
        setLongClickable(false);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        setTranslationZ(0f);
        setAlpha(0f);
        setVisibility(View.GONE);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mUpdateMonitor == null) {
            mUpdateMonitor = Dependency.get(KeyguardUpdateMonitor.class);
        }
        if (mUpdateMonitor != null) {
            mKeyguardVisible = mUpdateMonitor.isKeyguardVisible();
            mUpdateMonitor.registerCallback(mCallback);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopPulse();
        animate().cancel();
        if (mUpdateMonitor != null) {
            mUpdateMonitor.removeCallback(mCallback);
        }
    }

    private void showScanning() {
        animate().cancel();
        setColorFilter(COLOR_IDLE);
        setTranslationX(0f);
        setVisibility(View.VISIBLE);
        animate().alpha(0.95f).scaleX(1f).scaleY(1f).setDuration(160).start();
        if (mPulseAnimator == null) {
            mPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    this,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1.06f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1.06f));
            mPulseAnimator.setDuration(650);
            mPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
            mPulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
            mPulseAnimator.start();
        }
    }

    private void stopPulse() {
        if (mPulseAnimator != null) {
            mPulseAnimator.cancel();
            mPulseAnimator = null;
        }
    }

    private void hideDelayed(long delayMs) {
        animate().cancel();
        animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setStartDelay(delayMs).setDuration(200)
                .withEndAction(() -> {
                    setVisibility(View.GONE);
                    setTranslationX(0f);
                }).start();
    }

    private void hideNow() {
        stopPulse();
        animate().cancel();
        setAlpha(0f);
        setScaleX(1f);
        setScaleY(1f);
        setTranslationX(0f);
        setVisibility(View.GONE);
    }
}
