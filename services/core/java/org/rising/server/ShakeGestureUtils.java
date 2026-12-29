/*
 * Copyright (C) 2023-2024 The RisingOS Android Project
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

package org.rising.server;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorEventListener2;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;

import java.util.ArrayList;
import java.util.List;

/**
 * Detects shake and Moto-style double-chop gestures without touching proximity or touch drivers.
 *
 * Deep-sleep fallback tiers (strictly avoiding TYPE_PROXIMITY / virtual proximity):
 *   1. Hardware wake-up TYPE_ACCELEROMETER (if exposed by HAL) -> used directly.
 *   2. Non-wakeup accelerometer WITH FIFO (>= 256 events) + wake-up motion trigger
 *      (TYPE_SIGNIFICANT_MOTION -> TYPE_TILT_DETECTOR -> TYPE_PICK_UP_GESTURE -> TYPE_MOTION_DETECT)
 *      -> batched low-power FIFO during sleep (0 AP wakes), flushed on wake trigger inside a
 *         short bounded PARTIAL_WAKE_LOCK window with rate-limit backoff.
 *   3. Non-wakeup accelerometer WITHOUT FIFO + wake-up motion trigger
 *      -> accelerometer unregistered during sleep (0 idle accel power), enabled briefly on trigger.
 *   4. No wake-up accelerometer and no wake-up trigger
 *      -> screen-on only (unregistered in sleep to avoid pointless battery drain).
 */
public class ShakeGestureUtils implements SensorEventListener2 {

    private static final String TAG = "ShakeGestureUtils";

    // Sampling rates & FIFO batching
    private static final int CHOP_SAMPLING_PERIOD_US = 20_000;      // 50 Hz sleep FIFO batch
    private static final int CHOP_LIVE_SAMPLING_PERIOD_US = 20_000; // 50 Hz active/probe
    private static final int SLEEP_BATCH_LATENCY_US = 10_000_000;   // 10 s FIFO batch (0 AP wakes)
    private static final int MIN_FIFO_FOR_SLEEP_BATCH = 256;

    // Sleep probe & battery backoff limits
    private static final long PROBE_WINDOW_MS = 4_000L;
    private static final long PROBE_WAKE_LOCK_TIMEOUT_MS = 4_500L;
    private static final long FLUSH_FALLBACK_DELAY_MS = 120L;
    private static final long NORMAL_REARM_DELAY_MS = 300L;
    private static final long BACKOFF_REARM_DELAY_MS = 5_000L;
    // 8 empty wakes * (4s probe + 1.5s rearm) = 44s, so the window must exceed 44s
    // or the backoff counter resets before MAX_EMPTY_TRIGGERS can ever be reached.
    private static final long EMPTY_WAKE_WINDOW_MS = 60_000L;
    private static final int MAX_EMPTY_TRIGGERS = 8;

    // Shared detector constants
    static final long CHOP_MIN_GAP_MS = 110L;
    static final long CHOP_MAX_GAP_MS = 750L;
    static final long CHOP_COOLDOWN_MS = 1_200L;
    static final long STALE_EVENT_MAX_AGE_MS = 4_000L;
    static final long MAX_SAMPLE_GAP_MS = 500L;
    static final float GRAVITY_TAU_MS = 450f;
    static final float PEAK_RELEASE_RATIO = 0.55f;
    // Free-fall + impact drop suppression (adapted from TopexGuy's ShakeDetector)
    static final float FREE_FALL_LOW_MS2 = 1.6f;     // near-zero total accel during fall
    static final long FREE_FALL_MIN_MS = 120L;
    static final float IMPACT_MS2 = 49.0f;           // ~5 g impact spike ending the fall
    static final long DROP_SUPPRESS_MS = 1_200L;

    private final Object mLock = new Object();
    private final Context mContext;
    private final Handler mHandler;
    private final SensorManager mSensorManager;
    private final PowerManager mPowerManager;
    private final PowerManager.WakeLock mProbeWakeLock;
    private final Sensor mAccelerometer;
    private final boolean mHasWakeUpAccelerometer;
    private final boolean mHasFifo;
    private final List<Sensor> mWakeTriggers = new ArrayList<>();
    private final ArrayList<OnShakeListener> mListeners = new ArrayList<>();

    private final ChopDetector mChopDetector = new ChopDetector();

    // State guarded by mLock
    private boolean mInteractive = true;
    private boolean mChopChopMode = false;
    private int mShakeIntensity = 3;
    private boolean mAccelRegistered = false;
    private boolean mAccelBatched = false;
    private int mAccelSamplingPeriodUs = -1;
    private boolean mTriggerArmed = false;
    private int mActiveTriggerIndex = -1;
    private boolean mProbing = false;
    private boolean mProbeMatched = false;
    private boolean mWaitingFlush = false;
    private int mEmptyWakeCount = 0;
    private long mFirstEmptyWakeMs = 0L;
    private long mNextTriggerAllowedMs = 0L;
    private long mLastShakeElapsedMs = -CHOP_COOLDOWN_MS;

    // Normal (non-chop) shake detector state guarded by mLock
    private long mLastUpdateTimeMs = 0L;
    private float mLastX = 0f;
    private float mLastY = 0f;
    private float mLastZ = 0f;

    private final TriggerEventListener mTriggerListener = new TriggerEventListener() {
        @Override
        public void onTrigger(TriggerEvent event) {
            onWakeTriggerFired();
        }
    };

    private final SensorEventListener mTiltTriggerListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            onWakeTriggerFired();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    private final Runnable mProbeTimeoutRunnable = () -> {
        synchronized (mLock) {
            if (!mProbing) {
                return;
            }
            finishProbeLocked(true);
        }
    };

    private final Runnable mFlushFallbackRunnable = () -> {
        synchronized (mLock) {
            if (!mProbing || !mWaitingFlush) {
                return;
            }
            mWaitingFlush = false;
            switchAccelToLiveDuringProbeLocked();
        }
    };

    private final Runnable mRearmTriggerRunnable = () -> {
        synchronized (mLock) {
            updateRegistrationLocked();
        }
    };

    public interface OnShakeListener {
        void onShake();
    }

    public ShakeGestureUtils(Context context) {
        mContext = context;
        mHandler = BackgroundThread.getHandler();
        mSensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        mPowerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (mPowerManager != null) {
            mInteractive = mPowerManager.isInteractive();
            mProbeWakeLock = mPowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "ShakeGestureUtils.probeWakeLock");
            mProbeWakeLock.setReferenceCounted(false);
        } else {
            mProbeWakeLock = null;
        }

        Sensor accel = null;
        if (mSensorManager != null) {
            accel = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true);
            if (accel == null) {
                accel = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, false);
            }
            if (accel == null) {
                accel = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }
        }
        mAccelerometer = accel;
        mHasWakeUpAccelerometer = mAccelerometer != null && mAccelerometer.isWakeUpSensor();
        mHasFifo = mAccelerometer != null
                && mAccelerometer.getFifoMaxEventCount() >= MIN_FIFO_FOR_SLEEP_BATCH;

        // Prioritize fast-responding triggers ahead of TYPE_SIGNIFICANT_MOTION (which targets
        // sustained displacement/walking and often misses quick stationary double-chops) and
        // TYPE_MOTION_DETECT (which requires >=5s of continuous motion per Android CDD).
        // Empty-wake backoff bounds standby power if a tilt/pickup trigger fires in-pocket.
        if (mSensorManager != null && mAccelerometer != null && !mHasWakeUpAccelerometer) {
            addWakeTriggerIfPresent(Sensor.TYPE_TILT_DETECTOR);
            addWakeTriggerIfPresent(Sensor.TYPE_PICK_UP_GESTURE);
            addWakeTriggerIfPresent(Sensor.TYPE_SIGNIFICANT_MOTION);
            addWakeTriggerIfPresent(Sensor.TYPE_MOTION_DETECT);
        }

        Slog.i(TAG, "Init: accel=" + (mAccelerometer != null ? mAccelerometer.getName() : "none")
                + " wakeUp=" + mHasWakeUpAccelerometer
                + " fifo=" + (mAccelerometer != null ? mAccelerometer.getFifoMaxEventCount() : 0)
                + " triggers=" + mWakeTriggers.size()
                + " interactive=" + mInteractive);
    }

    private void addWakeTriggerIfPresent(int sensorType) {
        Sensor sensor = mSensorManager.getDefaultSensor(sensorType, true);
        if (sensor != null && sensor.isWakeUpSensor()) {
            mWakeTriggers.add(sensor);
        }
    }

    public void setChopChopMode(boolean enabled) {
        synchronized (mLock) {
            if (mChopChopMode == enabled) {
                return;
            }
            mChopChopMode = enabled;
            mChopDetector.reset();
            if (!enabled) {
                stopProbeLocked(true);
            }
            updateRegistrationLocked();
        }
    }

    public void setShakeIntensity(int intensity) {
        synchronized (mLock) {
            mShakeIntensity = Math.max(1, Math.min(12, intensity));
        }
    }

    public void setInteractive(boolean interactive) {
        synchronized (mLock) {
            if (mInteractive == interactive) {
                return;
            }
            mInteractive = interactive;
            if (interactive) {
                // Screen woke up: reset backoff and stop any sleep probe immediately.
                mEmptyWakeCount = 0;
                mFirstEmptyWakeMs = 0L;
                mNextTriggerAllowedMs = 0L;
                stopProbeLocked(true);
                mHandler.removeCallbacks(mRearmTriggerRunnable);
            }
            mChopDetector.reset();
            updateRegistrationLocked();
        }
    }

    public void registerListener(OnShakeListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (mLock) {
            if (!mListeners.contains(listener)) {
                mListeners.add(listener);
                updateRegistrationLocked();
            }
        }
    }

    public void unregisterListener(OnShakeListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (mLock) {
            mListeners.remove(listener);
            if (mListeners.isEmpty()) {
                updateRegistrationLocked();
            }
        }
    }

    private void updateRegistrationLocked() {
        if (mSensorManager == null || mAccelerometer == null || mListeners.isEmpty()) {
            stopAllLocked();
            return;
        }

        // Tier 1: Hardware wake-up accelerometer works in both screen-on and deep sleep,
        // but only keep it active during sleep for flashlight chop-chop mode.
        if (mHasWakeUpAccelerometer) {
            disarmTriggerLocked();
            stopProbeLocked(true);
            if (!mInteractive && !mChopChopMode) {
                unregisterAccelLocked();
                return;
            }
            int periodUs = mChopChopMode
                    ? CHOP_LIVE_SAMPLING_PERIOD_US : SensorManager.SENSOR_DELAY_UI;
            ensureAccelRegisteredLocked(periodUs, 0, false);
            return;
        }

        // Screen ON (non-wakeup accelerometer): direct low-latency listening.
        if (mInteractive) {
            disarmTriggerLocked();
            stopProbeLocked(true);
            int periodUs = mChopChopMode
                    ? CHOP_LIVE_SAMPLING_PERIOD_US : SensorManager.SENSOR_DELAY_UI;
            ensureAccelRegisteredLocked(periodUs, 0, false);
            return;
        }

        // Screen OFF: only flashlight chop-chop mode attempts deep-sleep wake detection.
        if (!mChopChopMode || mWakeTriggers.isEmpty()) {
            stopAllLocked();
            return;
        }

        // Already in an active wake probe window; let it finish cleanly.
        if (mProbing) {
            return;
        }

        // Tier 2: FIFO batched accelerometer during sleep (0 AP wakes).
        // Tier 3: No FIFO -> unregister accelerometer during sleep (0 idle sensor power).
        if (mHasFifo) {
            ensureAccelRegisteredLocked(CHOP_SAMPLING_PERIOD_US, SLEEP_BATCH_LATENCY_US, true);
        } else {
            unregisterAccelLocked();
        }

        armTriggerWithBackoffLocked();
    }

    private void stopAllLocked() {
        mHandler.removeCallbacks(mRearmTriggerRunnable);
        stopProbeLocked(true);
        disarmTriggerLocked();
        unregisterAccelLocked();
        mChopDetector.reset();
    }

    private void ensureAccelRegisteredLocked(int samplingPeriodUs, int maxReportLatencyUs,
            boolean batched) {
        if (mAccelRegistered && mAccelBatched == batched
                && mAccelSamplingPeriodUs == samplingPeriodUs) {
            return;
        }
        if (mAccelRegistered) {
            unregisterAccelLocked();
        }
        boolean ok = mSensorManager.registerListener(
                this, mAccelerometer, samplingPeriodUs, maxReportLatencyUs, mHandler);
        if (ok) {
            mAccelRegistered = true;
            mAccelBatched = batched;
            mAccelSamplingPeriodUs = samplingPeriodUs;
        } else {
            Slog.w(TAG, "Failed to register accelerometer (batched=" + batched + ")");
        }
    }

    private void unregisterAccelLocked() {
        if (!mAccelRegistered || mSensorManager == null) {
            return;
        }
        mSensorManager.unregisterListener(this, mAccelerometer);
        mAccelRegistered = false;
        mAccelBatched = false;
        mAccelSamplingPeriodUs = -1;
    }

    private void armTriggerWithBackoffLocked() {
        if (mTriggerArmed || mWakeTriggers.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long delay = mNextTriggerAllowedMs - now;
        if (delay > 0L) {
            mHandler.removeCallbacks(mRearmTriggerRunnable);
            mHandler.postDelayed(mRearmTriggerRunnable, delay);
            return;
        }
        armNextAvailableTriggerLocked();
    }

    private void armNextAvailableTriggerLocked() {
        for (int i = 0; i < mWakeTriggers.size(); i++) {
            Sensor trigger = mWakeTriggers.get(i);
            boolean armed;
            if (trigger.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT) {
                armed = mSensorManager.requestTriggerSensor(mTriggerListener, trigger);
            } else {
                // e.g. TYPE_TILT_DETECTOR (special-trigger reporting mode)
                armed = mSensorManager.registerListener(
                        mTiltTriggerListener, trigger, SensorManager.SENSOR_DELAY_NORMAL, 0,
                        mHandler);
            }
            if (armed) {
                mTriggerArmed = true;
                mActiveTriggerIndex = i;
                return;
            }
            Slog.w(TAG, "Failed to arm wake trigger: " + trigger.getName());
        }
        Slog.w(TAG, "No wake trigger could be armed; falling back to screen-on only");
        unregisterAccelLocked();
    }

    private void disarmTriggerLocked() {
        mHandler.removeCallbacks(mRearmTriggerRunnable);
        if (!mTriggerArmed || mSensorManager == null) {
            return;
        }
        if (mActiveTriggerIndex >= 0 && mActiveTriggerIndex < mWakeTriggers.size()) {
            Sensor trigger = mWakeTriggers.get(mActiveTriggerIndex);
            if (trigger.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT) {
                mSensorManager.cancelTriggerSensor(mTriggerListener, trigger);
            } else {
                mSensorManager.unregisterListener(mTiltTriggerListener, trigger);
            }
        }
        mTriggerArmed = false;
        mActiveTriggerIndex = -1;
    }

    private void onWakeTriggerFired() {
        synchronized (mLock) {
            // One-shot trigger auto-disarms; special-trigger tilt listener must be unregistered.
            if (mActiveTriggerIndex >= 0 && mActiveTriggerIndex < mWakeTriggers.size()) {
                Sensor trigger = mWakeTriggers.get(mActiveTriggerIndex);
                if (trigger.getReportingMode() != Sensor.REPORTING_MODE_ONE_SHOT) {
                    mSensorManager.unregisterListener(mTiltTriggerListener, trigger);
                }
            }
            mTriggerArmed = false;
            mActiveTriggerIndex = -1;

            if (mSensorManager == null || mAccelerometer == null
                    || mListeners.isEmpty() || !mChopChopMode || mInteractive || mProbing) {
                return;
            }

            mProbing = true;
            mProbeMatched = false;
            if (mProbeWakeLock != null) {
                mProbeWakeLock.acquire(PROBE_WAKE_LOCK_TIMEOUT_MS);
            }

            if (mAccelBatched) {
                // Flush buffered FIFO events first so Chop 1 arrives with its real timestamp
                // before switching to zero-latency live delivery for Chop 2.
                boolean flushed = mSensorManager.flush(this);
                if (flushed) {
                    mWaitingFlush = true;
                    mHandler.removeCallbacks(mFlushFallbackRunnable);
                    mHandler.postDelayed(mFlushFallbackRunnable, FLUSH_FALLBACK_DELAY_MS);
                } else {
                    mWaitingFlush = false;
                    switchAccelToLiveDuringProbeLocked();
                }
            } else {
                mWaitingFlush = false;
                ensureAccelRegisteredLocked(CHOP_LIVE_SAMPLING_PERIOD_US, 0, false);
            }

            mHandler.removeCallbacks(mProbeTimeoutRunnable);
            mHandler.postDelayed(mProbeTimeoutRunnable, PROBE_WINDOW_MS);
        }
    }

    private void switchAccelToLiveDuringProbeLocked() {
        if (!mProbing || mInteractive || !mChopChopMode || mListeners.isEmpty()) {
            return;
        }
        ensureAccelRegisteredLocked(CHOP_LIVE_SAMPLING_PERIOD_US, 0, false);
    }

    private void finishProbeLocked(boolean releaseWakeLock) {
        boolean matched = mProbeMatched;
        stopProbeLocked(releaseWakeLock);

        long now = SystemClock.elapsedRealtime();
        if (matched) {
            mEmptyWakeCount = 0;
            mFirstEmptyWakeMs = 0L;
            mNextTriggerAllowedMs = now + NORMAL_REARM_DELAY_MS;
        } else {
            if (mFirstEmptyWakeMs == 0L || (now - mFirstEmptyWakeMs) > EMPTY_WAKE_WINDOW_MS) {
                mFirstEmptyWakeMs = now;
                mEmptyWakeCount = 1;
            } else {
                mEmptyWakeCount++;
            }
            long delay = (mEmptyWakeCount >= MAX_EMPTY_TRIGGERS)
                    ? BACKOFF_REARM_DELAY_MS
                    : NORMAL_REARM_DELAY_MS;
            mNextTriggerAllowedMs = now + delay;
        }

        updateRegistrationLocked();
    }

    private void stopProbeLocked(boolean releaseWakeLock) {
        mHandler.removeCallbacks(mProbeTimeoutRunnable);
        mHandler.removeCallbacks(mFlushFallbackRunnable);
        mWaitingFlush = false;
        mProbing = false;
        mProbeMatched = false;
        if (releaseWakeLock && mProbeWakeLock != null && mProbeWakeLock.isHeld()) {
            mProbeWakeLock.release();
        }
    }

    @Override
    public void onFlushCompleted(Sensor sensor) {
        if (sensor == null || sensor.getType() != Sensor.TYPE_ACCELEROMETER) {
            return;
        }
        synchronized (mLock) {
            if (!mProbing || !mWaitingFlush) {
                return;
            }
            mHandler.removeCallbacks(mFlushFallbackRunnable);
            mWaitingFlush = false;
            switchAccelToLiveDuringProbeLocked();
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || event.values.length < 3) {
            return;
        }

        boolean releaseProbeWakeLock = false;
        List<OnShakeListener> listenersToNotify = null;
        synchronized (mLock) {
            if (mListeners.isEmpty()) {
                return;
            }
            long elapsedNowMs = SystemClock.elapsedRealtime();
            if (mChopChopMode) {
                long eventMs = (event.timestamp > 0L) ? (event.timestamp / 1_000_000L) : elapsedNowMs;
                if (mChopDetector.processSample(
                        event.values[0], event.values[1], event.values[2],
                        eventMs, elapsedNowMs, mShakeIntensity)) {
                    if (elapsedNowMs - mLastShakeElapsedMs >= CHOP_COOLDOWN_MS) {
                        mLastShakeElapsedMs = elapsedNowMs;
                        listenersToNotify = new ArrayList<>(mListeners);
                        if (mProbing) {
                            mProbeMatched = true;
                            finishProbeLocked(false);
                            releaseProbeWakeLock = true;
                        }
                    }
                }
            } else {
                long timeInterval = elapsedNowMs - mLastUpdateTimeMs;
                if (timeInterval < (mShakeIntensity * 14f)) {
                    return;
                }
                mLastUpdateTimeMs = elapsedNowMs;
                float x = event.values[0];
                float y = event.values[1];
                float z = event.values[2];
                float deltaX = x - mLastX;
                float deltaY = y - mLastY;
                float deltaZ = z - mLastZ;
                mLastX = x;
                mLastY = y;
                mLastZ = z;
                double speed = Math.sqrt(deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ)
                        * 1000.0 / Math.max(1L, timeInterval);
                if (speed >= mShakeIntensity * 100f
                        && elapsedNowMs - mLastShakeElapsedMs >= 1_000L) {
                    mLastShakeElapsedMs = elapsedNowMs;
                    listenersToNotify = new ArrayList<>(mListeners);
                }
            }
        }

        if (listenersToNotify != null) {
            for (OnShakeListener listener : listenersToNotify) {
                listener.onShake();
            }
        }

        if (releaseProbeWakeLock) {
            synchronized (mLock) {
                if (!mProbing && mProbeWakeLock != null && mProbeWakeLock.isHeld()) {
                    mProbeWakeLock.release();
                }
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    /**
     * Pure, sampling-rate-independent Moto-style double-chop detector.
     * Uses an adaptive low-pass gravity filter + peak hysteresis on hardware event timestamps,
     * so 15 Hz, 25 Hz, 50 Hz, 100 Hz, and flushed FIFO bursts all behave identically.
     */
    static final class ChopDetector {
        private boolean mHasGravity = false;
        private float mGravityX = 0f;
        private long mLastEventMs = 0L;
        private long mLastChopEventMs = 0L;
        private float mLastChopSign = 0f;
        private boolean mInPeak = false;
        private float mLastPeakSign = 0f;
        private long mLastAcceptedEventMs = -CHOP_COOLDOWN_MS;
        private long mFreeFallStartMs = 0L;
        private long mDropSuppressUntilMs = -1L;

        private int mGravityInitSamples = 0;

        void reset() {
            mHasGravity = false;
            mGravityX = 0f;
            mGravityInitSamples = 0;
            mLastEventMs = 0L;
            mLastChopEventMs = 0L;
            mLastChopSign = 0f;
            mInPeak = false;
            mLastPeakSign = 0f;
            mFreeFallStartMs = 0L;
            mDropSuppressUntilMs = -1L;
        }

        boolean processSample(float x, float y, float z, long eventMs, long elapsedNowMs,
                int intensity) {
            // Drop stale buffered events from deep-sleep history (e.g. old pocket bumps).
            if (elapsedNowMs - eventMs > STALE_EVENT_MAX_AGE_MS) {
                return false;
            }
            if (!mHasGravity || eventMs < mLastEventMs || (eventMs - mLastEventMs) > MAX_SAMPLE_GAP_MS) {
                float initMag = (float) Math.sqrt(x * x + y * y + z * z);
                // Avoid locking gravity baseline onto a mid-chop peak right after wake-up;
                // seeding mGravityX from an accelerating sample cancels part of linearX and
                // forces the user to shake much harder during screen-off probes.
                if (mGravityInitSamples < 4
                        && Math.abs(initMag - SensorManager.GRAVITY_EARTH) > 3.0f) {
                    mGravityX = 0f;
                    mGravityInitSamples++;
                } else {
                    mGravityX = x;
                    mGravityInitSamples = 0;
                }
                mHasGravity = true;
                mLastEventMs = eventMs;
                mLastChopEventMs = 0L;
                mLastChopSign = 0f;
                mInPeak = false;
                mLastPeakSign = 0f;
                mFreeFallStartMs = 0L;
                return false;
            }

            long dtMs = Math.max(1L, eventMs - mLastEventMs);
            mLastEventMs = eventMs;

            // Keep gravity filter updated continuously so post-drop chops read cleanly.
            float alpha = GRAVITY_TAU_MS / (GRAVITY_TAU_MS + dtMs);
            mGravityX = alpha * mGravityX + (1f - alpha) * x;

            // Free-fall + impact drop suppression: never conflicts with normal side-to-side chops
            // because gravity (~9.8 m/s^2) keeps total magnitude high during wrist chops.
            float totalMag = (float) Math.sqrt(x * x + y * y + z * z);
            if (totalMag < FREE_FALL_LOW_MS2) {
                if (mFreeFallStartMs == 0L) {
                    mFreeFallStartMs = eventMs;
                } else if ((eventMs - mFreeFallStartMs) >= FREE_FALL_MIN_MS) {
                    mDropSuppressUntilMs = eventMs + DROP_SUPPRESS_MS;
                    mLastChopEventMs = 0L;
                    mLastChopSign = 0f;
                    mInPeak = false;
                }
            } else if (mFreeFallStartMs != 0L) {
                if ((eventMs - mFreeFallStartMs) >= FREE_FALL_MIN_MS || totalMag >= IMPACT_MS2) {
                    mDropSuppressUntilMs = eventMs + DROP_SUPPRESS_MS;
                    mLastChopEventMs = 0L;
                    mLastChopSign = 0f;
                    mInPeak = false;
                }
                mFreeFallStartMs = 0L;
            }
            if (eventMs < mDropSuppressUntilMs) {
                return false;
            }

            float linearX = x - mGravityX;

            float threshold = 10.0f + (intensity * 1.5f);
            float absX = Math.abs(linearX);
            float sign = Math.signum(linearX);

            // Hysteresis: wait until acceleration settles OR flips polarity before counting next peak.
            if (mInPeak) {
                if (absX < threshold * PEAK_RELEASE_RATIO || (sign != 0f && sign != mLastPeakSign)) {
                    mInPeak = false;
                }
                if (mInPeak) {
                    return false;
                }
            }

            if (absX < threshold) {
                return false;
            }

            if (eventMs - mLastAcceptedEventMs < CHOP_COOLDOWN_MS) {
                mInPeak = true;
                mLastPeakSign = sign;
                return false;
            }

            if (mLastChopEventMs == 0L || (eventMs - mLastChopEventMs) > CHOP_MAX_GAP_MS) {
                mLastChopEventMs = eventMs;
                mLastChopSign = sign;
                mInPeak = true;
                mLastPeakSign = sign;
                return false;
            }

            if ((eventMs - mLastChopEventMs) >= CHOP_MIN_GAP_MS && sign != mLastChopSign) {
                mLastChopEventMs = 0L;
                mLastChopSign = 0f;
                mInPeak = true;
                mLastPeakSign = sign;
                mLastAcceptedEventMs = eventMs;
                return true;
            }

            // Same-direction re-peak within window: keep waiting for opposite chop.
            mInPeak = true;
            mLastPeakSign = sign;
            return false;
        }
    }
}
