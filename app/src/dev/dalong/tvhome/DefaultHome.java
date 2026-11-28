package dev.dalong.tvhome;

import android.app.role.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;

final class DefaultHome {
    private DefaultHome() {}

    static boolean isSelected(Context context) {
        RoleManager roles = availableRoles(context);
        if (roles != null) {
            // Some TV firmware still lets resolveActivity pick its recovery screen.
            return roles.isRoleHeld(RoleManager.ROLE_HOME);
        }
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo activity = context.getPackageManager()
                .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return activity != null && activity.activityInfo != null
                && context.getPackageName().equals(activity.activityInfo.packageName);
    }

    static Intent requestIntent(Context context) {
        RoleManager roles = availableRoles(context);
        return roles == null ? null : roles.createRequestRoleIntent(RoleManager.ROLE_HOME);
    }

    private static RoleManager availableRoles(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        RoleManager roles = context.getSystemService(RoleManager.class);
        return roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME) ? roles : null;
    }
}
