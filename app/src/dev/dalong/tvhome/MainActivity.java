package dev.dalong.tvhome;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.liuguang.cast.airplay.AirPlayReceiverService;
import com.liuguang.cast.tv.RemoteMenuKey;
import com.liuguang.cast.tv.TvReceiverPanel;
import com.liuguang.cast.tv.TvReceiverService;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class MainActivity extends Activity {
    private static final int MINE = 0;
    private static final int INPUTS = 1;
    private static final int APPS = 2;
    private static final int CAST = 3;
    private static final String[] PAGE_NAMES = {"我的", "信号源", "应用", "投屏"};
    private static final int APP_COLUMNS = 6;
    private static final int REQUEST_UNINSTALL_APP = 1;
    private static final int REQUEST_DEFAULT_HOME = 2;

    private static final int BACKGROUND = 0xff191a1d;
    private static final int SIDEBAR = 0xff151619;
    private static final int CARD = 0xff27292e;
    private static final int WHITE = 0xfff5f5f6;
    private static final int MUTED = 0xffb0b2ba;
    private static final int ON_LIGHT = 0xff18191c;
    private static final int NAV_SELECTED = 0xff2e3036;
    private static final int APP_FOCUS = 0xff78a9ff;
    private static final int MOVE_ACCENT = 0xff8ac6ff;

    private static final String DEFAULT_HOME_PAGE = "default_home_page";
    private static MainActivity foreground;

    private final NavItem[] navigation = new NavItem[PAGE_NAMES.length];
    private final List<View> pageCards = new ArrayList<>();
    private final List<AppTile> appTiles = new ArrayList<>();
    private List<InstalledApp> appOrder = new ArrayList<>();
    private List<InstalledApp> orderBeforeMove;
    private FrameLayout content;
    private LinearLayout body;
    private ScrollView scroll;
    private TvReceiverPanel castPanel;
    private TextView title;
    private TextView sortMessage;
    private HomeStatus status;
    private TvCapabilities tv;
    private List<TvCapabilities.Source> sources;
    private Dialog menuDialog;
    private AlertDialog desktopSettings;
    private AlertDialog startupPageSettings;
    private boolean systemPanelOpened;
    private int currentPage = -1;
    private int movingApp = -1;
    private boolean sorting;

    static Intent homeIntent(Context context) {
        return new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setPackage(context.getPackageName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        tv = new TvCapabilities(this);
        setContentView(createLayout());
        int defaultPage = defaultHomePage();
        focusPage(savedState == null ? defaultPage : savedState.getInt("page", defaultPage));
        if (getIntent().hasCategory(Intent.CATEGORY_HOME)) {
            removeLegacyLauncherTask();
        }
    }

    private void removeLegacyLauncherTask() {
        ActivityManager manager = getSystemService(ActivityManager.class);
        ComponentName launcher = getComponentName();
        for (ActivityManager.AppTask task : manager.getAppTasks()) {
            try {
                Intent launch = task.getTaskInfo().baseIntent;
                if (launch != null && launcher.equals(launch.getComponent())
                        && !launch.hasCategory(Intent.CATEGORY_HOME)) {
                    task.finishAndRemoveTask();
                }
            } catch (IllegalArgumentException ignored) {
                // The task may have closed while the list was being read.
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (isHomeIntent(intent)) {
            closeMenu();
            closeDesktopSettings();
            status.dismissCityDialog();
            leaveSort(false);
            focusPage(defaultHomePage());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = this;
        HomeService.recordHomeVisibility(this, true);
        status.start();
        refreshInputNavigation();
        refreshDesktopSettings();
        refreshAppPage();
        TvReceiverService.launch(this);
        AirPlayReceiverService.launch(this);
    }

    @Override
    protected void onPause() {
        if (foreground == this) {
            foreground = null;
            HomeService.recordHomeVisibility(this, false);
        }
        systemPanelOpened = false;
        status.stop();
        TvReceiverService.leave(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        closeMenu();
        closeDesktopSettings();
        status.close();
        TvReceiverService.detach(this);
        super.onDestroy();
    }

    static boolean isSystemPanelInFront() {
        MainActivity activity = foreground;
        return activity != null && activity.systemPanelOpened && !activity.hasWindowFocus();
    }

    static boolean isInForeground() {
        return foreground != null;
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            systemPanelOpened = false;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("page", currentPage);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (sorting) {
            if (movingApp >= 0) {
                cancelMove();
            } else {
                leaveSort(false);
            }
            return;
        }
        View focused = getCurrentFocus();
        if (focused != navigation[currentPage]) {
            navigation[currentPage].requestFocus();
        } else if (currentPage != MINE) {
            navigation[MINE].requestFocus();
        } else if (!DefaultHome.isSelected(this)) {
            finish();
        }
    }

    private boolean isHomeIntent(Intent intent) {
        return intent.hasCategory(Intent.CATEGORY_HOME) || HomeService.SHOW_HOME.equals(intent.getAction());
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (RemoteMenuKey.matches(event.getKeyCode())) {
            return handleMenuKey(event);
        }
        if (handleReceiverKey(event)) {
            return true;
        }
        if (sorting) {
            int index = movingApp >= 0 ? movingApp : focusedApp();
            int target = sortTarget(index, event.getKeyCode());
            if (target != -2) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && target >= 0) {
                    if (movingApp >= 0) {
                        moveApp(target);
                    } else {
                        appTiles.get(target).requestFocus();
                    }
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean handleReceiverKey(KeyEvent event) {
        return currentPage == CAST && castPanel != null && castPanel.handleKeyEvent(event);
    }

    private boolean handleMenuKey(KeyEvent event) {
        if (handleReceiverKey(event)) {
            return true;
        }
        if (RemoteMenuKey.isPress(event)) {
            if (isMenuShowing()) {
                closeMenu();
            } else if (currentPage == APPS) {
                if (sorting) {
                    leaveSort(true);
                } else if (!appOrder.isEmpty()) {
                    showAppMenu();
                }
            } else if (!showSystemPanel()) {
                showQuickMenu();
            }
        }
        return true;
    }

    private boolean showSystemPanel() {
        Intent panel = tv.smartPanel();
        if (panel == null) return false;
        try {
            systemPanelOpened = startService(panel) != null;
            return systemPanelOpened;
        } catch (SecurityException | IllegalStateException unavailable) {
            return false;
        }
    }

    private boolean isMenuShowing() {
        return menuDialog != null && menuDialog.isShowing();
    }

    private void closeMenu() {
        if (menuDialog != null) {
            menuDialog.dismiss();
        }
    }

    private void showQuickMenu() {
        LinearLayout panel = menuPanel("快捷菜单");
        List<View> items = new ArrayList<>();
        if (pageVisible(INPUTS)) {
            items.add(addMenuItem(panel, "信号源", IconView.Glyph.INPUT, () -> {
                focusPage(INPUTS);
                focusPageEntry();
            }));
        }
        Intent control = tv.controlPanel();
        if (control != null) {
            items.add(addMenuItem(panel, "控制", IconView.Glyph.SETTINGS, () -> {
                try {
                    sendBroadcast(control);
                } catch (SecurityException error) {
                    Toast.makeText(this, "无法打开电视控制面板", Toast.LENGTH_SHORT).show();
                }
            }));
        } else {
            Intent settings = tv.setting(Settings.ACTION_SETTINGS);
            if (settings != null) {
                items.add(addMenuItem(panel, "系统设置", IconView.Glyph.SETTINGS,
                        () -> open(settings, "无法打开系统设置")));
            }
        }
        Intent smartHome = tv.smartHome();
        if (smartHome != null) {
            items.add(addMenuItem(panel, "米家", IconView.Glyph.SMART_HOME,
                    () -> open(smartHome, "电视上暂时无法打开米家")));
        }
        if (items.isEmpty()) {
            showDesktopSettings();
        } else {
            connectVerticalFocus(items);
            showMenu(panel, items.get(0), null);
        }
    }

    private void showAppMenu() {
        int index = Math.max(0, focusedApp());
        AppTile tile = appTiles.get(index);
        tile.requestFocus();
        InstalledApp app = appOrder.get(index);
        LinearLayout panel = menuPanel(app.label);
        View sort = addMenuItem(panel, "排序", IconView.Glyph.SORT, this::startSort);
        View uninstall = addMenuItem(panel, "卸载", IconView.Glyph.UNINSTALL, () -> uninstallApp(app));
        sort.setNextFocusDownId(uninstall.getId());
        uninstall.setNextFocusUpId(sort.getId());
        showMenu(panel, sort, tile.artwork);
    }

    private LinearLayout menuPanel(String title) {
        LinearLayout panel = vertical();
        panel.setPadding(dp(15), dp(15), dp(15), dp(15));
        panel.setBackground(shape(0xff202226, 16, false));
        TextView heading = label(title, 17, MUTED, true);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        heading.setPadding(dp(5), 0, 0, dp(10));
        panel.addView(heading);
        return panel;
    }

    private void showMenu(LinearLayout panel, View firstItem, View anchor) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(panel);
        dialog.setOnKeyListener((window, code, event) -> RemoteMenuKey.matches(code) && handleMenuKey(event));
        dialog.setOnDismissListener(window -> {
            if (menuDialog == dialog) {
                menuDialog = null;
            }
        });
        menuDialog = dialog;
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        WindowManager.LayoutParams position = window.getAttributes();
        position.width = dp(230);
        position.height = WindowManager.LayoutParams.WRAP_CONTENT;
        position.gravity = Gravity.TOP | Gravity.RIGHT;
        position.x = dp(29);
        position.y = dp(78);
        position.dimAmount = 0.35f;
        if (anchor != null) {
            positionAppMenu(panel, anchor, position);
        }
        window.setAttributes(position);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        dialog.show();
        firstItem.requestFocus();
    }

    private void positionAppMenu(LinearLayout panel, View anchor, WindowManager.LayoutParams position) {
        Rect icon = new Rect();
        if (!anchor.getGlobalVisibleRect(icon)) {
            return;
        }
        View decor = getWindow().getDecorView();
        int margin = dp(12);
        int gap = dp(8);
        position.width = Math.min(position.width, decor.getWidth() - 2 * margin);
        panel.measure(View.MeasureSpec.makeMeasureSpec(position.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int maxX = decor.getWidth() - margin - position.width;
        int maxY = decor.getHeight() - margin - panel.getMeasuredHeight();
        int x = icon.right + gap;
        int y = icon.top;
        if (x > maxX) {
            int above = icon.top - gap - panel.getMeasuredHeight();
            if (above >= margin) {
                x = icon.right - position.width;
                y = above;
            } else {
                x = icon.left - gap - position.width;
            }
        }
        position.gravity = Gravity.TOP | Gravity.LEFT;
        position.x = Math.max(margin, Math.min(x, maxX));
        position.y = Math.max(margin, Math.min(y, maxY));
    }

    private View addMenuItem(LinearLayout panel, String name, IconView.Glyph glyph, Runnable action) {
        FrameLayout item = cardFrame(name, () -> {
            closeMenu();
            action.run();
        });
        LinearLayout content = horizontal();
        content.setGravity(Gravity.CENTER_VERTICAL);
        content.setPadding(dp(14), 0, dp(12), 0);
        content.addView(new IconView(this, glyph, WHITE), new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout.LayoutParams description = new LinearLayout.LayoutParams(-2, -2);
        description.leftMargin = dp(10);
        content.addView(label(name, 19, WHITE, true), description);
        item.addView(content, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(-1, dp(46));
        itemParams.topMargin = dp(5);
        panel.addView(item, itemParams);
        return item;
    }

    private View createLayout() {
        LinearLayout root = horizontal();
        root.setBackgroundColor(BACKGROUND);

        LinearLayout sidebar = vertical();
        sidebar.setPadding(dp(22), dp(27), dp(0), 0);
        sidebar.setBackgroundColor(SIDEBAR);
        root.addView(sidebar, new LinearLayout.LayoutParams(dp(113), -1));

        IconView.Glyph[] glyphs = {IconView.Glyph.PERSON, IconView.Glyph.INPUT, IconView.Glyph.APPS,
                IconView.Glyph.TV};
        for (int index = 0; index < PAGE_NAMES.length; index++) {
            final int page = index;
            NavItem item = new NavItem(PAGE_NAMES[index], glyphs[index]);
            item.setOnFocusChangeListener((view, focused) -> {
                if (focused) {
                    selectPage(page);
                }
                refreshNavigation();
            });
            item.setOnClickListener(view -> {
                selectPage(page);
                focusPageEntry();
            });
            if (page == CAST) {
                item.setOnKeyListener((view, key, event) -> key == KeyEvent.KEYCODE_DPAD_RIGHT
                        && event.getAction() == KeyEvent.ACTION_DOWN && focusPageEntry());
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(36));
            sidebar.addView(item, params);
            navigation[index] = item;
        }

        refreshInputNavigation();

        LinearLayout panel = vertical();
        panel.setPadding(dp(24), dp(34), dp(29), dp(21));
        root.addView(panel, new LinearLayout.LayoutParams(0, -1, 1f));

        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        title = label("", 31, WHITE, true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        status = new HomeStatus(this);
        header.addView(status, new LinearLayout.LayoutParams(-2, -2));
        panel.addView(header, new LinearLayout.LayoutParams(-1, dp(50)));

        scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setClipToPadding(false);
        body = vertical();
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        content = new FrameLayout(this);
        content.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        panel.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));
        return root;
    }

    private int defaultHomePage() {
        int page = getPreferences(MODE_PRIVATE).getInt(DEFAULT_HOME_PAGE, MINE);
        return page < CAST && pageVisible(page) ? page : MINE;
    }

    private boolean pageVisible(int page) {
        return page >= 0 && page < navigation.length && navigation[page].getVisibility() == View.VISIBLE;
    }

    private void refreshInputNavigation() {
        sources = tv.sources();
        int inputVisibility = sources.isEmpty() && tv.mountedUsb() == null ? View.GONE : View.VISIBLE;
        navigation[INPUTS].setVisibility(inputVisibility);
        List<View> visible = new ArrayList<>();
        for (NavItem item : navigation) {
            if (item.getVisibility() == View.VISIBLE) {
                item.setNextFocusLeftId(item.getId());
                visible.add(item);
            }
        }
        connectVerticalFocus(visible);
        if (currentPage == INPUTS && !pageVisible(INPUTS)) focusPage(MINE);
    }

    private static void connectVerticalFocus(List<View> items) {
        for (int index = 0; index < items.size(); index++) {
            View item = items.get(index);
            item.setNextFocusUpId(items.get(Math.max(0, index - 1)).getId());
            item.setNextFocusDownId(items.get(Math.min(items.size() - 1, index + 1)).getId());
        }
    }

    private void focusPage(int page) {
        if (!pageVisible(page)) page = MINE;
        navigation[page].requestFocus();
        selectPage(page);
    }

    private void selectPage(int page) {
        if (currentPage == page) {
            return;
        }
        leaveSort(false);
        currentPage = page;
        refreshNavigation();
        clearPageContent();
        boolean showCast = page == CAST;
        scroll.setVisibility(showCast ? View.GONE : View.VISIBLE);
        if (castPanel != null) {
            castPanel.setVisibility(showCast ? View.VISIBLE : View.GONE);
        }
        title.setText(showCast ? getString(R.string.simple_cast_name) : PAGE_NAMES[page]);
        if (showCast) {
            if (castPanel == null) {
                castPanel = new TvReceiverPanel(this);
                castPanel.setSidebarFocusId(navigation[CAST].getId());
                content.addView(castPanel, new FrameLayout.LayoutParams(-1, -1));
            }
        } else if (page == MINE) {
            buildMine();
        } else if (page == INPUTS) {
            buildInputs();
        } else {
            buildApps(installedApps());
        }
        updatePageEntry();
    }

    private void clearPageContent() {
        body.removeAllViews();
        pageCards.clear();
        appTiles.clear();
        sortMessage = null;
        scroll.scrollTo(0, 0);
    }

    private void updatePageEntry() {
        NavItem nav = navigation[currentPage];
        View entry = pageEntry();
        nav.setNextFocusRightId(entry == null ? nav.getId() : entry.getId());
    }

    private View pageEntry() {
        if (currentPage == CAST) {
            return castPanel.entryFocus();
        }
        return pageCards.isEmpty() ? null : pageCards.get(0);
    }

    private boolean focusPageEntry() {
        View entry = pageEntry();
        return entry != null && entry.requestFocus();
    }

    private void refreshNavigation() {
        for (int index = 0; index < navigation.length; index++) {
            NavItem item = navigation[index];
            if (item != null) {
                item.paintState(index == currentPage);
            }
        }
    }

    private void buildMine() {
        LinearLayout topRow = addRow();
        addSettingsCard(topRow, "个人中心", "小米账号与安全", IconView.Glyph.PERSON, 0xff405b91, tv.account());
        addCard(topRow, tile(getString(R.string.simple_cast_name), "手机投屏与接收文件",
                IconView.Glyph.INPUT, 0xff2f657c, () -> focusPage(CAST)), true);
        addSection("系统管理");
        LinearLayout row = addRow();
        addSettingsCard(row, "设置", "显示、声音与系统", IconView.Glyph.SETTINGS, 0xff405b91,
                tv.setting(Settings.ACTION_SETTINGS));
        addSettingsCard(row, "网络", "Wi-Fi 和以太网", IconView.Glyph.WIFI, 0xff2f657c,
                tv.setting(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS));
        addSettingsCard(row, "蓝牙", "遥控器与配件", IconView.Glyph.BLUETOOTH, 0xff514779,
                tv.setting(Settings.ACTION_BLUETOOTH_SETTINGS));
        addCard(row, tile("天气城市", "设置状态栏的天气", IconView.Glyph.WEATHER, 0xff365d64,
                status::chooseCity), true);

        LinearLayout shortcuts = addRow();
        if (HomeService.supportsRecentTasks()) {
            addCard(shortcuts, tile("最近任务", "切换或关闭应用", IconView.Glyph.RECENTS,
                    0xff256e67, this::openRecentTasks), true);
        }
        addSettingsCard(shortcuts, "应用管理", "查看和管理已安装应用", IconView.Glyph.MANAGE_APPS,
                0xff805335, tv.setting(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS, Settings.ACTION_APPLICATION_SETTINGS));
        addCard(shortcuts, tile("桌面设置", "选择系统默认桌面与启动页", IconView.Glyph.DESKTOP_SETTINGS,
                0xff4b598f, this::showDesktopSettings), true);

        connectMineRow(topRow, null, row);
        connectMineRow(row, topRow, shortcuts);
        connectMineRow(shortcuts, row, null);
        topRow.getChildAt(0).setNextFocusDownId(row.getChildAt(0).getId());
    }

    private void addSettingsCard(LinearLayout row, String name, String detail, IconView.Glyph glyph,
            int accent, Intent intent) {
        if (intent != null) {
            addCard(row, tile(name, detail, glyph, accent, () -> open(intent, "无法打开" + name)), true);
        }
    }

    private void connectMineRow(LinearLayout row, LinearLayout above, LinearLayout below) {
        int columns = row.getChildCount();
        for (int column = 0; column < columns; column++) {
            View card = row.getChildAt(column);
            card.setNextFocusLeftId(column == 0 ? navigation[MINE].getId()
                    : row.getChildAt(column - 1).getId());
            card.setNextFocusRightId(row.getChildAt(Math.min(column + 1, columns - 1)).getId());
            card.setNextFocusUpId(above == null ? card.getId()
                    : above.getChildAt((2 * column + 1) * above.getChildCount() / (2 * columns)).getId());
            card.setNextFocusDownId(below == null ? card.getId()
                    : below.getChildAt((2 * column + 1) * below.getChildCount() / (2 * columns)).getId());
        }
    }

    private void buildInputs() {
        List<TvCapabilities.Source> available = new ArrayList<>(sources);
        TvCapabilities.Source usb = tv.mountedUsb();
        if (usb != null) available.add(usb);
        if (available.isEmpty()) {
            addSection("暂无可打开的信号源");
            return;
        }
        LinearLayout row = null;
        for (int index = 0; index < available.size(); index++) {
            if (index % 3 == 0) row = addRow();
            TvCapabilities.Source source = available.get(index);
            addCard(row, tile(source.name, source.detail, source.icon, source.color,
                    () -> open(source.intent, "无法打开 " + source.name)), true);
        }
        connectGrid(3);
    }

    private void buildApps(List<InstalledApp> apps) {
        appOrder = apps;
        if (appOrder.isEmpty()) {
            addSection("暂无可打开的应用");
            return;
        }
        LinearLayout heading = horizontal();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(0, dp(9), 0, dp(14));
        heading.addView(label("已安装应用", 18, WHITE, true), new LinearLayout.LayoutParams(0, -2, 1f));
        sortMessage = label("", 14, MUTED, false);
        heading.addView(sortMessage);
        body.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        updateSortMessage();

        LinearLayout row = null;
        for (int index = 0; index < appOrder.size(); index++) {
            if (index % APP_COLUMNS == 0) {
                row = addRow();
            }
            AppTile card = new AppTile(index);
            card.bind(appOrder.get(index), false);
            addCard(row, card, false);
            appTiles.add(card);
        }
        for (int index = appOrder.size() % APP_COLUMNS; index > 0 && index < APP_COLUMNS; index++) {
            View spacer = new View(this);
            spacer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(spacer, cellParams(dp(115)));
        }
        connectGrid(APP_COLUMNS);
    }

    private void startSort() {
        sorting = true;
        updateSortMessage();
        if (focusedApp() < 0) {
            appTiles.get(0).requestFocus();
        }
    }

    private int focusedApp() {
        return appTiles.indexOf(getCurrentFocus());
    }

    private void selectApp(int index) {
        if (!sorting) {
            openApp(appOrder.get(index));
            return;
        }
        if (movingApp >= 0) {
            saveMove();
        } else {
            orderBeforeMove = new ArrayList<>(appOrder);
            movingApp = index;
            appTiles.get(index).bind(appOrder.get(index), true);
        }
        updateSortMessage();
    }

    private int sortTarget(int index, int keyCode) {
        if (index < 0) {
            return -2;
        }
        int column = index % APP_COLUMNS;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return column == 0 ? -1 : index - 1;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return column == APP_COLUMNS - 1 || index + 1 == appOrder.size() ? -1 : index + 1;
            case KeyEvent.KEYCODE_DPAD_UP:
                return index < APP_COLUMNS ? -1 : index - APP_COLUMNS;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return index + APP_COLUMNS < appOrder.size() ? index + APP_COLUMNS : -1;
            default:
                return -2;
        }
    }

    private void moveApp(int target) {
        int previous = movingApp;
        Collections.swap(appOrder, previous, target);
        movingApp = target;
        appTiles.get(previous).bind(appOrder.get(previous), false);
        AppTile selected = appTiles.get(target);
        selected.bind(appOrder.get(target), true);
        selected.requestFocus();
    }

    private void saveMove() {
        List<String> packages = new ArrayList<>();
        for (InstalledApp app : appOrder) {
            packages.add(app.component.getPackageName());
        }
        getPreferences(MODE_PRIVATE).edit().putString("app_order", TextUtils.join("\n", packages)).apply();
        appTiles.get(movingApp).bind(appOrder.get(movingApp), false);
        movingApp = -1;
        orderBeforeMove = null;
    }

    private void cancelMove() {
        InstalledApp selected = appOrder.get(movingApp);
        appOrder = orderBeforeMove;
        movingApp = -1;
        orderBeforeMove = null;
        for (int index = 0; index < appTiles.size(); index++) {
            appTiles.get(index).bind(appOrder.get(index), false);
        }
        appTiles.get(appOrder.indexOf(selected)).requestFocus();
        updateSortMessage();
    }

    private void leaveSort(boolean save) {
        if (!sorting) {
            return;
        }
        if (movingApp >= 0) {
            if (save) {
                saveMove();
            } else {
                cancelMove();
            }
        }
        sorting = false;
        updateSortMessage();
    }

    private void updateSortMessage() {
        if (sortMessage != null) {
            String message = "菜单键打开应用菜单";
            if (sorting) {
                message = movingApp >= 0 ? "方向键移动　确定键放下　返回键取消"
                        : "确定键选中应用　菜单键退出排序";
            }
            sortMessage.setText(message);
        }
    }

    private void addSection(String name) {
        TextView section = label(name, 17, MUTED, true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(9);
        params.bottomMargin = dp(5);
        body.addView(section, params);
    }

    private LinearLayout addRow() {
        LinearLayout row = horizontal();
        row.setClipChildren(false);
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private LinearLayout.LayoutParams cellParams(int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, height, 1f);
        params.rightMargin = dp(10);
        params.bottomMargin = dp(10);
        params.topMargin = dp(5);
        return params;
    }

    private void addCard(LinearLayout row, FrameLayout card, boolean shortcut) {
        row.addView(card, cellParams(dp(shortcut ? 119 : 115)));
        pageCards.add(card);
    }

    private void connectGrid(int columns) {
        int size = pageCards.size();
        for (int index = 0; index < size; index++) {
            View card = pageCards.get(index);
            int column = index % columns;
            int rowEnd = Math.min(size - 1, index - column + columns - 1);
            card.setNextFocusLeftId(column == 0 ? navigation[currentPage].getId()
                    : pageCards.get(index - 1).getId());
            card.setNextFocusRightId(pageCards.get(Math.min(rowEnd, index + 1)).getId());
            card.setNextFocusUpId(pageCards.get(index < columns ? index : index - columns).getId());
            int down = index - column + columns >= size ? index : Math.min(size - 1, index + columns);
            card.setNextFocusDownId(pageCards.get(down).getId());
        }
    }

    private FrameLayout tile(String name, String detail, IconView.Glyph glyph,
            int accent, Runnable onClick) {
        FrameLayout card = cardFrame(name + "，" + detail, onClick);
        FrameLayout iconBackground = new FrameLayout(this);
        iconBackground.setBackground(shape(accent, 10, false));
        FrameLayout.LayoutParams iconBox = new FrameLayout.LayoutParams(dp(40), dp(40),
                Gravity.TOP | Gravity.RIGHT);
        iconBox.setMargins(0, dp(16), dp(16), 0);
        card.addView(iconBackground, iconBox);
        IconView icon = new IconView(this, glyph, WHITE);
        iconBackground.addView(icon, new FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER));

        LinearLayout description = vertical();
        description.addView(label(name, 21, WHITE, true));
        TextView caption = label(detail, 13, MUTED, false);
        LinearLayout.LayoutParams captionParams = new LinearLayout.LayoutParams(-2, -2);
        captionParams.topMargin = dp(2);
        description.addView(caption, captionParams);
        FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(-1, -2,
                Gravity.BOTTOM | Gravity.LEFT);
        placement.setMargins(dp(17), 0, dp(13), dp(15));
        card.addView(description, placement);
        return card;
    }

    private FrameLayout cardFrame(String description, Runnable onClick) {
        FrameLayout card = new FrameLayout(this);
        card.setId(View.generateViewId());
        card.setFocusable(true);
        card.setClickable(true);
        card.setDefaultFocusHighlightEnabled(false);
        card.setContentDescription(description);
        card.setBackground(shape(CARD, 13, false));
        card.setOnFocusChangeListener((view, focused) ->
                card.setBackground(shape(focused ? 0xff373a42 : CARD, 13, focused)));
        card.setOnClickListener(view -> onClick.run());
        return card;
    }

    private List<InstalledApp> installedApps() {
        Map<String, InstalledApp> unique = new LinkedHashMap<>();
        addApps(unique, Intent.CATEGORY_LEANBACK_LAUNCHER);
        addApps(unique, Intent.CATEGORY_LAUNCHER);
        List<InstalledApp> apps = new ArrayList<>(unique.values());
        Collator collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        apps.sort((first, second) -> {
            int compare = collator.compare(first.label, second.label);
            return compare != 0 ? compare : first.component.compareTo(second.component);
        });
        List<InstalledApp> ordered = new ArrayList<>();
        for (String packageName : getPreferences(MODE_PRIVATE).getString("app_order", "").split("\n")) {
            InstalledApp app = unique.remove(packageName);
            if (app != null) {
                ordered.add(app);
            }
        }
        for (InstalledApp app : apps) {
            if (unique.containsKey(app.component.getPackageName())) {
                ordered.add(app);
            }
        }
        return ordered;
    }

    private void addApps(Map<String, InstalledApp> unique, String category) {
        PackageManager packages = getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(category);
        for (ResolveInfo info : packages.queryIntentActivities(query, 0)) {
            if (info.activityInfo == null || !info.activityInfo.exported) {
                continue;
            }
            String packageName = info.activityInfo.packageName;
            if (getPackageName().equals(packageName) || TvCapabilities.STOCK_HOME.equals(packageName)
                    || unique.containsKey(packageName)) {
                continue;
            }
            ComponentName component = new ComponentName(packageName, info.activityInfo.name);
            CharSequence appLabel = info.loadLabel(packages);
            String name = TextUtils.isEmpty(appLabel) ? packageName : appLabel.toString();
            unique.put(packageName, new InstalledApp(component, category, name, info));
        }
    }

    private void openApp(InstalledApp app) {
        Intent intent = new Intent(Intent.ACTION_MAIN)
                .addCategory(app.category)
                .setComponent(app.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        open(intent, "无法打开「" + app.label + "」");
    }

    @SuppressWarnings("deprecation")
    private void uninstallApp(InstalledApp app) {
        Intent intent = new Intent(Intent.ACTION_DELETE,
                Uri.fromParts("package", app.component.getPackageName(), null))
                .putExtra(Intent.EXTRA_RETURN_RESULT, true);
        try {
            startActivityForResult(intent, REQUEST_UNINSTALL_APP);
        } catch (ActivityNotFoundException | SecurityException error) {
            Toast.makeText(this, "无法打开系统卸载界面", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        TvReceiverService.activityResult(this, requestCode, resultCode);
        if (requestCode == REQUEST_UNINSTALL_APP) refreshAppPage();
        if (requestCode == REQUEST_DEFAULT_HOME) refreshDesktopSettings();
    }

    private void refreshAppPage() {
        if (currentPage != APPS || sorting) {
            return;
        }
        List<InstalledApp> apps = installedApps();
        if (sameApps(apps)) {
            return;
        }
        int index = focusedApp();
        clearPageContent();
        buildApps(apps);
        updatePageEntry();
        if (index < 0 || appTiles.isEmpty()) {
            navigation[APPS].requestFocus();
        } else {
            appTiles.get(Math.min(index, appTiles.size() - 1)).requestFocus();
        }
    }

    private boolean sameApps(List<InstalledApp> apps) {
        if (apps.size() != appOrder.size()) {
            return false;
        }
        for (int index = 0; index < apps.size(); index++) {
            InstalledApp incoming = apps.get(index), current = appOrder.get(index);
            if (!incoming.component.equals(current.component) || !incoming.label.equals(current.label)
                    || !Objects.equals(incoming.info.activityInfo.applicationInfo.sourceDir,
                            current.info.activityInfo.applicationInfo.sourceDir)) {
                return false;
            }
        }
        return true;
    }

    private void openRecentTasks() {
        if (!HomeService.openRecentTasks()) {
            Toast.makeText(this, "此系统暂无法打开最近任务", Toast.LENGTH_SHORT).show();
        }
    }

    private void showDesktopSettings() {
        if (desktopSettings != null && desktopSettings.isShowing()) return;
        boolean selected = DefaultHome.isSelected(this);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("桌面设置")
                .setMessage(desktopSettingsMessage(selected))
                .setNeutralButton("打开时显示", (window, which) -> showStartupPageSettings())
                .setNegativeButton("关闭", null)
                .setPositiveButton(defaultHomeAction(selected), (window, which) -> changeDefaultHome())
                .create();
        desktopSettings = dialog;
        dialog.setOnDismissListener(window -> {
            if (desktopSettings == dialog) desktopSettings = null;
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
    }

    private static String defaultHomeAction(boolean selected) {
        return selected ? "切回系统桌面" : "设为默认桌面";
    }

    private String desktopSettingsMessage(boolean selected) {
        String name = selected ? "简洁桌面" : "由电视系统管理";
        String message = "系统默认桌面 · " + name + "\n打开简桌面时显示 · " + PAGE_NAMES[defaultHomePage()];
        if (selected && TvCapabilities.needsXiaomiHomeRecovery()) {
            message += tv.isStockHomeDisabled()
                    ? "\n小米原厂桌面已停用。请在系统中启用后再切回。"
                    : "\n切回时，在系统列表选择「桌面」。";
            if (!HomeService.supportsRecentTasks()) {
                message += "\n要用主页键回到简洁桌面，请在无障碍设置开启「简洁桌面快捷入口」。";
            }
        }
        return message;
    }

    private void refreshDesktopSettings() {
        if (desktopSettings != null && desktopSettings.isShowing()) {
            boolean selected = DefaultHome.isSelected(this);
            desktopSettings.setMessage(desktopSettingsMessage(selected));
            desktopSettings.getButton(AlertDialog.BUTTON_POSITIVE).setText(defaultHomeAction(selected));
        }
    }

    @SuppressWarnings("deprecation")
    private void changeDefaultHome() {
        boolean selected = DefaultHome.isSelected(this);
        if (selected && tv.isStockHomeDisabled()) {
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", TvCapabilities.STOCK_HOME, null));
            open(details, "请先通过电视系统设置启用小米原厂桌面");
            return;
        }
        if (!selected) {
            try {
                Intent request = DefaultHome.requestIntent(this);
                if (request != null) {
                    startActivityForResult(request, REQUEST_DEFAULT_HOME);
                    return;
                }
            } catch (ActivityNotFoundException | SecurityException error) {
                // Use system settings when the role request has no accessible activity.
            }
        }
        if (!tryOpen(new Intent(Settings.ACTION_HOME_SETTINGS))
                && !tryOpen(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))) {
            Toast.makeText(this, "这台电视未开放默认桌面设置", Toast.LENGTH_LONG).show();
        }
    }

    private void showStartupPageSettings() {
        if (startupPageSettings != null && startupPageSettings.isShowing()) return;
        List<Integer> pages = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (int page = MINE; page < CAST; page++) {
            if (pageVisible(page)) {
                pages.add(page);
                labels.add(PAGE_NAMES[page]);
            }
        }
        startupPageSettings = new AlertDialog.Builder(this)
                .setTitle("打开简桌面时显示")
                .setSingleChoiceItems(labels.toArray(new String[0]), pages.indexOf(defaultHomePage()), (dialog, choice) -> {
                    int page = pages.get(choice);
                    getPreferences(MODE_PRIVATE).edit().putInt(DEFAULT_HOME_PAGE, page).apply();
                    dialog.dismiss();
                    focusPage(page);
                })
                .setNegativeButton("取消", null)
                .create();
        startupPageSettings.setOnDismissListener(dialog -> startupPageSettings = null);
        startupPageSettings.show();
    }

    private void closeDesktopSettings() {
        if (desktopSettings != null) desktopSettings.dismiss();
        if (startupPageSettings != null) startupPageSettings.dismiss();
    }

    private void open(Intent intent, String errorMessage) {
        if (!tryOpen(intent)) {
            Toast.makeText(this, errorMessage, Toast.LENGTH_SHORT).show();
        }
    }

    private boolean tryOpen(Intent intent) {
        try {
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException error) {
            return false;
        }
    }

    private GradientDrawable shape(int fill, int radius, boolean focused) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (focused) {
            drawable.setStroke(dp(2), WHITE);
        }
        return drawable;
    }

    private LinearLayout horizontal() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.HORIZONTAL);
        return view;
    }

    private LinearLayout vertical() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private TextView label(CharSequence value, int size, int color, boolean medium) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (medium) {
            view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        return view;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class InstalledApp {
        private final ComponentName component;
        private final String category;
        private final String label;
        private final ResolveInfo info;

        private InstalledApp(ComponentName component, String category, String label, ResolveInfo info) {
            this.component = component;
            this.category = category;
            this.label = label;
            this.info = info;
        }
    }

    private final class AppTile extends FrameLayout {
        private final int index;
        private final FrameLayout artwork;
        private final ImageView icon;
        private final FrameLayout moveArrows;
        private final IconView up;
        private final IconView right;
        private final IconView down;
        private final IconView left;
        private final TextView name;
        private boolean picked;

        private AppTile(int index) {
            super(MainActivity.this);
            this.index = index;
            setId(View.generateViewId());
            setFocusable(true);
            setClickable(true);
            setDefaultFocusHighlightEnabled(false);
            setClipChildren(false);
            setOnClickListener(view -> selectApp(index));
            setOnLongClickListener(view -> {
                if (!sorting) {
                    startSort();
                    selectApp(index);
                }
                return true;
            });
            setOnFocusChangeListener((view, focused) -> paint());

            LinearLayout content = vertical();
            content.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            content.setClipChildren(false);
            content.setClipToPadding(false);
            addView(content, new FrameLayout.LayoutParams(-1, -1));

            artwork = new FrameLayout(MainActivity.this);
            artwork.setBackground(shape(CARD, 18, false));
            artwork.setClipToOutline(true);
            content.addView(artwork, new LinearLayout.LayoutParams(dp(88), dp(88)));
            icon = new ImageView(MainActivity.this);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            artwork.addView(icon, new FrameLayout.LayoutParams(-1, -1));

            moveArrows = new FrameLayout(MainActivity.this);
            moveArrows.setVisibility(View.GONE);
            artwork.addView(moveArrows, new FrameLayout.LayoutParams(-1, -1));
            up = addArrow(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0);
            right = addArrow(Gravity.RIGHT | Gravity.CENTER_VERTICAL, 90);
            down = addArrow(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 180);
            left = addArrow(Gravity.LEFT | Gravity.CENTER_VERTICAL, 270);

            name = label("", 14, MUTED, false);
            name.setGravity(Gravity.CENTER);
            name.setMaxLines(1);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setPadding(dp(6), dp(2), dp(6), dp(2));
            LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(-1, -2);
            textParams.topMargin = dp(5);
            content.addView(name, textParams);
        }

        private IconView addArrow(int gravity, int rotation) {
            IconView arrow = new IconView(MainActivity.this, IconView.Glyph.ARROW, MOVE_ACCENT);
            arrow.setBackground(shape(BACKGROUND, 10, false));
            arrow.setRotation(rotation);
            FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(dp(20), dp(20), gravity);
            position.setMargins(dp(4), dp(4), dp(4), dp(4));
            moveArrows.addView(arrow, position);
            return arrow;
        }

        private void bind(InstalledApp app, boolean picked) {
            this.picked = picked;
            Drawable drawable = app.info.loadIcon(getPackageManager());
            icon.setImageDrawable(drawable);
            name.setText(app.label);
            setContentDescription(picked ? "移动 " + app.label : app.label);
            paint();
        }

        private void paint() {
            boolean focused = hasFocus();
            int tint = picked ? MOVE_ACCENT : focused ? APP_FOCUS : MUTED;
            if (picked || focused) {
                GradientDrawable ring = shape(Color.TRANSPARENT, 18, false);
                ring.setStroke(dp(4), tint);
                artwork.setForeground(ring);
            } else {
                artwork.setForeground(null);
            }
            moveArrows.setVisibility(picked ? View.VISIBLE : View.GONE);
            if (picked) {
                paintArrow(up, KeyEvent.KEYCODE_DPAD_UP);
                paintArrow(right, KeyEvent.KEYCODE_DPAD_RIGHT);
                paintArrow(down, KeyEvent.KEYCODE_DPAD_DOWN);
                paintArrow(left, KeyEvent.KEYCODE_DPAD_LEFT);
            }
            artwork.setScaleX(focused ? 1.07f : 1f);
            artwork.setScaleY(focused ? 1.07f : 1f);
            name.setTextColor(tint);
        }

        private void paintArrow(IconView arrow, int direction) {
            arrow.setTint(sortTarget(index, direction) >= 0 ? MOVE_ACCENT : 0xff737781);
        }
    }

    private final class NavItem extends LinearLayout {
        private final IconView icon;
        private final TextView text;

        private NavItem(String name, IconView.Glyph glyph) {
            super(MainActivity.this);
            setId(View.generateViewId());
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(10), 0, dp(7), 0);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setClickable(true);
            setDefaultFocusHighlightEnabled(false);
            setContentDescription(name);

            icon = new IconView(MainActivity.this, glyph, MUTED);
            addView(icon, new LinearLayout.LayoutParams(dp(17), dp(17)));

            text = label(name, 15, MUTED, true);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
            params.leftMargin = dp(8);
            addView(text, params);
        }

        private void paintState(boolean selected) {
            int highlight = this == navigation[APPS] ? APP_FOCUS : WHITE;
            int tint = hasFocus() ? ON_LIGHT : selected ? highlight : MUTED;
            setBackground(shape(hasFocus() ? highlight : selected ? NAV_SELECTED : Color.TRANSPARENT,
                    9, false));
            icon.setTint(tint);
            text.setTextColor(tint);
            setSelected(selected);
        }
    }
}
