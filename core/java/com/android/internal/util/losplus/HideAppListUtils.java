/*
 * SPDX-FileCopyrightText: 2022-2026 Nameless-AOSP / Lunaris-AOSP / LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.util.losplus;

import android.content.ContentResolver;
import android.content.Context;
import android.os.SystemProperties;
import android.provider.Settings;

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

    public static boolean isBootCompleted() {
        return SystemProperties.getBoolean("sys.boot_completed", false);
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

    public static Set<String> getApps(Context context) {
        if (context == null) {
            return new HashSet<>();
        }
        return getApps(context.getContentResolver());
    }

    public static Set<String> getApps(ContentResolver cr) {
        if (cr == null) {
            return new HashSet<>();
        }
        final String apps;
        try {
            apps = Settings.Secure.getString(cr, Settings.Secure.HIDE_APPLIST);
        } catch (IllegalStateException e) {
            return new HashSet<>();
        }
        if (apps != null && !apps.isEmpty() && !apps.equals(",")) {
            Set<String> result = new HashSet<>();
            for (String pkg : apps.split(",")) {
                if (!pkg.isEmpty()) {
                    result.add(pkg);
                }
            }
            return result;
        }
        return new HashSet<>();
    }

    private static void putAppsForUser(
            Context context, String packageName, int userId, Action action) {
        if (context == null || userId < 0) {
            return;
        }
        final Set<String> apps = getApps(context);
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
