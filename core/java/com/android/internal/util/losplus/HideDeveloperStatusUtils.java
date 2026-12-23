/*
 * SPDX-FileCopyrightText: 2023 someone5678
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.util.losplus;

import android.content.ContentResolver;
import android.content.Context;
import android.os.SystemProperties;
import android.provider.Settings;

import java.util.Arrays;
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

    private static boolean isBootCompleted() {
        return SystemProperties.getBoolean("sys.boot_completed", false);
    }

    public static boolean shouldHideDevStatus(
            ContentResolver cr, String packageName, String name) {
        if (cr == null || packageName == null || name == null) {
            return false;
        }
        // Check target key first to avoid recursion when reading HIDE_DEVELOPER_STATUS
        // and keep overhead zero for all unrelated settings lookups.
        if (!SETTINGS_TO_HIDE.contains(name) || !isBootCompleted()) {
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
            apps = Settings.Secure.getString(cr, Settings.Secure.HIDE_DEVELOPER_STATUS);
        } catch (RuntimeException e) {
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
