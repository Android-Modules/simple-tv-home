package com.liuguang.cast.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;

import com.liuguang.cast.airplay.AirPlayReceiverService;

public final class CastVerification {
    private static final String AIRPLAY = "airplay_code", OTHER = "other_confirmation";

    private CastVerification() {}

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("cast_verification", Context.MODE_PRIVATE);
    }

    public static boolean airPlayCodeRequired(Context context) {
        return settings(context).getBoolean(AIRPLAY, false);
    }

    public static boolean otherConfirmationRequired(Context context) {
        return settings(context).getBoolean(OTHER, false);
    }

    static void show(Activity activity) {
        SharedPreferences prefs = settings(activity);
        String[] labels = {"苹果设备免输四位码", "其他设备免密投屏"};
        boolean[] checked = {!airPlayCodeRequired(activity), !otherConfirmationRequired(activity)};
        new AlertDialog.Builder(activity)
                .setTitle("投屏验证")
                .setMultiChoiceItems(labels, checked, (dialog, index, enabled) -> {
                    checked[index] = enabled;
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (dialog, which) -> {
                    boolean appleChanged = checked[0] == airPlayCodeRequired(activity);
                    prefs.edit().putBoolean(AIRPLAY, !checked[0]).putBoolean(OTHER, !checked[1]).apply();
                    if (appleChanged) AirPlayReceiverService.refreshVerification(activity);
                })
                .show();
    }
}
