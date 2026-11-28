package dev.dalong.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.role.RoleManager;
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
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

import com.liuguang.cast.tv.RemoteMenuKey;

public final class HomeService extends AccessibilityService {
    static final String SHOW_HOME = "dev.dalong.tvhome.SHOW_HOME";
    static final String STOCK_PACKAGE = "com.mitv.tvhome";
    static final String STOCK_MAIN = STOCK_PACKAGE + ".MainActivityUserMode";
    private static final String FALLBACK_PACKAGE = "com.xiaomi.mitv.settings";
    private static final String FALLBACK_MAIN = FALLBACK_PACKAGE + ".entry.FallbackHome";
    private static final String TAG = "SimpleTvHome";
    private static final String SERVICE_STATE = "home-service";
    private static final String VISIBLE_INSTALL = "visible_install";
    private static final long HOME_HOLD = Math.max(500, ViewConfiguration.getLongPressTimeout());

    private static HomeService connected;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable openRecents = this::showRecents;
    private long homeDownTime = -1;
    private boolean heldHome;
    private boolean systemHomeAfterRecents;
    private long lastShow;
    private boolean screenReceiverRegistered;
    private boolean wentToSleep;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                systemHomeAfterRecents = false;
                cancelHomePress();
                wentToSleep = true;
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction()) && wentToSleep) {
                wentToSleep = false;
                handler.postDelayed(() -> showHome("wake"), 450);
            }
        }
    };

    static boolean isConnected() {
        return connected != null;
    }

    static boolean openRecentTasks() {
        return connected != null && connected.showSystemRecents();
    }

    static void recordHomeVisibility(Context context, boolean visible) {
        if (!usesSystemHome()) return;
        SharedPreferences.Editor state = context.getSharedPreferences(SERVICE_STATE, MODE_PRIVATE).edit();
        if (visible) state.putLong(VISIBLE_INSTALL, installedAt(context)).apply();
        else state.remove(VISIBLE_INSTALL).apply();
    }

    @Override
    protected void onServiceConnected() {
        configureKeyFiltering();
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
        } else if (usesSystemHome()) {
            restoreAfterUpdate(bootState);
        }
        Log.i(TAG, "Home service connected");
    }

    private void configureKeyFiltering() {
        // This Mi TV firmware repeats D-pad presses if an accessibility service filters keys.
        // Its system Home handler works with the launcher-window callback below.
        if (usesSystemHome()) return;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
    }

    private static boolean usesSystemHome() {
        return "xiaomi".equalsIgnoreCase(Build.MANUFACTURER) && "freeguy".equalsIgnoreCase(Build.DEVICE);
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
        if (current > previous && holdsHomeRole()) showHome("launcher update");
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (RemoteMenuKey.matches(event.getKeyCode())) {
            return MainActivity.routeMenuKey(event);
        }
        if (event.getKeyCode() != KeyEvent.KEYCODE_HOME) {
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                cancelHomePress();
                homeDownTime = event.getDownTime();
                handler.postAtTime(openRecents, homeDownTime + HOME_HOLD);
            } else if (homeDownTime == event.getDownTime() && event.isLongPress()) {
                showRecents();
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP && homeDownTime == event.getDownTime()) {
            if (!event.isCanceled() && !heldHome) {
                if (event.getEventTime() - homeDownTime >= HOME_HOLD) {
                    showRecents();
                } else {
                    onHomeTap();
                }
            }
            cancelHomePress();
        }
        return true;
    }

    private void cancelHomePress() {
        handler.removeCallbacks(openRecents);
        homeDownTime = -1;
        heldHome = false;
    }

    private void closeSystemPanel() {
        if (MainActivity.isSystemPanelInFront()) {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
    }

    private void onHomeTap() {
        if (systemHomeAfterRecents) {
            systemHomeAfterRecents = false;
            long requestedAt = SystemClock.uptimeMillis();
            // On Mi TV, the system Home action dismisses the recent tasks overlay.
            if (performGlobalAction(GLOBAL_ACTION_HOME)) {
                handler.postDelayed(() -> {
                    if (lastShow < requestedAt) {
                        showHome("home after recents");
                    }
                }, 350);
                return;
            }
        }
        closeSystemPanel();
        showHome("key");
    }

    private void showRecents() {
        if (homeDownTime < 0 || heldHome) {
            return;
        }
        heldHome = true;
        if (!showSystemRecents()) {
            Toast.makeText(this, "此系统暂无法打开最近任务", Toast.LENGTH_SHORT).show();
            Log.w(TAG, "System recents action unavailable");
        } else {
            Log.i(TAG, "Show recent tasks from long Home press");
        }
    }

    private boolean showSystemRecents() {
        closeSystemPanel();
        systemHomeAfterRecents = performGlobalAction(GLOBAL_ACTION_RECENTS);
        return systemHomeAfterRecents;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || SystemClock.uptimeMillis() - lastShow <= 350) return;
        CharSequence packageName = event.getPackageName();
        CharSequence className = event.getClassName();
        if (TextUtils.equals(STOCK_PACKAGE, packageName) && TextUtils.equals(STOCK_MAIN, className)) {
            showHome("stock window");
        } else if (TextUtils.equals(FALLBACK_PACKAGE, packageName) && TextUtils.equals(FALLBACK_MAIN, className)
                && holdsHomeRole()) {
            showHome("fallback window");
        }
    }

    private boolean holdsHomeRole() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        RoleManager roles = getSystemService(RoleManager.class);
        return roles != null && roles.isRoleHeld(RoleManager.ROLE_HOME);
    }

    private void showHome(String cause) {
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
    public void onInterrupt() {
        cancelHomePress();
    }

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
