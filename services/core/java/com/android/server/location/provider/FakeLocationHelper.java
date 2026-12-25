/*
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.location.provider;

import android.annotation.Nullable;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationResult;
import android.location.util.identity.CallerIdentity;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Lightweight privacy location replacement helper for user apps.
 * Always leaves emergency/system callers untouched and allocates nothing when disabled.
 */
final class FakeLocationHelper {

    private static volatile boolean sInitialized = false;
    private static volatile boolean sEnabled = false;
    private static volatile double sLatitude = 0.0;
    private static volatile double sLongitude = 0.0;
    private static volatile Set<String> sTargetPackages = Collections.emptySet();

    private FakeLocationHelper() {}

    private static void ensureInitialized(Context context) {
        if (sInitialized) return;
        synchronized (FakeLocationHelper.class) {
            if (sInitialized) return;
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            final Context ctx = appCtx;
            refresh(ctx);
            try {
                ContentResolver cr = ctx.getContentResolver();
                ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        refresh(ctx);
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
            } catch (Throwable ignored) {
                // Safe fallback in restricted/test contexts.
            }
            sInitialized = true;
        }
    }

    private static void refresh(Context context) {
        ContentResolver cr = context.getContentResolver();
        boolean enabled = false;
        double lat = 0.0;
        double lng = 0.0;
        Set<String> pkgs = Collections.emptySet();
        try {
            enabled = Settings.Secure.getIntForUser(
                    cr, Settings.Secure.FAKE_LOCATION_ENABLED, 0, UserHandle.USER_CURRENT) != 0;
            String latStr = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.FAKE_LOCATION_LAT, UserHandle.USER_CURRENT);
            String lngStr = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.FAKE_LOCATION_LNG, UserHandle.USER_CURRENT);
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
                    cr, Settings.Secure.FAKE_LOCATION_APPS, UserHandle.USER_CURRENT);
            if (apps != null && !apps.trim().isEmpty()) {
                Set<String> set = new HashSet<>();
                for (String pkg : apps.split(",")) {
                    String trimmed = pkg.trim();
                    if (!trimmed.isEmpty()) {
                        set.add(trimmed);
                    }
                }
                pkgs = set;
            }
        } catch (Throwable ignored) {
            enabled = false;
        }
        sLatitude = lat;
        sLongitude = lng;
        sTargetPackages = pkgs;
        sEnabled = enabled;
    }

    private static boolean shouldReplace(CallerIdentity identity) {
        if (!sEnabled || identity == null) return false;
        if (!Process.isApplicationUid(identity.getUid())) return false;
        Set<String> targets = sTargetPackages;
        if (targets.isEmpty()) return false;
        String pkg = identity.getPackageName();
        return pkg != null && targets.contains(pkg);
    }

    static Location maybeReplace(Context context, CallerIdentity identity, Location original) {
        ensureInitialized(context);
        if (!shouldReplace(identity)) return original;
        Location fake = new Location(original);
        fake.setLatitude(sLatitude);
        fake.setLongitude(sLongitude);
        fake.setAccuracy(15.0f);
        fake.removeAltitude();
        fake.removeSpeed();
        fake.removeBearing();
        return fake;
    }

    @Nullable
    static LocationResult maybeReplaceResult(
            Context context, CallerIdentity identity, LocationResult original) {
        ensureInitialized(context);
        if (!shouldReplace(identity) || original == null) return original;
        Location last = original.getLastLocation();
        if (last == null) return original;
        return LocationResult.wrap(maybeReplace(context, identity, last));
    }
}
