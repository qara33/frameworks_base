/*
 * SPDX-FileCopyrightText: 2023 someone5678
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.util.losplus;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.SparseArray;
import android.util.SparseIntArray;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Per-app helper to hide ADB and Developer Options status from selected apps.
 *
 * Returns "0" when a package listed in {@link Settings.Secure#HIDE_DEVELOPER_STATUS}
 * queries ADB_ENABLED, ADB_WIFI_ENABLED, or DEVELOPMENT_SETTINGS_ENABLED.
 */
public class HideDeveloperStatusUtils {
    private static final Set<String> SETTINGS_TO_HIDE =
            new HashSet<>(
                    Arrays.asList(
                            Settings.Global.ADB_ENABLED,
                            Settings.Global.ADB_WIFI_ENABLED,
                            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
                    ));

    private enum Action {
        ADD,
        REMOVE,
        SET
    }

    private static volatile boolean sBootCompleted;
    private static final Object sCacheLock = new Object();
    private static final SparseArray<String> sLastRawAppsByUser = new SparseArray<>();
    private static final SparseArray<Set<String>> sCachedAppsByUser = new SparseArray<>();
    private static final SparseIntArray sGenerationByUser = new SparseIntArray();
    private static volatile int sObservedUserId = UserHandle.USER_NULL;
    private static boolean sObserverRegistering;
    private static ContentObserver sObserver;

    private static boolean isBootCompleted() {
        if (sBootCompleted) {
            return true;
        }
        if (SystemProperties.getBoolean("sys.boot_completed", false)) {
            sBootCompleted = true;
            return true;
        }
        return false;
    }

    public static boolean shouldHideDevStatus(
            ContentResolver cr, String packageName, String name) {
        return shouldHideDevStatus(cr, packageName, name, cr != null ? cr.getUserId() : -1);
    }

    public static boolean shouldHideDevStatus(
            ContentResolver cr, String packageName, String name, int userId) {
        if (cr == null || packageName == null || name == null
                || !Process.isApplicationUid(Process.myUid())) {
            return false;
        }
        // Check target key first to avoid recursion when reading HIDE_DEVELOPER_STATUS
        // and keep overhead zero for all unrelated settings lookups.
        if (!SETTINGS_TO_HIDE.contains(name) || !isBootCompleted()) {
            return false;
        }
        final int resolvedUserId = userId == UserHandle.USER_CURRENT ? cr.getUserId() : userId;
        if (resolvedUserId < 0) {
            return false;
        }
        final Set<String> apps = getCachedAppsForUser(cr, resolvedUserId);
        return !apps.isEmpty() && apps.contains(packageName);
    }

    private static Set<String> getCachedAppsForUser(ContentResolver cr, int userId) {
        final int gen;
        if (sObservedUserId == userId) {
            synchronized (sCacheLock) {
                final Set<String> cached = sCachedAppsByUser.get(userId);
                if (cached != null) {
                    return cached;
                }
                gen = sGenerationByUser.get(userId);
            }
        } else {
            if (userId == cr.getUserId()) {
                ensureObserver(cr, userId);
            }
            synchronized (sCacheLock) {
                gen = sGenerationByUser.get(userId);
            }
        }
        final String apps;
        try {
            apps = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.HIDE_DEVELOPER_STATUS, userId);
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
        return parseAppsCached(userId, apps, gen);
    }

    private static void ensureObserver(ContentResolver cr, int userId) {
        final ContentObserver observer;
        synchronized (sCacheLock) {
            if (sObservedUserId == userId || sObserverRegistering) {
                return;
            }
            sObserverRegistering = true;
            if (sObserver == null) {
                final Looper looper = Looper.getMainLooper();
                final Handler handler = looper != null ? new Handler(looper) : null;
                sObserver = new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange, Uri uri, int changedUserId) {
                        synchronized (sCacheLock) {
                            final int target = changedUserId >= 0 ? changedUserId : sObservedUserId;
                            if (target >= 0) {
                                sCachedAppsByUser.remove(target);
                                sLastRawAppsByUser.remove(target);
                                sGenerationByUser.put(target, sGenerationByUser.get(target) + 1);
                            }
                        }
                    }
                };
            }
            observer = sObserver;
        }
        boolean ok = false;
        try {
            cr.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.HIDE_DEVELOPER_STATUS),
                    false, observer, userId);
            ok = true;
        } catch (RuntimeException ignored) {
            // Safe fallback in restricted/test contexts.
        } finally {
            synchronized (sCacheLock) {
                sObserverRegistering = false;
                if (ok) {
                    sObservedUserId = userId;
                }
            }
        }
    }

    public static Set<String> getApps(Context context) {
        if (context == null) {
            return new HashSet<>();
        }
        return getApps(context.getContentResolver());
    }

    public static Set<String> getApps(ContentResolver cr) {
        if (cr == null) {
            return Collections.emptySet();
        }
        final int userId = cr.getUserId();
        final int gen;
        synchronized (sCacheLock) {
            gen = sGenerationByUser.get(userId);
        }
        final String apps;
        try {
            apps = Settings.Secure.getString(cr, Settings.Secure.HIDE_DEVELOPER_STATUS);
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
        return parseAppsCached(userId, apps, gen);
    }

    public static Set<String> getAppsForUser(ContentResolver cr, int userId) {
        if (cr == null || userId < 0) {
            return new HashSet<>();
        }
        final int gen;
        synchronized (sCacheLock) {
            gen = sGenerationByUser.get(userId);
        }
        final String apps;
        try {
            apps = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.HIDE_DEVELOPER_STATUS, userId);
        } catch (RuntimeException e) {
            return new HashSet<>();
        }
        return new HashSet<>(parseAppsCached(userId, apps, gen));
    }

    private static Set<String> parseAppsCached(int userId, String apps, int expectedGen) {
        final String normalized = (apps == null || apps.equals(",")) ? "" : apps;
        synchronized (sCacheLock) {
            final String lastRaw = sLastRawAppsByUser.get(userId);
            final Set<String> existing = sCachedAppsByUser.get(userId);
            if (existing != null && normalized.equals(lastRaw)) {
                return existing;
            }
        }
        final Set<String> result;
        if (normalized.isEmpty()) {
            result = Collections.emptySet();
        } else {
            final Set<String> set = new HashSet<>();
            for (String pkg : normalized.split(",")) {
                if (!pkg.isEmpty()) {
                    set.add(pkg);
                }
            }
            result = Collections.unmodifiableSet(set);
        }
        synchronized (sCacheLock) {
            if (sGenerationByUser.get(userId) == expectedGen) {
                sLastRawAppsByUser.put(userId, normalized);
                sCachedAppsByUser.put(userId, result);
            }
        }
        return result;
    }

    private static void putAppsForUser(
            Context context, String packageName, int userId, Action action) {
        if (context == null || userId < 0) {
            return;
        }
        final Set<String> apps = getAppsForUser(context.getContentResolver(), userId);
        switch (action) {
            case ADD:
                if (packageName != null && !packageName.isEmpty()) {
                    apps.add(packageName);
                }
                break;
            case REMOVE:
                apps.remove(packageName);
                break;
            case SET:
                break;
        }
        Settings.Secure.putStringForUser(
                context.getContentResolver(),
                Settings.Secure.HIDE_DEVELOPER_STATUS,
                String.join(",", apps),
                userId);
    }

    public void addApp(Context context, String packageName, int userId) {
        if (context == null || packageName == null || userId < 0) {
            return;
        }
        putAppsForUser(context, packageName, userId, Action.ADD);
    }

    public void removeApp(Context context, String packageName, int userId) {
        if (context == null || packageName == null || userId < 0) {
            return;
        }
        putAppsForUser(context, packageName, userId, Action.REMOVE);
    }

    public void setApps(Context context, int userId) {
        if (context == null || userId < 0) {
            return;
        }
        putAppsForUser(context, null, userId, Action.SET);
    }
}
