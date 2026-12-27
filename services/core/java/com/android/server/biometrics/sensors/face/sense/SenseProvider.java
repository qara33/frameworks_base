/*
 * Copyright (C) 2020-2025 Paranoid Android
 * Copyright (C) 2026 LineagePlus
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

package com.android.server.biometrics.sensors.face.sense;

import static android.hardware.face.FaceManager.getErrorString;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.SynchronousUserSwitchObserver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.UserInfo;
import android.hardware.biometrics.BiometricAuthenticator;
import android.hardware.biometrics.BiometricConstants;
import android.hardware.biometrics.BiometricFaceConstants;
import android.hardware.biometrics.BiometricSourceType;
import android.hardware.biometrics.BiometricsProtoEnums;
import android.hardware.biometrics.IBiometricService;
import android.hardware.biometrics.IInvalidationCallback;
import android.hardware.biometrics.ITestSession;
import android.hardware.biometrics.ITestSessionCallback;
import android.hardware.biometrics.SensorProperties;
import android.hardware.biometrics.events.AuthenticationErrorInfo;
import android.hardware.biometrics.events.AuthenticationStartedInfo;
import android.hardware.biometrics.events.AuthenticationStoppedInfo;
import android.hardware.face.Face;
import android.hardware.face.FaceAuthenticateOptions;
import android.hardware.face.FaceEnrollOptions;
import android.hardware.face.FaceSensorProperties;
import android.hardware.face.FaceSensorPropertiesInternal;
import android.hardware.face.IFaceServiceReceiver;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.UserManager;
import android.util.Slog;
import android.util.proto.ProtoOutputStream;
import android.view.Surface;

import com.android.server.biometrics.BiometricHandlerProvider;
import com.android.server.biometrics.BiometricsProto;
import com.android.server.biometrics.SensorServiceStateProto;
import com.android.server.biometrics.SensorStateProto;
import com.android.server.biometrics.UserStateProto;
import com.android.server.biometrics.Utils;
import com.android.server.biometrics.log.BiometricContext;
import com.android.server.biometrics.log.BiometricLogger;
import com.android.server.biometrics.sensors.AcquisitionClient;
import com.android.server.biometrics.sensors.AuthSessionCoordinator;
import com.android.server.biometrics.sensors.AuthenticationClient;
import com.android.server.biometrics.sensors.AuthenticationStateListeners;
import com.android.server.biometrics.sensors.BaseClientMonitor;
import com.android.server.biometrics.sensors.BiometricScheduler;
import com.android.server.biometrics.sensors.BiometricStateCallback;
import com.android.server.biometrics.sensors.BiometricUtils;
import com.android.server.biometrics.sensors.ClientMonitorCallback;
import com.android.server.biometrics.sensors.ClientMonitorCallbackConverter;
import com.android.server.biometrics.sensors.ClientMonitorCompositeCallback;
import com.android.server.biometrics.sensors.EnrollClient;
import com.android.server.biometrics.sensors.EnumerateConsumer;
import com.android.server.biometrics.sensors.ErrorConsumer;
import com.android.server.biometrics.sensors.GenerateChallengeClient;
import com.android.server.biometrics.sensors.HalClientMonitor;
import com.android.server.biometrics.sensors.InternalCleanupClient;
import com.android.server.biometrics.sensors.InternalEnumerateClient;
import com.android.server.biometrics.sensors.LockoutResetDispatcher;
import com.android.server.biometrics.sensors.LockoutTracker;
import com.android.server.biometrics.sensors.PerformanceTracker;
import com.android.server.biometrics.sensors.RemovalClient;
import com.android.server.biometrics.sensors.RemovalConsumer;
import com.android.server.biometrics.sensors.RevokeChallengeClient;
import com.android.server.biometrics.sensors.face.FaceUtils;
import com.android.server.biometrics.sensors.face.LockoutHalImpl;
import com.android.server.biometrics.sensors.face.ServiceProvider;
import com.android.server.biometrics.sensors.face.UsageStats;

import vendor.aospa.biometrics.face.ISenseService;
import vendor.aospa.biometrics.face.ISenseServiceReceiver;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * {@link ServiceProvider} bridge for ParanoidSense ({@code co.aospa.sense}).
 *
 * Keeps a single bound connection to {@code co.aospa.sense/.SenseService} and translates
 * Android 17 {@link BiometricScheduler} client monitors into {@link ISenseService} calls.
 */
public class SenseProvider implements ServiceProvider {

    private static final String TAG = "SenseProvider";

    public static final int SENSOR_ID = 1008;
    private static final int MAX_ENROLLMENTS_PER_USER = 1;
    private static final int ENROLL_TIMEOUT_SEC = 75;
    private static final int CHALLENGE_TIMEOUT_SEC = 600;
    private static final int BIND_TIMEOUT_MS = 5000;

    private static final String SENSE_PACKAGE = "co.aospa.sense";
    private static final String SENSE_SERVICE = "co.aospa.sense.SenseService";
    private static final String SENSE_BIND_ACTION = "co.aospa.sense.BIND";

    @NonNull private final Context mContext;
    @NonNull private final Handler mHandler;
    @NonNull private final BiometricStateCallback mBiometricStateCallback;
    @NonNull private final AuthenticationStateListeners mAuthenticationStateListeners;
    @NonNull private final LockoutResetDispatcher mLockoutResetDispatcher;
    @NonNull private final BiometricContext mBiometricContext;
    @NonNull private final AuthSessionCoordinator mAuthSessionCoordinator;
    @NonNull private final BiometricHandlerProvider mBiometricHandlerProvider;
    @NonNull private final FaceSensorPropertiesInternal mSensorProperties;
    @NonNull private final BiometricScheduler<ISenseService, ISenseService> mScheduler;
    @NonNull private final FaceUtils mFaceUtils;
    @NonNull private final LockoutHalImpl mLockoutTracker;
    @NonNull private final UsageStats mUsageStats;
    @NonNull private final Map<Integer, Long> mAuthenticatorIds = new ConcurrentHashMap<>();
    @NonNull private final AtomicLong mRequestCounter = new AtomicLong(0);
    @NonNull private final List<PendingBindAction> mPendingActions = new ArrayList<>();

    @Nullable private ISenseService mService;
    @Nullable private ServiceConnection mConnection;
    private int mBoundUserId = UserHandle.USER_NULL;
    private int mPendingUserId = UserHandle.USER_NULL;
    private boolean mBinding;
    private boolean mTestHalEnabled;
    private long mAuthStartTimeMs;
    private volatile boolean mSenseInstalledCached;
    private volatile long mSenseInstalledCheckedAtMs = -1L;

    private final Runnable mBindTimeoutRunnable = () -> {
        if (!mBinding) {
            return;
        }
        Slog.w(TAG, "Timed out binding to " + SENSE_PACKAGE + " for user " + mPendingUserId);
        unbindLocked();
        failPendingActions();
    };

    private static final class PendingBindAction {
        final int userId;
        final Runnable onConnected;
        final Runnable onFailed;

        PendingBindAction(int userId, Runnable onConnected, Runnable onFailed) {
            this.userId = userId;
            this.onConnected = onConnected;
            this.onFailed = onFailed;
        }
    }

    private final ISenseServiceReceiver mSenseReceiver = new ISenseServiceReceiver.Stub() {
        @Override
        public void onEnrollResult(int faceId, int userId, int remaining) {
            mHandler.post(() -> {
                final BaseClientMonitor client = mScheduler.getCurrentClient();
                if (!(client instanceof EnrollClient<?>)) {
                    Slog.w(TAG, "onEnrollResult for unexpected client: " + client);
                    return;
                }
                final EnrollClient<?> enrollClient = (EnrollClient<?>) client;
                if (userId != enrollClient.getTargetUserId()) {
                    Slog.w(TAG, "onEnrollResult for mismatched userId=" + userId);
                    return;
                }
                final Face face = new Face("", faceId, SENSOR_ID);
                enrollClient.onEnrollResult(face, remaining);
                if (remaining == 0) {
                    mAuthenticatorIds.put(userId, -1L);
                }
            });
        }

        @Override
        public void onAuthenticated(int faceId, int userId, byte[] token) {
            mHandler.post(() -> {
                final BaseClientMonitor client = mScheduler.getCurrentClient();
                if (!(client instanceof AuthenticationClient<?, ?>)) {
                    Slog.w(TAG, "onAuthenticated for unexpected client: " + client);
                    return;
                }
                final AuthenticationClient<?, ?> authClient =
                        (AuthenticationClient<?, ?>) client;
                if (userId != authClient.getTargetUserId()) {
                    Slog.w(TAG, "onAuthenticated for mismatched userId=" + userId);
                    return;
                }
                final boolean authenticated = faceId != 0;
                final ArrayList<Byte> tokenList = new ArrayList<>();
                if (token != null) {
                    for (byte b : token) {
                        tokenList.add(b);
                    }
                }
                final long latency = mAuthStartTimeMs > 0
                        ? System.currentTimeMillis() - mAuthStartTimeMs : 0L;
                mUsageStats.addEvent(new UsageStats.AuthenticationEvent(
                        mAuthStartTimeMs, latency, authenticated, 0 /* error */,
                        0 /* vendorError */, client.getTargetUserId()));
                mAuthStartTimeMs = 0L;
                if (authenticated) {
                    mLockoutTracker.setLockoutModeForUser(
                            client.getTargetUserId(), LockoutTracker.LOCKOUT_NONE);
                }
                final Face face = new Face("", faceId, SENSOR_ID);
                authClient.onAuthenticated(face, authenticated, tokenList);
            });
        }

        @Override
        public void onAcquired(int userId, int acquiredInfo, int vendorCode) {
            mHandler.post(() -> {
                final BaseClientMonitor client = mScheduler.getCurrentClient();
                if (!(client instanceof AcquisitionClient<?>)) {
                    Slog.w(TAG, "onAcquired for unexpected client: " + client);
                    return;
                }
                if (userId != client.getTargetUserId()) {
                    Slog.w(TAG, "onAcquired for mismatched userId=" + userId);
                    return;
                }
                ((AcquisitionClient<?>) client).onAcquired(acquiredInfo, vendorCode);
            });
        }

        @Override
        public void onError(int error, int vendorCode) {
            mHandler.post(() -> {
                final BaseClientMonitor client = mScheduler.getCurrentClient();
                if (client == null) {
                    Slog.w(TAG, "onError with null client: error=" + error
                            + ", vendor=" + vendorCode);
                    return;
                }
                final int userId = client.getTargetUserId();
                if (error == BiometricFaceConstants.FACE_ERROR_LOCKOUT) {
                    mLockoutTracker.setLockoutModeForUser(userId, LockoutTracker.LOCKOUT_TIMED);
                    PerformanceTracker.getInstanceForSensorId(SENSOR_ID)
                            .incrementTimedLockoutForUser(userId);
                } else if (error == BiometricFaceConstants.FACE_ERROR_LOCKOUT_PERMANENT) {
                    mLockoutTracker.setLockoutModeForUser(userId, LockoutTracker.LOCKOUT_PERMANENT);
                    PerformanceTracker.getInstanceForSensorId(SENSOR_ID)
                            .incrementPermanentLockoutForUser(userId);
                }
                if (client instanceof AuthenticationClient<?, ?>) {
                    final long latency = mAuthStartTimeMs > 0
                            ? System.currentTimeMillis() - mAuthStartTimeMs : 0L;
                    mUsageStats.addEvent(new UsageStats.AuthenticationEvent(
                            mAuthStartTimeMs, latency, false /* authenticated */, error,
                            vendorCode, userId));
                    mAuthStartTimeMs = 0L;
                }
                if (client instanceof ErrorConsumer) {
                    ((ErrorConsumer) client).onError(error, vendorCode);
                } else {
                    Slog.w(TAG, "onError for non-ErrorConsumer client: " + client);
                    client.getCallback().onClientFinished(client, false /* success */);
                }
            });
        }

        @Override
        public void onRemoved(int[] faceIds, int userId) {
            mHandler.post(() -> {
                final BaseClientMonitor client = mScheduler.getCurrentClient();
                if (!(client instanceof RemovalConsumer)) {
                    Slog.w(TAG, "onRemoved for unexpected client: " + client);
                    return;
                }
                final RemovalConsumer consumer = (RemovalConsumer) client;
                if (userId != client.getTargetUserId()) {
                    Slog.w(TAG, "onRemoved for mismatched userId=" + userId);
                    return;
                }
                if (faceIds == null || faceIds.length == 0) {
                    consumer.onRemoved(null, 0);
                    return;
                }
                for (int i = 0; i < faceIds.length; i++) {
                    final Face face = new Face("", faceIds[i], SENSOR_ID);
                    consumer.onRemoved(face, faceIds.length - 1 - i);
                }
            });
        }

        @Override
        public void onEnumerate(int[] faceIds, int userId) {
            mHandler.post(() -> {
                final BaseClientMonitor client = mScheduler.getCurrentClient();
                if (!(client instanceof EnumerateConsumer)) {
                    Slog.w(TAG, "onEnumerate for unexpected client: " + client);
                    return;
                }
                final EnumerateConsumer consumer = (EnumerateConsumer) client;
                if (userId != client.getTargetUserId()) {
                    Slog.w(TAG, "onEnumerate for mismatched userId=" + userId);
                    return;
                }
                if (faceIds == null || faceIds.length == 0) {
                    consumer.onEnumerationResult(null, 0);
                    return;
                }
                for (int i = 0; i < faceIds.length; i++) {
                    final Face face = new Face("", faceIds[i], SENSOR_ID);
                    consumer.onEnumerationResult(face, faceIds.length - 1 - i);
                }
            });
        }

        @Override
        public void onLockoutChanged(long duration) {
            mHandler.post(() -> {
                final int userId = mBoundUserId;
                if (userId == UserHandle.USER_NULL) {
                    Slog.w(TAG, "onLockoutChanged with unbound user");
                    return;
                }
                if (duration == 0) {
                    mLockoutTracker.setLockoutModeForUser(userId, LockoutTracker.LOCKOUT_NONE);
                    mLockoutResetDispatcher.notifyLockoutResetCallbacks(SENSOR_ID);
                } else if (duration == Long.MAX_VALUE) {
                    mLockoutTracker.setLockoutModeForUser(userId, LockoutTracker.LOCKOUT_PERMANENT);
                } else {
                    mLockoutTracker.setLockoutModeForUser(userId, LockoutTracker.LOCKOUT_TIMED);
                }
            });
        }
    };

    public SenseProvider(@NonNull Context context,
            @NonNull BiometricStateCallback biometricStateCallback,
            @NonNull AuthenticationStateListeners authenticationStateListeners,
            @NonNull LockoutResetDispatcher lockoutResetDispatcher,
            @NonNull BiometricContext biometricContext) {
        mContext = context;
        mBiometricHandlerProvider = BiometricHandlerProvider.getInstance();
        mHandler = mBiometricHandlerProvider.getFaceHandler();
        mBiometricStateCallback = biometricStateCallback;
        mAuthenticationStateListeners = authenticationStateListeners;
        mLockoutResetDispatcher = lockoutResetDispatcher;
        mBiometricContext = biometricContext;
        mAuthSessionCoordinator = biometricContext.getAuthSessionCoordinator();
        mFaceUtils = FaceUtils.getInstance(SENSOR_ID);
        mLockoutTracker = new LockoutHalImpl();
        mUsageStats = new UsageStats(context);

        mSensorProperties = new FaceSensorPropertiesInternal(
                SENSOR_ID,
                SensorProperties.STRENGTH_WEAK,
                MAX_ENROLLMENTS_PER_USER,
                Collections.emptyList(),
                FaceSensorProperties.TYPE_RGB,
                false /* supportsFaceDetection */,
                false /* supportsSelfIllumination */,
                false /* resetLockoutRequiresChallenge */);

        mScheduler = new BiometricScheduler<>(
                mHandler,
                BiometricScheduler.SENSOR_TYPE_FACE,
                null /* gestureAvailabilityDispatcher */,
                IBiometricService.Stub.asInterface(
                        ServiceManager.getService(Context.BIOMETRIC_SERVICE)),
                50 /* recentOperationsLimit */);

        try {
            ActivityManager.getService().registerUserSwitchObserver(
                    new SynchronousUserSwitchObserver() {
                        @Override
                        public void onUserSwitching(int newUserId) {
                            mHandler.post(() -> {
                                if (isSenseServiceInstalled()) {
                                    scheduleInternalCleanup(SENSOR_ID, newUserId,
                                            null /* callback */, true /* favorHalEnrollments */);
                                }
                            });
                        }
                    }, TAG);
        } catch (RemoteException e) {
            Slog.e(TAG, "Unable to register user switch observer", e);
        }

        mHandler.post(() -> {
            if (isSenseServiceInstalled()) {
                scheduleInternalCleanup(SENSOR_ID, ActivityManager.getCurrentUser(),
                        null /* callback */, true /* favorHalEnrollments */);
            }
        });
    }

    private boolean isSenseServiceInstalled() {
        // resolveService() is a binder call into PackageManager; auth checks run on the hot path.
        // Cache the result briefly so package changes still take effect without repeated IPC.
        final long now = SystemClock.elapsedRealtime();
        final long checkedAt = mSenseInstalledCheckedAtMs;
        if (checkedAt >= 0 && now - checkedAt < 5000L) {
            return mSenseInstalledCached;
        }
        final Intent intent = new Intent(SENSE_BIND_ACTION);
        intent.setComponent(new ComponentName(SENSE_PACKAGE, SENSE_SERVICE));
        final ResolveInfo info = mContext.getPackageManager().resolveService(
                intent, PackageManager.MATCH_SYSTEM_ONLY);
        final boolean installed = info != null;
        // Write value before volatile timestamp so readers observe the paired result.
        mSenseInstalledCached = installed;
        mSenseInstalledCheckedAtMs = now;
        return installed;
    }

    @Nullable
    private ISenseService getCurrentService() {
        return mService;
    }

    private void withService(int userId, @NonNull Runnable onConnected,
            @NonNull Runnable onFailed) {
        if (mService != null && mBoundUserId == userId) {
            onConnected.run();
            return;
        }
        if (!isSenseServiceInstalled()) {
            Slog.w(TAG, "SenseService package not installed: " + SENSE_PACKAGE);
            onFailed.run();
            return;
        }
        if (mBoundUserId != UserHandle.USER_NULL && mBoundUserId != userId) {
            unbindLocked();
        }
        if (mBinding && mPendingUserId != userId) {
            unbindLocked();
            failPendingActions();
        }
        mPendingActions.add(new PendingBindAction(userId, onConnected, onFailed));
        if (mBinding) {
            return;
        }
        mBinding = true;
        mPendingUserId = userId;
        final Intent intent = new Intent(SENSE_BIND_ACTION);
        intent.setComponent(new ComponentName(SENSE_PACKAGE, SENSE_SERVICE));
        intent.setIdentifier(String.valueOf(userId));
        intent.putExtra(Intent.EXTRA_USER_ID, userId);

        final ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                mHandler.post(() -> {
                    if (this != mConnection) {
                        return;
                    }
                    mHandler.removeCallbacks(mBindTimeoutRunnable);
                    mBinding = false;
                    final ISenseService service = ISenseService.Stub.asInterface(binder);
                    if (service == null) {
                        Slog.e(TAG, "Null ISenseService binder for user " + userId);
                        unbindLocked();
                        failPendingActions();
                        return;
                    }
                    try {
                        service.setCallback(mSenseReceiver);
                    } catch (RemoteException e) {
                        Slog.e(TAG, "Failed to register ISenseServiceReceiver", e);
                        unbindLocked();
                        failPendingActions();
                        return;
                    }
                    mService = service;
                    mBoundUserId = userId;
                    mPendingUserId = UserHandle.USER_NULL;
                    Slog.i(TAG, "Connected to SenseService for user " + userId);
                    final List<PendingBindAction> actions = new ArrayList<>(mPendingActions);
                    mPendingActions.clear();
                    for (PendingBindAction action : actions) {
                        if (action.userId == userId) {
                            action.onConnected.run();
                        } else {
                            action.onFailed.run();
                        }
                    }
                });
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                handleServiceLost(this, "disconnected");
            }

            @Override
            public void onBindingDied(ComponentName name) {
                handleServiceLost(this, "binding died");
            }

            @Override
            public void onNullBinding(ComponentName name) {
                handleServiceLost(this, "null binding");
            }
        };

        mConnection = conn;
        final long identity = Binder.clearCallingIdentity();
        final boolean bound;
        try {
            bound = mContext.bindServiceAsUser(intent, conn,
                    Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT, UserHandle.SYSTEM);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (!bound) {
            Slog.e(TAG, "bindServiceAsUser returned false for " + SENSE_SERVICE);
            unbindLocked();
            failPendingActions();
            return;
        }
        mHandler.postDelayed(mBindTimeoutRunnable, BIND_TIMEOUT_MS);
    }

    private void handleServiceLost(@NonNull ServiceConnection conn, @NonNull String reason) {
        mHandler.post(() -> {
            if (conn != mConnection) {
                return;
            }
            Slog.w(TAG, "SenseService " + reason + " (user " + mBoundUserId + ")");
            mHandler.removeCallbacks(mBindTimeoutRunnable);
            PerformanceTracker.getInstanceForSensorId(SENSOR_ID).incrementHALDeathCount();
            unbindLocked();
            failPendingActions();
            final BaseClientMonitor client = mScheduler.getCurrentClient();
            if (client instanceof ErrorConsumer) {
                ((ErrorConsumer) client).onError(
                        BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0 /* vendorCode */);
            } else if (client != null) {
                client.getCallback().onClientFinished(client, false /* success */);
            }
        });
    }

    private void unbindLocked() {
        mHandler.removeCallbacks(mBindTimeoutRunnable);
        final ServiceConnection conn = mConnection;
        mConnection = null;
        mService = null;
        mBinding = false;
        mBoundUserId = UserHandle.USER_NULL;
        mPendingUserId = UserHandle.USER_NULL;
        if (conn != null) {
            try {
                mContext.unbindService(conn);
            } catch (IllegalArgumentException e) {
                Slog.w(TAG, "Ignoring unbindService error", e);
            }
        }
    }

    private void failPendingActions() {
        final List<PendingBindAction> actions = new ArrayList<>(mPendingActions);
        mPendingActions.clear();
        for (PendingBindAction action : actions) {
            action.onFailed.run();
        }
    }

    private BiometricLogger createLogger(int statsAction, int statsClient) {
        return new BiometricLogger(mContext, mHandler, BiometricsProtoEnums.MODALITY_FACE,
                statsAction, statsClient, null /* authenticationStatsCollector */);
    }

    @Override
    public boolean containsSensor(int sensorId) {
        return sensorId == SENSOR_ID;
    }

    @NonNull
    @Override
    public List<FaceSensorPropertiesInternal> getSensorProperties() {
        return Collections.singletonList(mSensorProperties);
    }

    @Nullable
    @Override
    public FaceSensorPropertiesInternal getSensorProperties(int sensorId) {
        return containsSensor(sensorId) ? mSensorProperties : null;
    }

    @Override
    public boolean isHardwareDetected(int sensorId) {
        return containsSensor(sensorId) && isSenseServiceInstalled();
    }

    @Override
    public boolean hasEnrollments(int sensorId, int userId) {
        return containsSensor(sensorId)
                && !mFaceUtils.getBiometricsForUser(mContext, userId).isEmpty();
    }

    @Override
    public long getAuthenticatorId(int sensorId, int userId) {
        return mAuthenticatorIds.getOrDefault(userId, 0L);
    }

    @Override
    @LockoutTracker.LockoutMode
    public int getLockoutModeForUser(int sensorId, int userId) {
        return mLockoutTracker.getLockoutModeForUser(userId);
    }

    @NonNull
    @Override
    public List<Face> getEnrolledFaces(int sensorId, int userId) {
        return containsSensor(sensorId)
                ? mFaceUtils.getBiometricsForUser(mContext, userId)
                : Collections.emptyList();
    }

    @Override
    public void scheduleInvalidateAuthenticatorId(int sensorId, int userId,
            @NonNull IInvalidationCallback callback) {
        try {
            callback.onCompleted();
        } catch (RemoteException e) {
            Slog.e(TAG, "Unable to complete invalidation callback", e);
        }
    }

    @Override
    public void scheduleGenerateChallenge(int sensorId, int userId, @NonNull IBinder token,
            @NonNull IFaceServiceReceiver receiver, String opPackageName) {
        mHandler.post(() -> withService(userId, () -> {
            final SenseGenerateChallengeClient client = new SenseGenerateChallengeClient(
                    mContext, this::getCurrentService, token,
                    new ClientMonitorCallbackConverter(receiver), userId, opPackageName, sensorId,
                    createLogger(BiometricsProtoEnums.ACTION_UNKNOWN,
                            BiometricsProtoEnums.CLIENT_UNKNOWN),
                    mBiometricContext);
            mScheduler.scheduleClientMonitor(client);
        }, () -> {
            try {
                receiver.onChallengeGenerated(sensorId, userId, 0L);
            } catch (RemoteException e) {
                Slog.e(TAG, "Unable to send zero challenge", e);
            }
        }));
    }

    @Override
    public void scheduleRevokeChallenge(int sensorId, int userId, @NonNull IBinder token,
            @NonNull String opPackageName, long challenge) {
        mHandler.post(() -> withService(userId, () -> {
            final SenseRevokeChallengeClient client = new SenseRevokeChallengeClient(
                    mContext, this::getCurrentService, token, userId, opPackageName, sensorId,
                    createLogger(BiometricsProtoEnums.ACTION_UNKNOWN,
                            BiometricsProtoEnums.CLIENT_UNKNOWN),
                    mBiometricContext);
            mScheduler.scheduleClientMonitor(client);
        }, () -> Slog.w(TAG, "Unable to bind SenseService for revokeChallenge")));
    }

    @Override
    public long scheduleEnroll(int sensorId, @NonNull IBinder token,
            @NonNull byte[] hardwareAuthToken, int userId, @NonNull IFaceServiceReceiver receiver,
            @NonNull String opPackageName, @NonNull int[] disabledFeatures,
            @Nullable Surface previewSurface, boolean debugConsent, FaceEnrollOptions options) {
        final long id = mRequestCounter.incrementAndGet();
        final int enrollReason = options != null
                ? options.getEnrollReason() : FaceEnrollOptions.ENROLL_REASON_UNKNOWN;
        mHandler.post(() -> withService(userId, () -> {
            final SenseEnrollClient client = new SenseEnrollClient(
                    mContext, this::getCurrentService, token,
                    new ClientMonitorCallbackConverter(receiver), userId, hardwareAuthToken,
                    opPackageName, id, mFaceUtils, disabledFeatures, ENROLL_TIMEOUT_SEC, sensorId,
                    createLogger(BiometricsProtoEnums.ACTION_ENROLL,
                            BiometricsProtoEnums.CLIENT_UNKNOWN),
                    mBiometricContext, enrollReason);
            mScheduler.scheduleClientMonitor(client, mBiometricStateCallback);
        }, () -> {
            try {
                receiver.onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
            } catch (RemoteException e) {
                Slog.e(TAG, "Unable to send enroll bind error", e);
            }
        }));
        return id;
    }

    @Override
    public void cancelEnrollment(int sensorId, @NonNull IBinder token, long requestId) {
        mHandler.post(() -> mScheduler.cancelEnrollment(token, requestId));
    }

    @Override
    public long scheduleFaceDetect(@NonNull IBinder token,
            @NonNull ClientMonitorCallbackConverter callback,
            @NonNull FaceAuthenticateOptions options, int statsClient) {
        Slog.w(TAG, "scheduleFaceDetect is not supported by SenseProvider");
        return -1;
    }

    @Override
    public void cancelFaceDetect(int sensorId, @NonNull IBinder token, long requestId) {
        // Not supported.
    }

    @Override
    public long scheduleAuthenticate(@NonNull IBinder token, long operationId,
            int cookie, @NonNull ClientMonitorCallbackConverter callback,
            @NonNull FaceAuthenticateOptions options, boolean restricted,
            int statsClient, boolean allowBackgroundAuthentication) {
        final long id = mRequestCounter.incrementAndGet();
        scheduleAuthenticate(token, operationId, cookie, callback, options, id,
                restricted, statsClient, allowBackgroundAuthentication);
        return id;
    }

    @Override
    public void scheduleAuthenticate(@NonNull IBinder token, long operationId,
            int cookie, @NonNull ClientMonitorCallbackConverter callback,
            @NonNull FaceAuthenticateOptions options, long requestId, boolean restricted,
            int statsClient, boolean allowBackgroundAuthentication) {
        mHandler.post(() -> {
            final int userId = options.getUserId();
            final int sensorId = options.getSensorId();
            withService(userId, () -> {
                final SenseAuthenticationClient client = new SenseAuthenticationClient(
                        mContext, this::getCurrentService, token, requestId, callback, operationId,
                        restricted, options, cookie,
                        createLogger(BiometricsProtoEnums.ACTION_AUTHENTICATE, statsClient),
                        mBiometricContext, mLockoutTracker, allowBackgroundAuthentication,
                        Utils.getCurrentStrength(sensorId));
                mScheduler.scheduleClientMonitor(client, new ClientMonitorCompositeCallback(
                        mBiometricStateCallback,
                        new ClientMonitorCallback() {
                            @Override
                            public void onClientStarted(@NonNull BaseClientMonitor clientMonitor) {
                                mBiometricHandlerProvider.getBiometricCallbackHandler().post(() ->
                                        mAuthSessionCoordinator.authStartedFor(
                                                userId, sensorId, requestId));
                            }

                            @Override
                            public void onClientFinished(@NonNull BaseClientMonitor clientMonitor,
                                    boolean success) {
                                mBiometricHandlerProvider.getBiometricCallbackHandler().post(() ->
                                        mAuthSessionCoordinator.authEndedFor(
                                                userId, Utils.getCurrentStrength(sensorId),
                                                sensorId, requestId, client.wasAuthSuccessful()));
                            }
                        }));
            }, () -> {
                try {
                    callback.onError(sensorId, cookie,
                            BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Unable to send auth bind error", e);
                }
            });
        });
    }

    @Override
    public void cancelAuthentication(int sensorId, @NonNull IBinder token, long requestId) {
        mHandler.post(() -> mScheduler.cancelAuthenticationOrDetection(token, requestId));
    }

    @Override
    public void scheduleRemove(int sensorId, @NonNull IBinder token, int faceId, int userId,
            @NonNull IFaceServiceReceiver receiver, @NonNull String opPackageName) {
        scheduleRemoveInternal(sensorId, token, faceId, userId, receiver, opPackageName);
    }

    @Override
    public void scheduleRemoveAll(int sensorId, @NonNull IBinder token, int userId,
            @NonNull IFaceServiceReceiver receiver, @NonNull String opPackageName) {
        scheduleRemoveInternal(sensorId, token, 0 /* all */, userId, receiver, opPackageName);
    }

    private void scheduleRemoveInternal(int sensorId, @NonNull IBinder token, int faceId,
            int userId, @NonNull IFaceServiceReceiver receiver, @NonNull String opPackageName) {
        mHandler.post(() -> withService(userId, () -> {
            final SenseRemovalClient client = new SenseRemovalClient(
                    mContext, this::getCurrentService, token,
                    new ClientMonitorCallbackConverter(receiver), faceId, userId, opPackageName,
                    mFaceUtils, sensorId,
                    createLogger(BiometricsProtoEnums.ACTION_REMOVE,
                            BiometricsProtoEnums.CLIENT_UNKNOWN),
                    mBiometricContext, mAuthenticatorIds,
                    BiometricsProtoEnums.UNENROLL_REASON_USER_REQUEST);
            mScheduler.scheduleClientMonitor(client, mBiometricStateCallback);
        }, () -> {
            try {
                receiver.onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
            } catch (RemoteException e) {
                Slog.e(TAG, "Unable to send remove bind error", e);
            }
        }));
    }

    @Override
    public void scheduleResetLockout(int sensorId, int userId, @NonNull byte[] hardwareAuthToken) {
        mHandler.post(() -> withService(userId, () -> {
            final SenseResetLockoutClient client = new SenseResetLockoutClient(
                    mContext, this::getCurrentService, userId, mContext.getOpPackageName(),
                    sensorId,
                    createLogger(BiometricsProtoEnums.ACTION_UNKNOWN,
                            BiometricsProtoEnums.CLIENT_UNKNOWN),
                    mBiometricContext, hardwareAuthToken);
            mScheduler.scheduleClientMonitor(client);
        }, () -> Slog.w(TAG, "Unable to bind SenseService for resetLockout")));
    }

    @Override
    public void scheduleSetFeature(int sensorId, @NonNull IBinder token, int userId, int feature,
            boolean enabled, @NonNull byte[] hardwareAuthToken,
            @NonNull IFaceServiceReceiver receiver, @NonNull String opPackageName) {
        mHandler.post(() -> withService(userId, () -> {
            final ISenseService service = getCurrentService();
            final List<Face> faces = mFaceUtils.getBiometricsForUser(mContext, userId);
            final int faceId = faces.isEmpty() ? 0 : faces.get(0).getBiometricId();
            if (service == null || faceId == 0) {
                notifyFeatureSet(receiver, false, feature);
                return;
            }
            try {
                service.setFeature(feature, enabled, hardwareAuthToken, faceId);
                notifyFeatureSet(receiver, true, feature);
            } catch (RemoteException e) {
                Slog.e(TAG, "Unable to call setFeature", e);
                notifyFeatureSet(receiver, false, feature);
            }
        }, () -> notifyFeatureSet(receiver, false, feature)));
    }

    @Override
    public void scheduleGetFeature(int sensorId, @NonNull IBinder token, int userId, int feature,
            @NonNull ClientMonitorCallbackConverter callback, @NonNull String opPackageName) {
        mHandler.post(() -> withService(userId, () -> {
            final ISenseService service = getCurrentService();
            final List<Face> faces = mFaceUtils.getBiometricsForUser(mContext, userId);
            final int faceId = faces.isEmpty() ? 0 : faces.get(0).getBiometricId();
            if (service == null || faceId == 0) {
                notifyFeatureGet(callback, false, feature, false);
                return;
            }
            try {
                final boolean value = service.getFeature(feature, faceId);
                notifyFeatureGet(callback, true, feature, value);
            } catch (RemoteException e) {
                Slog.e(TAG, "Unable to call getFeature", e);
                notifyFeatureGet(callback, false, feature, false);
            }
        }, () -> notifyFeatureGet(callback, false, feature, false)));
    }

    private void notifyFeatureSet(@NonNull IFaceServiceReceiver receiver, boolean success,
            int feature) {
        try {
            receiver.onFeatureSet(success, feature);
        } catch (RemoteException e) {
            Slog.e(TAG, "Unable to send onFeatureSet", e);
        }
    }

    private void notifyFeatureGet(@NonNull ClientMonitorCallbackConverter callback, boolean success,
            int feature, boolean value) {
        try {
            callback.onFeatureGet(success, new int[]{feature}, new boolean[]{value});
        } catch (RemoteException e) {
            Slog.e(TAG, "Unable to send onFeatureGet", e);
        }
    }

    @Override
    public void startPreparedClient(int sensorId, int cookie) {
        mHandler.post(() -> mScheduler.startPreparedClient(cookie));
    }

    @Override
    public void scheduleInternalCleanup(int sensorId, int userId,
            @Nullable ClientMonitorCallback callback) {
        scheduleInternalCleanup(sensorId, userId, callback, false /* favorHalEnrollments */);
    }

    @Override
    public void scheduleInternalCleanup(int sensorId, int userId,
            @Nullable ClientMonitorCallback callback, boolean favorHalEnrollments) {
        mHandler.post(() -> {
            final SenseInternalCleanupClient client = new SenseInternalCleanupClient(
                    mContext, this::getCurrentService, userId, mContext.getOpPackageName(),
                    sensorId,
                    createLogger(BiometricsProtoEnums.ACTION_ENUMERATE,
                            BiometricsProtoEnums.CLIENT_UNKNOWN),
                    mBiometricContext, mFaceUtils, mAuthenticatorIds);
            if (favorHalEnrollments) {
                client.setFavorHalEnrollments();
            }
            mScheduler.scheduleClientMonitor(client,
                    new ClientMonitorCompositeCallback(callback, mBiometricStateCallback));
        });
    }

    @Override
    public void scheduleWatchdog(int sensorId) {
        mHandler.post(mScheduler::startWatchdog);
    }

    @Override
    public void dumpProtoState(int sensorId, @NonNull ProtoOutputStream proto,
            boolean clearSchedulerBuffer) {
        if (!containsSensor(sensorId)) {
            return;
        }
        final long sensorToken = proto.start(SensorServiceStateProto.SENSOR_STATES);
        proto.write(SensorStateProto.SENSOR_ID, mSensorProperties.sensorId);
        proto.write(SensorStateProto.MODALITY, SensorStateProto.FACE);
        proto.write(SensorStateProto.CURRENT_STRENGTH,
                Utils.getCurrentStrength(mSensorProperties.sensorId));
        proto.write(SensorStateProto.SCHEDULER, mScheduler.dumpProtoState(clearSchedulerBuffer));

        for (UserInfo user : UserManager.get(mContext).getUsers()) {
            final int userId = user.getUserHandle().getIdentifier();
            final long userToken = proto.start(SensorStateProto.USER_STATES);
            proto.write(UserStateProto.USER_ID, userId);
            proto.write(UserStateProto.NUM_ENROLLED,
                    mFaceUtils.getBiometricsForUser(mContext, userId).size());
            proto.end(userToken);
        }

        proto.write(SensorStateProto.RESET_LOCKOUT_REQUIRES_HARDWARE_AUTH_TOKEN,
                mSensorProperties.resetLockoutRequiresHardwareAuthToken);
        proto.write(SensorStateProto.RESET_LOCKOUT_REQUIRES_CHALLENGE,
                mSensorProperties.resetLockoutRequiresChallenge);
        proto.end(sensorToken);
    }

    @Override
    public void dumpProtoMetrics(int sensorId, @NonNull FileDescriptor fd) {
        // No proto metrics for ParanoidSense.
    }

    @Override
    public void dumpInternal(int sensorId, @NonNull PrintWriter pw) {
        pw.println("service: " + TAG + " (" + SENSE_PACKAGE + ")");
        pw.println("installed: " + isSenseServiceInstalled()
                + ", bound: " + (mService != null)
                + ", boundUserId: " + mBoundUserId);
        final PerformanceTracker tracker = PerformanceTracker.getInstanceForSensorId(sensorId);
        pw.println("HAL deaths since last reboot: " + tracker.getHALDeathCount());
        for (UserInfo user : UserManager.get(mContext).getUsers()) {
            final int userId = user.getUserHandle().getIdentifier();
            pw.println("User " + userId
                    + ": enrolled=" + mFaceUtils.getBiometricsForUser(mContext, userId).size()
                    + ", lockout=" + mLockoutTracker.getLockoutModeForUser(userId));
        }
        mScheduler.dump(pw);
        mUsageStats.print(pw);
    }

    @Override
    public void dumpHal(int sensorId, @NonNull FileDescriptor fd, @NonNull String[] args) {
        // No native HAL to dump.
    }

    @NonNull
    @Override
    public ITestSession createTestSession(int sensorId, @NonNull ITestSessionCallback callback,
            @NonNull String opPackageName) {
        return new ITestSession.Stub() {
            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void setTestHalEnabled(boolean enabled) {
                super.setTestHalEnabled_enforcePermission();
                mTestHalEnabled = enabled;
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void startEnroll(int userId) {
                super.startEnroll_enforcePermission();
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void finishEnroll(int userId) {
                super.finishEnroll_enforcePermission();
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void acceptAuthentication(int userId) {
                super.acceptAuthentication_enforcePermission();
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void rejectAuthentication(int userId) {
                super.rejectAuthentication_enforcePermission();
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void notifyAcquired(int userId, int acquireInfo) {
                super.notifyAcquired_enforcePermission();
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void notifyError(int userId, int errorCode) {
                super.notifyError_enforcePermission();
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public void cleanupInternalState(int userId) throws RemoteException {
                super.cleanupInternalState_enforcePermission();
                callback.onCleanupStarted(userId);
                scheduleInternalCleanup(sensorId, userId, new ClientMonitorCallback() {
                    @Override
                    public void onClientFinished(@NonNull BaseClientMonitor clientMonitor,
                            boolean success) {
                        try {
                            callback.onCleanupFinished(userId);
                        } catch (RemoteException e) {
                            Slog.e(TAG, "Unable to notify cleanup finished", e);
                        }
                    }
                });
            }

            @android.annotation.EnforcePermission(android.Manifest.permission.TEST_BIOMETRIC)
            @Override
            public int getSensorId() {
                super.getSensorId_enforcePermission();
                return SENSOR_ID;
            }
        };
    }

    private final class SenseGenerateChallengeClient
            extends GenerateChallengeClient<ISenseService> {
        SenseGenerateChallengeClient(@NonNull Context context,
                @NonNull Supplier<ISenseService> lazyDaemon, @NonNull IBinder token,
                @NonNull ClientMonitorCallbackConverter listener, int userId,
                @NonNull String owner, int sensorId, @NonNull BiometricLogger logger,
                @NonNull BiometricContext biometricContext) {
            super(context, lazyDaemon, token, listener, userId, owner, sensorId, logger,
                    biometricContext);
        }

        @Override
        protected void startHalOperation() {
            withService(getTargetUserId(), () -> {
                if (isAlreadyDone()) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    sendZeroChallenge(false);
                    return;
                }
                try {
                    final long challenge = service.generateChallenge(CHALLENGE_TIMEOUT_SEC);
                    getListener().onChallengeGenerated(getSensorId(), getTargetUserId(), challenge);
                    mCallback.onClientFinished(this, true /* success */);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Unable to generateChallenge", e);
                    sendZeroChallenge(false);
                }
            }, () -> sendZeroChallenge(false));
        }

        private void sendZeroChallenge(boolean success) {
            try {
                getListener().onChallengeGenerated(getSensorId(), getTargetUserId(), 0L);
            } catch (RemoteException e) {
                Slog.e(TAG, "Unable to send zero challenge", e);
            }
            mCallback.onClientFinished(this, success);
        }
    }

    private final class SenseRevokeChallengeClient extends RevokeChallengeClient<ISenseService> {
        SenseRevokeChallengeClient(@NonNull Context context,
                @NonNull Supplier<ISenseService> lazyDaemon, @NonNull IBinder token,
                int userId, @NonNull String owner, int sensorId, @NonNull BiometricLogger logger,
                @NonNull BiometricContext biometricContext) {
            super(context, lazyDaemon, token, userId, owner, sensorId, logger, biometricContext);
        }

        @Override
        protected void startHalOperation() {
            withService(getTargetUserId(), () -> {
                if (isAlreadyDone()) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                try {
                    service.revokeChallenge();
                    mCallback.onClientFinished(this, true /* success */);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Unable to revokeChallenge", e);
                    mCallback.onClientFinished(this, false /* success */);
                }
            }, () -> mCallback.onClientFinished(this, false /* success */));
        }
    }

    private final class SenseEnrollClient extends EnrollClient<ISenseService> {
        private final int[] mDisabledFeatures;
        private final int mEnrollReason;

        SenseEnrollClient(@NonNull Context context, @NonNull Supplier<ISenseService> lazyDaemon,
                @NonNull IBinder token, @NonNull ClientMonitorCallbackConverter listener,
                int userId, @NonNull byte[] hardwareAuthToken, @NonNull String owner,
                long requestId, @NonNull BiometricUtils<Face> utils,
                @NonNull int[] disabledFeatures, int timeoutSec, int sensorId,
                @NonNull BiometricLogger logger, @NonNull BiometricContext biometricContext,
                int enrollReason) {
            super(context, lazyDaemon, token, listener, userId, hardwareAuthToken, owner, utils,
                    timeoutSec, sensorId, false /* shouldVibrate */, logger, biometricContext,
                    BiometricFaceConstants.reasonToMetric(enrollReason));
            setRequestId(requestId);
            mDisabledFeatures = disabledFeatures;
            mEnrollReason = enrollReason;
        }

        @Override
        protected boolean hasReachedEnrollmentLimit() {
            return mFaceUtils.getBiometricsForUser(getContext(), getTargetUserId()).size()
                    >= MAX_ENROLLMENTS_PER_USER;
        }

        @Override
        protected void startHalOperation() {
            mAuthenticationStateListeners.onAuthenticationStarted(
                    new AuthenticationStartedInfo.Builder(
                            BiometricSourceType.FACE,
                            getRequestReasonFromFaceEnrollReason(mEnrollReason)).build());
            withService(getTargetUserId(), () -> {
                if (isAlreadyDone()) {
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                    return;
                }
                try {
                    service.enroll(mHardwareAuthToken, mTimeoutSec, mDisabledFeatures);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Remote exception when requesting enroll", e);
                    onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                }
            }, () -> {
                if (!isAlreadyDone()) {
                    onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                }
            });
        }

        @Override
        public void onError(int error, int vendorCode) {
            mAuthenticationStateListeners.onAuthenticationError(
                    new AuthenticationErrorInfo.Builder(
                            BiometricSourceType.FACE,
                            getRequestReasonFromFaceEnrollReason(mEnrollReason),
                            getErrorString(getContext(), error, vendorCode),
                            error).build());
            super.onError(error, vendorCode);
            mAuthenticationStateListeners.onAuthenticationStopped(
                    new AuthenticationStoppedInfo.Builder(
                            BiometricSourceType.FACE,
                            getRequestReasonFromFaceEnrollReason(mEnrollReason)).build());
        }

        @Override
        protected void stopHalOperation() {
            mAuthenticationStateListeners.onAuthenticationStopped(
                    new AuthenticationStoppedInfo.Builder(
                            BiometricSourceType.FACE,
                            getRequestReasonFromFaceEnrollReason(mEnrollReason)).build());
            final ISenseService service = getFreshDaemon();
            if (service != null) {
                try {
                    service.cancel();
                } catch (RemoteException e) {
                    Slog.e(TAG, "Remote exception when canceling enroll", e);
                }
            }
        }
    }

    private final class SenseAuthenticationClient
            extends AuthenticationClient<ISenseService, FaceAuthenticateOptions> {
        private int mLastAcquire = BiometricFaceConstants.FACE_ACQUIRED_UNKNOWN;

        SenseAuthenticationClient(@NonNull Context context,
                @NonNull Supplier<ISenseService> lazyDaemon, @NonNull IBinder token,
                long requestId, @NonNull ClientMonitorCallbackConverter listener,
                long operationId, boolean restricted, @NonNull FaceAuthenticateOptions options,
                int cookie, @NonNull BiometricLogger logger,
                @NonNull BiometricContext biometricContext, @NonNull LockoutTracker lockoutTracker,
                boolean allowBackgroundAuthentication, int sensorStrength) {
            super(context, lazyDaemon, token, listener, operationId, restricted, options, cookie,
                    false /* requireConfirmation */, logger, biometricContext,
                    false /* isStrongBiometric */, null /* taskStackListener */, lockoutTracker,
                    allowBackgroundAuthentication, true /* shouldVibrate */, sensorStrength);
            setRequestId(requestId);
        }

        @Override
        protected void startHalOperation() {
            mAuthStartTimeMs = System.currentTimeMillis();
            mAuthenticationStateListeners.onAuthenticationStarted(
                    new AuthenticationStartedInfo.Builder(
                            BiometricSourceType.FACE, getRequestReason()).build());
            withService(getTargetUserId(), () -> {
                if (isAlreadyDone()) {
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                    return;
                }
                try {
                    service.authenticate(mOperationId);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Remote exception when requesting authenticate", e);
                    onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                }
            }, () -> {
                if (!isAlreadyDone()) {
                    onError(BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0);
                }
            });
        }

        @Override
        protected void stopHalOperation() {
            mAuthenticationStateListeners.onAuthenticationStopped(
                    new AuthenticationStoppedInfo.Builder(
                            BiometricSourceType.FACE, getRequestReason()).build());
            final ISenseService service = getFreshDaemon();
            if (service != null) {
                try {
                    service.cancel();
                } catch (RemoteException e) {
                    Slog.e(TAG, "Remote exception when canceling authenticate", e);
                }
            }
        }

        @Override
        public void onError(@BiometricConstants.Errors int error, int vendorCode) {
            // startHalOperation() emits onAuthenticationStarted; balance it on every error
            // path (bind timeout, service death, HAL error, lockout) as FaceAuthenticationClient
            // does, otherwise authentication state listeners stay stuck in the started state.
            mAuthenticationStateListeners.onAuthenticationError(
                    new AuthenticationErrorInfo.Builder(
                            BiometricSourceType.FACE,
                            getRequestReason(),
                            getErrorString(getContext(), error, vendorCode),
                            error).build());
            super.onError(error, vendorCode);
            mAuthenticationStateListeners.onAuthenticationStopped(
                    new AuthenticationStoppedInfo.Builder(
                            BiometricSourceType.FACE, getRequestReason()).build());
        }

        @Override
        public void onAuthenticated(BiometricAuthenticator.Identifier identifier,
                boolean authenticated, ArrayList<Byte> token) {
            super.onAuthenticated(identifier, authenticated, token);
            if (authenticated) {
                vibrateSuccess();
            }
        }

        @Override
        public void onAcquired(int acquiredInfo, int vendorCode) {
            mLastAcquire = acquiredInfo;
            super.onAcquired(acquiredInfo, vendorCode);
        }

        @Override
        public boolean wasUserDetected() {
            return mLastAcquire != BiometricFaceConstants.FACE_ACQUIRED_NOT_DETECTED
                    && mLastAcquire != BiometricFaceConstants.FACE_ACQUIRED_SENSOR_DIRTY
                    && mLastAcquire != BiometricFaceConstants.FACE_ACQUIRED_UNKNOWN;
        }

        @Override
        protected void handleLifecycleAfterAuth(boolean authenticated) {
            mAuthenticationStateListeners.onAuthenticationStopped(
                    new AuthenticationStoppedInfo.Builder(
                            BiometricSourceType.FACE, getRequestReason()).build());
            mCallback.onClientFinished(this, true /* success */);
        }
    }

    private final class SenseRemovalClient extends RemovalClient<Face, ISenseService> {
        private final int mFaceId;

        SenseRemovalClient(@NonNull Context context, @NonNull Supplier<ISenseService> lazyDaemon,
                @NonNull IBinder token, @Nullable ClientMonitorCallbackConverter listener,
                int faceId, int userId, @NonNull String owner,
                @NonNull BiometricUtils<Face> utils, int sensorId,
                @NonNull BiometricLogger logger, @NonNull BiometricContext biometricContext,
                @NonNull Map<Integer, Long> authenticatorIds, int reason) {
            super(context, lazyDaemon, token, listener, userId, owner, utils, sensorId, logger,
                    biometricContext, authenticatorIds, reason);
            mFaceId = faceId;
        }

        @Override
        protected void startHalOperation() {
            withService(getTargetUserId(), () -> {
                if (isAlreadyDone()) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                try {
                    service.remove(mFaceId);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Remote exception when requesting remove", e);
                    mCallback.onClientFinished(this, false /* success */);
                }
            }, () -> mCallback.onClientFinished(this, false /* success */));
        }
    }

    private final class SenseInternalEnumerateClient
            extends InternalEnumerateClient<ISenseService> {
        SenseInternalEnumerateClient(@NonNull Context context,
                @NonNull Supplier<ISenseService> lazyDaemon, @NonNull IBinder token, int userId,
                @NonNull String owner, @NonNull List<Face> enrolledList,
                @NonNull BiometricUtils<Face> utils, int sensorId,
                @NonNull BiometricLogger logger, @NonNull BiometricContext biometricContext) {
            super(context, lazyDaemon, token, userId, owner, enrolledList, utils, sensorId, logger,
                    biometricContext);
        }

        @Override
        protected void startHalOperation() {
            withService(getTargetUserId(), () -> {
                if (isAlreadyDone()) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                try {
                    service.enumerate();
                } catch (RemoteException e) {
                    Slog.e(TAG, "Remote exception when requesting enumerate", e);
                    mCallback.onClientFinished(this, false /* success */);
                }
            }, () -> mCallback.onClientFinished(this, false /* success */));
        }

        @Override
        protected int getModality() {
            return BiometricsProtoEnums.MODALITY_FACE;
        }
    }

    private final class SenseInternalCleanupClient
            extends InternalCleanupClient<Face, ISenseService> {
        SenseInternalCleanupClient(@NonNull Context context,
                @NonNull Supplier<ISenseService> lazyDaemon, int userId, @NonNull String owner,
                int sensorId, @NonNull BiometricLogger logger,
                @NonNull BiometricContext biometricContext, @NonNull BiometricUtils<Face> utils,
                @NonNull Map<Integer, Long> authenticatorIds) {
            super(context, lazyDaemon, userId, owner, sensorId, logger, biometricContext, utils,
                    authenticatorIds);
        }

        @Override
        protected InternalEnumerateClient<ISenseService> getEnumerateClient(Context context,
                Supplier<ISenseService> lazyDaemon, IBinder token, int userId, String owner,
                List<Face> enrolledList, BiometricUtils<Face> utils, int sensorId,
                @NonNull BiometricLogger logger, @NonNull BiometricContext biometricContext) {
            return new SenseInternalEnumerateClient(context, lazyDaemon, token, userId, owner,
                    enrolledList, utils, sensorId, logger, biometricContext);
        }

        @Override
        protected RemovalClient<Face, ISenseService> getRemovalClient(Context context,
                Supplier<ISenseService> lazyDaemon, IBinder token, int biometricId, int userId,
                String owner, BiometricUtils<Face> utils, int sensorId,
                @NonNull BiometricLogger logger, @NonNull BiometricContext biometricContext,
                Map<Integer, Long> authenticatorIds, int reason) {
            return new SenseRemovalClient(context, lazyDaemon, token, null /* listener */,
                    biometricId, userId, owner, utils, sensorId, logger, biometricContext,
                    authenticatorIds, reason);
        }

        @Override
        protected void onAddUnknownTemplate(int userId,
                @NonNull BiometricAuthenticator.Identifier identifier) {
            mBiometricUtils.addBiometricForUser(getContext(), getTargetUserId(), (Face) identifier);
        }

        @Override
        protected int getModality() {
            return BiometricsProtoEnums.MODALITY_FACE;
        }
    }

    private final class SenseResetLockoutClient extends HalClientMonitor<ISenseService>
            implements ErrorConsumer {
        @NonNull private final byte[] mHardwareAuthToken;

        SenseResetLockoutClient(@NonNull Context context,
                @NonNull Supplier<ISenseService> lazyDaemon, int userId, @NonNull String owner,
                int sensorId, @NonNull BiometricLogger logger,
                @NonNull BiometricContext biometricContext, @NonNull byte[] hardwareAuthToken) {
            super(context, lazyDaemon, null /* token */, null /* listener */, userId, owner,
                    0 /* cookie */, sensorId, logger, biometricContext,
                    false /* isMandatoryBiometrics */);
            mHardwareAuthToken = hardwareAuthToken;
        }

        @Override
        public void unableToStart() {
            // Nothing to do.
        }

        @Override
        public void start(@NonNull ClientMonitorCallback callback) {
            super.start(callback);
            startHalOperation();
        }

        @Override
        protected void startHalOperation() {
            final int userId = getTargetUserId();
            withService(userId, () -> {
                if (isAlreadyDone()) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                final ISenseService service = getFreshDaemon();
                if (service == null) {
                    mCallback.onClientFinished(this, false /* success */);
                    return;
                }
                try {
                    service.resetLockout(mHardwareAuthToken);
                    mLockoutTracker.setLockoutModeForUser(userId, LockoutTracker.LOCKOUT_NONE);
                    mAuthSessionCoordinator.resetLockoutFor(
                            userId, Utils.getCurrentStrength(getSensorId()), getRequestId());
                    mLockoutResetDispatcher.notifyLockoutResetCallbacks(getSensorId());
                    mCallback.onClientFinished(this, true /* success */);
                } catch (RemoteException e) {
                    Slog.e(TAG, "Unable to resetLockout", e);
                    mCallback.onClientFinished(this, false /* success */);
                }
            }, () -> mCallback.onClientFinished(this, false /* success */));
        }

        @Override
        public int getProtoEnum() {
            return BiometricsProto.CM_RESET_LOCKOUT;
        }

        @Override
        public void onError(int errorCode, int vendorCode) {
            mCallback.onClientFinished(this, false /* success */);
        }
    }
}
