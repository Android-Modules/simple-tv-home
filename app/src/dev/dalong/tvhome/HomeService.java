package dev.dalong.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

public final class HomeService extends AccessibilityService {
    static final String SHOW_HOME = "dev.dalong.tvhome.SHOW_HOME";
    private static final String STOCK_PACKAGE = TvCapabilities.STOCK_HOME;
    private static final String STOCK_MAIN = STOCK_PACKAGE + ".MainActivityUserMode";
    private static final String FALLBACK_PACKAGE = TvCapabilities.XIAOMI_SETTINGS;
    private static final String FALLBACK_MAIN = FALLBACK_PACKAGE + ".entry.FallbackHome";
    private static final String TAG = "SimpleTvHome";
    private static final String SERVICE_STATE = "home-service";
    private static final String VISIBLE_INSTALL = "visible_install";
    private static HomeService connected;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastShow;
    private boolean screenReceiverRegistered;
    private boolean wentToSleep;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                wentToSleep = true;
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction()) && wentToSleep) {
                wentToSleep = false;
                handler.postDelayed(() -> showHome("wake"), 450);
            }
        }
    };

    static boolean supportsRecentTasks() {
        return connected != null;
    }

    static boolean openRecentTasks() {
        return connected != null && connected.showSystemRecents();
    }

    static void recordHomeVisibility(Context context, boolean visible) {
        if (!TvCapabilities.needsXiaomiHomeRecovery()) return;
        SharedPreferences.Editor state = context.getSharedPreferences(SERVICE_STATE, MODE_PRIVATE).edit();
        if (visible && DefaultHome.isSelected(context)) state.putLong(VISIBLE_INSTALL, installedAt(context)).apply();
        else state.remove(VISIBLE_INSTALL).apply();
    }

    @Override
    protected void onServiceConnected() {
        if (!TvCapabilities.needsXiaomiHomeRecovery()) return;
        connected = this;
        if (!screenReceiverRegistered) {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, filter);
            }
            screenReceiverRegistered = true;
        }
        SharedPreferences bootState = getSharedPreferences(SERVICE_STATE, MODE_PRIVATE);
        int bootCount = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        if (bootCount >= 0 && bootCount != bootState.getInt("boot_count", -1)) {
            bootState.edit().putInt("boot_count", bootCount).apply();
            handler.postDelayed(() -> showHome("boot"), 1200);
        } else {
            restoreAfterUpdate(bootState);
        }
        Log.i(TAG, "Home service connected");
    }

    private static long installedAt(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException ignored) {
            return 0;
        }
    }

    private void restoreAfterUpdate(SharedPreferences state) {
        long previous = state.getLong(VISIBLE_INSTALL, 0);
        if (previous == 0) return;
        long current = installedAt(this);
        if (previous == current && MainActivity.isInForeground()) return;
        state.edit().remove(VISIBLE_INSTALL).apply();
        // The updater can kill the visible launcher before its pause callback.
        if (current > previous) showHome("launcher update");
    }

    private boolean showSystemRecents() {
        if (MainActivity.isSystemPanelInFront()) {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
        return performGlobalAction(GLOBAL_ACTION_RECENTS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (connected != this || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || SystemClock.uptimeMillis() - lastShow <= 350) return;
        CharSequence packageName = event.getPackageName();
        CharSequence className = event.getClassName();
        if (TextUtils.equals(STOCK_PACKAGE, packageName) && TextUtils.equals(STOCK_MAIN, className)) {
            showHome("stock window");
        } else if (TextUtils.equals(FALLBACK_PACKAGE, packageName) && TextUtils.equals(FALLBACK_MAIN, className)) {
            showHome("fallback window");
        }
    }

    private void showHome(String cause) {
        if (!DefaultHome.isSelected(this)) return;
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isInteractive()) {
            return;
        }
        lastShow = SystemClock.uptimeMillis();
        try {
            startActivity(MainActivity.homeIntent(this));
            Log.i(TAG, "Show home from " + cause);
        } catch (ActivityNotFoundException | SecurityException error) {
            Log.w(TAG, "Could not show home", error);
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        if (connected == this) {
            connected = null;
        }
        handler.removeCallbacksAndMessages(null);
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver);
        }
        super.onDestroy();
    }
}
