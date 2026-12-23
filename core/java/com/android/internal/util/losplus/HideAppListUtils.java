/*
 * SPDX-FileCopyrightText: 2022-2026 Nameless-AOSP / Lunaris-AOSP / LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.util.losplus;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.SparseArray;
import android.util.SparseIntArray;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Helper for user-controlled per-app package visibility isolation.
 *
 * Packages listed in {@link Settings.Secure#HIDE_APPLIST} are filtered out when
 * queried by other non-system third-party apps via PackageManager. System apps,
 * root/shell, the default launcher, and the app itself retain normal visibility.
 */
public class HideAppListUtils {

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
    private static int sGlobalGeneration;
    private static volatile boolean sObserverRegistered;
    private static boolean sObserverRegistering;
    private static ContentObserver sObserver;

    public static boolean isBootCompleted() {
        if (sBootCompleted) {
            return true;
        }
        if (SystemProperties.getBoolean("sys.boot_completed", false)) {
            sBootCompleted = true;
            return true;
        }
        return false;
    }

    public static boolean shouldHideAppList(Context context, String packageName) {
        if (context == null) {
            return false;
        }
        return shouldHideAppList(context.getContentResolver(), packageName);
    }

    public static boolean shouldHideAppList(ContentResolver cr, String packageName) {
        if (cr == null || packageName == null || !isBootCompleted()) {
            return false;
        }
        Set<String> apps = getApps(cr);
        return !apps.isEmpty() && apps.contains(packageName);
    }

    public static boolean shouldHideAppListForUser(
            ContentResolver cr, String packageName, int userId) {
        if (cr == null || packageName == null || userId < 0 || !isBootCompleted()) {
            return false;
        }
        final Set<String> parsed = getCachedAppsForUser(cr, userId);
        return !parsed.isEmpty() && parsed.contains(packageName);
    }

    private static Set<String> getCachedAppsForUser(ContentResolver cr, int userId) {
        final int gen;
        final int globalGen;
        if (sObserverRegistered) {
            synchronized (sCacheLock) {
                final Set<String> cached = sCachedAppsByUser.get(userId);
                if (cached != null) {
                    return cached;
                }
                gen = sGenerationByUser.get(userId);
                globalGen = sGlobalGeneration;
            }
        } else {
            ensureObserver(cr);
            synchronized (sCacheLock) {
                gen = sGenerationByUser.get(userId);
                globalGen = sGlobalGeneration;
            }
        }
        final String apps;
        try {
            apps = Settings.Secure.getStringForUser(cr, Settings.Secure.HIDE_APPLIST, userId);
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
        return parseAppsCached(userId, apps, gen, globalGen);
    }

    private static void ensureObserver(ContentResolver cr) {
        final ContentObserver observer;
        synchronized (sCacheLock) {
            if (sObserverRegistered || sObserverRegistering) {
                return;
            }
            sObserverRegistering = true;
            if (sObserver == null) {
                final Looper looper = Looper.getMainLooper();
                final Handler handler = looper != null ? new Handler(looper) : null;
                sObserver = new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange, android.net.Uri uri, int userId) {
                        synchronized (sCacheLock) {
                            if (userId == UserHandle.USER_ALL || userId < 0) {
                                sCachedAppsByUser.clear();
                                sLastRawAppsByUser.clear();
                                sGlobalGeneration++;
                            } else {
                                sCachedAppsByUser.remove(userId);
                                sLastRawAppsByUser.remove(userId);
                                sGenerationByUser.put(userId, sGenerationByUser.get(userId) + 1);
                            }
                        }
                    }
                };
            }
            observer = sObserver;
        }
        boolean ok = false;
        final long token = Binder.clearCallingIdentity();
        try {
            cr.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.HIDE_APPLIST),
                    false, observer, UserHandle.USER_ALL);
            ok = true;
        } catch (RuntimeException ignored) {
            // Safe fallback in restricted/test contexts; allow retry.
        } finally {
            Binder.restoreCallingIdentity(token);
            synchronized (sCacheLock) {
                sObserverRegistering = false;
                if (ok) {
                    sObserverRegistered = true;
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
        final int gen;
        final int globalGen;
        synchronized (sCacheLock) {
            gen = sGenerationByUser.get(UserHandle.myUserId());
            globalGen = sGlobalGeneration;
        }
        final String apps;
        try {
            apps = Settings.Secure.getString(cr, Settings.Secure.HIDE_APPLIST);
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
        return parseAppsCached(UserHandle.myUserId(), apps, gen, globalGen);
    }

    public static Set<String> getAppsForUser(ContentResolver cr, int userId) {
        if (cr == null || userId < 0) {
            return new HashSet<>();
        }
        final int gen;
        final int globalGen;
        synchronized (sCacheLock) {
            gen = sGenerationByUser.get(userId);
            globalGen = sGlobalGeneration;
        }
        final String apps;
        try {
            apps = Settings.Secure.getStringForUser(cr, Settings.Secure.HIDE_APPLIST, userId);
        } catch (RuntimeException e) {
            return new HashSet<>();
        }
        return new HashSet<>(parseAppsCached(userId, apps, gen, globalGen));
    }

    private static Set<String> parseAppsCached(
            int userId, String apps, int expectedGen, int expectedGlobalGen) {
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
            if (sGlobalGeneration == expectedGlobalGen
                    && sGenerationByUser.get(userId) == expectedGen) {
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
                Settings.Secure.HIDE_APPLIST,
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
