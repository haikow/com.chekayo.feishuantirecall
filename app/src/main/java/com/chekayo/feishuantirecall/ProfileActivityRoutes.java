package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/** Discovers user-profile pages declared by the current host. */
final class ProfileActivityRoutes {
    private static final String PROFILE_ACTION = "com.ss.android.lark.action.userprofileactivityv4";
    private static final String LEGACY_PREFIX = "com.ss.android.lark.profile.func.v3.userprofile.UserProfileActivity";

    static int version(String name) {
        if (name == null || !name.contains(".profile.")) return -1;
        String leaf = name.substring(name.lastIndexOf('.') + 1);
        if ("UserProfileActivity".equals(leaf)) return 0;
        String prefix = "UserProfileActivityV";
        if (!leaf.startsWith(prefix)) return -1;
        try {
            String suffix = leaf.substring(prefix.length());
            return suffix.matches("[1-9][0-9]{0,2}") ? Integer.parseInt(suffix) : -1;
        } catch (NumberFormatException ignored) { return -1; }
    }

    static boolean isProfilePage(Activity activity, String pkg) {
        return activity != null && pkg.equals(activity.getPackageName())
                && version(activity.getClass().getName()) >= 0;
    }

    static boolean open(Context ctx, String pkg, String uid) {
        if (!pkg.equals(ctx.getPackageName()) || !ProfileBulk.isValidNumericUid(uid)) return false;
        PackageManager manager = ctx.getPackageManager();
        LinkedHashSet<String> names = new LinkedHashSet<>();
        String actionTarget = "";
        try {
            ResolveInfo resolved = manager.resolveActivity(new Intent(PROFILE_ACTION).setPackage(pkg), 0);
            if (resolved != null && isUserRoute(resolved.activityInfo, pkg)) {
                actionTarget = resolved.activityInfo.name;
                names.add(actionTarget);
            }
            PackageInfo info = manager.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
            List<ActivityInfo> candidates = new ArrayList<>();
            if (info.activities != null) {
                for (ActivityInfo activity : info.activities) {
                    if (isUserRoute(activity, pkg)) candidates.add(activity);
                }
            }
            Collections.sort(candidates, new Comparator<ActivityInfo>() {
                @Override public int compare(ActivityInfo a, ActivityInfo b) {
                    int cmp = Integer.compare(version(targetName(b)), version(targetName(a)));
                    return cmp != 0 ? cmp : a.name.compareTo(b.name);
                }
            });
            for (ActivityInfo candidate : candidates) names.add(candidate.name);
        } catch (Exception ignored) { }
        names.add(LEGACY_PREFIX + "V4");
        names.add(LEGACY_PREFIX + "V3");

        for (String name : names) {
            Intent intent = name.equals(actionTarget) || version(name) == 4 ? new Intent(PROFILE_ACTION) : new Intent();
            intent.setClassName(pkg, name);
            intent.putExtra("param_key_user_id", uid);
            intent.putExtra("user_id", uid);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                ctx.startActivity(intent);
                return true;
            } catch (RuntimeException ignored) { }
        }
        return false;
    }

    private static boolean isUserRoute(ActivityInfo activity, String pkg) {
        return activity != null && activity.enabled && pkg.equals(activity.packageName)
                && version(targetName(activity)) >= 0;
    }

    private static String targetName(ActivityInfo activity) {
        return activity.targetActivity == null ? activity.name : activity.targetActivity;
    }
}
