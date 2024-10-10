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

import android.app.ActivityManager;
import android.app.SynchronousUserSwitchObserver;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;

public final class ShakeGestureService {

    private static final String TAG = "ShakeGestureService";

    public static final int ACTION_FLASHLIGHT = 15;

    private static final String SHAKE_GESTURES_ENABLED = "shake_gestures_enabled";
    private static final String SHAKE_GESTURES_ACTION = "shake_gestures_action";
    private static final String SHAKE_GESTURES_INTENSITY = "shake_gestures_intensity";
    private static final int DEFAULT_INTENSITY = 3;
    private static final int USER_ALL = UserHandle.USER_ALL;

    private final Context mContext;
    private ShakeGestureUtils mShakeGestureUtils;
    private static volatile ShakeGestureService instance;
    private final ShakeGesturesCallbacks mShakeCallbacks;

    private final SettingsObserver mSettingsObserver;
    private volatile boolean mShakeServiceEnabled = false;

    private final ShakeGestureUtils.OnShakeListener mShakeListener;

    public interface ShakeGesturesCallbacks {
        void onShake();
    }

    private ShakeGestureService(Context context, ShakeGesturesCallbacks callback) {
        mContext = context;
        mShakeCallbacks = callback;
        mShakeListener = () -> {
            if (mShakeServiceEnabled && mShakeCallbacks != null) {
                mShakeCallbacks.onShake();
            }
        };
        mSettingsObserver = new SettingsObserver(BackgroundThread.getHandler());
    }

    public static synchronized ShakeGestureService getInstance(Context context,
            ShakeGesturesCallbacks callback) {
        if (instance == null) {
            synchronized (ShakeGestureService.class) {
                if (instance == null) {
                    instance = new ShakeGestureService(context, callback);
                }
            }
        }
        return instance;
    }

    public void onStart() {
        if (mShakeGestureUtils == null) {
            mShakeGestureUtils = new ShakeGestureUtils(mContext);
        }
        updateSettings();
        mSettingsObserver.observe();
        try {
            ActivityManager.getService().registerUserSwitchObserver(
                    new SynchronousUserSwitchObserver() {
                        @Override
                        public void onUserSwitching(int newUserId) {}

                        @Override
                        public void onUserSwitchComplete(int newUserId) {
                            BackgroundThread.getHandler().post(() -> updateSettings());
                        }
                    },
                    TAG);
        } catch (RemoteException e) {
            Slog.w(TAG, "Failed to register user switch observer", e);
        }
        if (mShakeServiceEnabled) {
            mShakeGestureUtils.registerListener(mShakeListener);
        }
    }

    public void setInteractive(boolean interactive) {
        if (mShakeGestureUtils != null) {
            mShakeGestureUtils.setInteractive(interactive);
        }
    }

    private void updateSettings() {
        final ContentResolver resolver = mContext.getContentResolver();
        boolean wasShakeServiceEnabled = mShakeServiceEnabled;
        mShakeServiceEnabled = Settings.System.getIntForUser(
                resolver, SHAKE_GESTURES_ENABLED, 0, UserHandle.USER_CURRENT) == 1;
        int action = Settings.System.getIntForUser(
                resolver, SHAKE_GESTURES_ACTION, 0, UserHandle.USER_CURRENT);
        int intensity = Settings.System.getIntForUser(
                resolver, SHAKE_GESTURES_INTENSITY, DEFAULT_INTENSITY, UserHandle.USER_CURRENT);
        if (mShakeGestureUtils != null) {
            mShakeGestureUtils.setShakeIntensity(intensity);
            mShakeGestureUtils.setChopChopMode(action == ACTION_FLASHLIGHT);
            if (mShakeServiceEnabled && !wasShakeServiceEnabled) {
                mShakeGestureUtils.registerListener(mShakeListener);
            } else if (!mShakeServiceEnabled && wasShakeServiceEnabled) {
                mShakeGestureUtils.unregisterListener(mShakeListener);
            }
        }
    }

    class SettingsObserver extends ContentObserver {
        SettingsObserver(Handler handler) {
            super(handler);
        }

        void observe() {
            final ContentResolver resolver = mContext.getContentResolver();
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SHAKE_GESTURES_ENABLED), false, this, USER_ALL);
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SHAKE_GESTURES_ACTION), false, this, USER_ALL);
            resolver.registerContentObserver(
                    Settings.System.getUriFor(SHAKE_GESTURES_INTENSITY), false, this, USER_ALL);
        }

        @Override
        public void onChange(boolean selfChange) {
            updateSettings();
        }
    }
}
