/*
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.location.provider;

import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.SynchronousUserSwitchObserver;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationResult;
import android.location.util.identity.CallerIdentity;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.SparseArray;

import com.android.server.LocalServices;
import com.android.server.pm.UserManagerInternal;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Lightweight privacy location replacement helper for user apps.
 * Always leaves emergency/system callers untouched and allocates nothing when disabled.
 */
final class FakeLocationHelper {

    private static final class UserFakeConfig {
        final boolean enabled;
        final double latitude;
        final double longitude;
        final Set<String> targetPackages;

        UserFakeConfig(boolean enabled, double latitude, double longitude,
                Set<String> targetPackages) {
            this.enabled = enabled;
            this.latitude = latitude;
            this.longitude = longitude;
            this.targetPackages = targetPackages;
        }
    }

    private static final UserFakeConfig DISABLED =
            new UserFakeConfig(false, 0.0, 0.0, Collections.emptySet());

    private static volatile boolean sContentObserverRegistered = false;
    private static volatile boolean sUserSwitchObserverRegistered = false;
    private static volatile SparseArray<UserFakeConfig> sUserConfigs = new SparseArray<>();
    private static volatile int sCurrentUserId = UserHandle.USER_SYSTEM;
    private static volatile boolean sAnyEnabled = false;

    private FakeLocationHelper() {}

    /**
     * Initializes observers outside location provider locks.
     */
    static void init(Context context) {
        if (context == null) return;
        if (sContentObserverRegistered && sUserSwitchObserverRegistered) return;
        synchronized (FakeLocationHelper.class) {
            if (sContentObserverRegistered && sUserSwitchObserverRegistered) return;
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            final Context ctx = appCtx;
            if (!sContentObserverRegistered) {
                try {
                    ContentResolver cr = ctx.getContentResolver();
                    ContentObserver observer =
                            new ContentObserver(new Handler(Looper.getMainLooper())) {
                                @Override
                                public void onChange(boolean selfChange, Collection<Uri> uris,
                                        int flags, UserHandle user) {
                                    int changedUserId = user != null
                                            ? user.getIdentifier() : UserHandle.USER_ALL;
                                    if (changedUserId >= 0) {
                                        refreshUser(ctx, changedUserId);
                                    } else {
                                        refreshCurrentAndCachedUsers(ctx);
                                    }
                                }
                            };
                    for (String key : new String[]{
                            Settings.Secure.FAKE_LOCATION_ENABLED,
                            Settings.Secure.FAKE_LOCATION_LAT,
                            Settings.Secure.FAKE_LOCATION_LNG,
                            Settings.Secure.FAKE_LOCATION_APPS,
                    }) {
                        cr.registerContentObserver(
                                Settings.Secure.getUriFor(key),
                                false,
                                observer,
                                UserHandle.USER_ALL);
                    }
                    sContentObserverRegistered = true;
                } catch (Throwable ignored) {
                    // Safe fallback in restricted/test contexts; allow retry after early boot.
                }
            }
            if (!sUserSwitchObserverRegistered) {
                try {
                    ActivityManager.getService().registerUserSwitchObserver(
                            new SynchronousUserSwitchObserver() {
                                @Override
                                public void onUserSwitching(int newUserId) {}

                                @Override
                                public void onUserSwitchComplete(int newUserId) {
                                    sCurrentUserId = newUserId;
                                    refreshUser(ctx, newUserId);
                                }
                            },
                            "FakeLocationHelper");
                    sUserSwitchObserverRegistered = true;
                } catch (Throwable ignored) {
                    // Allow retry once ActivityManagerService is ready.
                }
            }
            refreshCurrentAndCachedUsers(ctx);
        }
    }

    private static void refreshCurrentAndCachedUsers(Context context) {
        try {
            sCurrentUserId = ActivityManager.getCurrentUser();
        } catch (Throwable ignored) {
            // Keep last known current user id.
        }
        Set<Integer> users = new HashSet<>();
        users.add(sCurrentUserId);
        SparseArray<UserFakeConfig> snapshot = sUserConfigs;
        for (int i = 0; i < snapshot.size(); i++) {
            users.add(snapshot.keyAt(i));
        }
        try {
            UserManagerInternal um = LocalServices.getService(UserManagerInternal.class);
            if (um != null) {
                for (int userId : um.getUserIds()) {
                    users.add(userId);
                }
            }
        } catch (Throwable ignored) {
            // Fall back to current and already-cached users.
        }
        SparseArray<UserFakeConfig> updated = new SparseArray<>(users.size());
        boolean anyEnabled = false;
        for (int userId : users) {
            UserFakeConfig cfg = readUserConfig(context, userId);
            updated.put(userId, cfg);
            if (cfg.enabled && !cfg.targetPackages.isEmpty()) {
                anyEnabled = true;
            }
        }
        synchronized (FakeLocationHelper.class) {
            sUserConfigs = updated;
            sAnyEnabled = anyEnabled;
        }
    }

    private static void refreshUser(Context context, int userId) {
        UserFakeConfig cfg = readUserConfig(context, userId);
        synchronized (FakeLocationHelper.class) {
            SparseArray<UserFakeConfig> prev = sUserConfigs;
            SparseArray<UserFakeConfig> updated = prev.clone();
            updated.put(userId, cfg);
            boolean anyEnabled = false;
            for (int i = 0; i < updated.size(); i++) {
                UserFakeConfig entry = updated.valueAt(i);
                if (entry.enabled && !entry.targetPackages.isEmpty()) {
                    anyEnabled = true;
                    break;
                }
            }
            sUserConfigs = updated;
            sAnyEnabled = anyEnabled;
        }
    }

    private static UserFakeConfig readUserConfig(Context context, int userId) {
        ContentResolver cr = context.getContentResolver();
        boolean enabled = false;
        double lat = 0.0;
        double lng = 0.0;
        Set<String> pkgs = Collections.emptySet();
        try {
            enabled = Settings.Secure.getIntForUser(
                    cr, Settings.Secure.FAKE_LOCATION_ENABLED, 0, userId) != 0;
            String latStr = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.FAKE_LOCATION_LAT, userId);
            String lngStr = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.FAKE_LOCATION_LNG, userId);
            if (latStr != null && !latStr.isEmpty()) {
                double parsed = Double.parseDouble(latStr.trim());
                if (Double.isFinite(parsed) && parsed >= -90.0 && parsed <= 90.0) {
                    lat = parsed;
                }
            }
            if (lngStr != null && !lngStr.isEmpty()) {
                double parsed = Double.parseDouble(lngStr.trim());
                if (Double.isFinite(parsed) && parsed >= -180.0 && parsed <= 180.0) {
                    lng = parsed;
                }
            }
            String apps = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.FAKE_LOCATION_APPS, userId);
            if (apps != null && !apps.trim().isEmpty()) {
                Set<String> set = new HashSet<>();
                for (String pkg : apps.split(",")) {
                    String trimmed = pkg.trim();
                    if (!trimmed.isEmpty()) {
                        set.add(trimmed);
                    }
                }
                pkgs = Collections.unmodifiableSet(set);
            }
        } catch (Throwable ignored) {
            return DISABLED;
        }
        if (!enabled || pkgs.isEmpty()) {
            return DISABLED;
        }
        return new UserFakeConfig(true, lat, lng, pkgs);
    }

    @Nullable
    private static UserFakeConfig getMatchingConfig(CallerIdentity identity) {
        if (!sAnyEnabled || identity == null) return null;
        if (!Process.isApplicationUid(identity.getUid())) return null;
        String pkg = identity.getPackageName();
        if (pkg == null) return null;
        UserFakeConfig cfg = sUserConfigs.get(identity.getUserId());
        if (cfg == null || !cfg.enabled || cfg.targetPackages.isEmpty()) return null;
        return cfg.targetPackages.contains(pkg) ? cfg : null;
    }

    private static Location replaceWithConfig(Location original, UserFakeConfig cfg) {
        Location fake = new Location(original);
        fake.setLatitude(cfg.latitude);
        fake.setLongitude(cfg.longitude);
        fake.setAccuracy(15.0f);
        fake.removeAltitude();
        fake.removeVerticalAccuracy();
        fake.removeMslAltitude();
        fake.removeMslAltitudeAccuracy();
        fake.removeSpeed();
        fake.removeSpeedAccuracy();
        fake.removeBearing();
        fake.removeBearingAccuracy();
        fake.setExtras(null);
        return fake;
    }

    static Location maybeReplace(Context context, CallerIdentity identity, Location original) {
        if (!sContentObserverRegistered || !sUserSwitchObserverRegistered) {
            init(context);
        }
        UserFakeConfig cfg = getMatchingConfig(identity);
        if (cfg == null) return original;
        return replaceWithConfig(original, cfg);
    }

    @Nullable
    static LocationResult maybeReplaceResult(
            Context context, CallerIdentity identity, LocationResult original) {
        if (original == null) return null;
        UserFakeConfig cfg = getMatchingConfig(identity);
        if (cfg == null) return original;
        return original.map(location -> replaceWithConfig(location, cfg));
    }
}
