package dev.dalong.tvhome;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

final class TvCapabilities {
    static final String STOCK_HOME = "com.mitv.tvhome";
    static final String XIAOMI_SETTINGS = "com.xiaomi.mitv.settings";
    private static final String PLAYER = "com.xiaomi.mitv.tvplayer";
    private static final String MEDIA_EXPLORER = "com.xiaomi.mitv.mediaexplorer";
    private static final String SMART_PANEL = "com.xiaomi.mitv.smartpanel";
    private static final String SMART_HOME = "com.xiaomi.smarthome.tv";

    private final Context context;
    private final PackageManager packages;

    TvCapabilities(Context context) {
        this.context = context;
        packages = context.getPackageManager();
    }

    private static boolean isXiaomi() {
        return "xiaomi".equalsIgnoreCase(Build.MANUFACTURER);
    }

    static boolean needsXiaomiHomeRecovery() {
        return isXiaomi() && "freeguy".equalsIgnoreCase(Build.DEVICE);
    }

    boolean isStockHomeDisabled() {
        if (!needsXiaomiHomeRecovery()) return false;
        try {
            ApplicationInfo stock = packages.getApplicationInfo(STOCK_HOME, 0);
            return (stock.flags & ApplicationInfo.FLAG_SYSTEM) != 0 && !stock.enabled;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    Intent account() {
        if (!isXiaomi()
                || !Build.VERSION.INCREMENTAL.matches("(?i)OS\\d+(?:\\.\\d+)+\\.[A-Z0-9]+TV")) {
            return null;
        }
        return supported(new Intent(XIAOMI_SETTINGS + ".SECURITY_SETTINGS").setPackage(XIAOMI_SETTINGS));
    }

    Intent setting(String... actions) {
        for (String action : actions) {
            Intent intent = supported(new Intent(action));
            if (intent != null) return intent;
        }
        return null;
    }

    Intent smartPanel() {
        if (!isXiaomi()) return null;
        Intent intent = new Intent(SMART_PANEL + ".action.SHOW_PANEL")
                .setClassName(SMART_PANEL, SMART_PANEL + ".SmartPanelService");
        ResolveInfo service = packages.resolveService(intent, 0);
        return service != null && accessible(service.serviceInfo, service.serviceInfo.permission)
                ? intent : null;
    }

    Intent controlPanel() {
        if (!isXiaomi()) return null;
        Intent intent = new Intent("com.xiaomi.intent.action.show.globalsetting")
                .setClassName(XIAOMI_SETTINGS, XIAOMI_SETTINGS + ".SettingsBroadcastReceiver");
        for (ResolveInfo receiver : packages.queryBroadcastReceivers(intent, 0)) {
            if (accessible(receiver.activityInfo, receiver.activityInfo.permission)) return intent;
        }
        return null;
    }

    Intent smartHome() {
        if (!isXiaomi()) return null;
        Intent controlPage = supported(new Intent(SMART_HOME + ".action.CONTROL_PAGE").setPackage(SMART_HOME));
        if (controlPage != null) return controlPage;
        Intent launch = supported(packages.getLeanbackLaunchIntentForPackage(SMART_HOME));
        return launch != null ? launch : supported(packages.getLaunchIntentForPackage(SMART_HOME));
    }

    List<Source> sources() {
        List<Source> sources = new ArrayList<>();
        if (isXiaomi()) {
            for (int port = 1; port <= 3; port++) {
                addSource(sources, "HDMI " + port, "HDMI 输入", IconView.Glyph.HDMI, 0xff365a84,
                        xiaomiInput("EXTSRC_PLAY", port + 22));
            }
            addSource(sources, "TV", "模拟电视", IconView.Glyph.TV, 0xff435479, xiaomiInput("ATV_PLAY", 1));
            addSource(sources, "AV", "复合视频输入", IconView.Glyph.AV, 0xff704e65, xiaomiInput("EXTSRC_PLAY", 2));
            addSource(sources, "DTMB", "地面数字电视", IconView.Glyph.DTMB, 0xff3f6358,
                    xiaomiInput("DTMB_PLAY", 28));
        }
        if (sources.isEmpty()) addStandardInputs(sources);
        return sources;
    }

    Source mountedUsb() {
        if (!isXiaomi()) return null;
        StorageManager storage = context.getSystemService(StorageManager.class);
        if (storage == null) return null;
        for (StorageVolume volume : storage.getStorageVolumes()) {
            String state = volume.getState();
            if (volume.isRemovable() && (Environment.MEDIA_MOUNTED.equals(state)
                    || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state))) {
                Intent browse = supported(new Intent("duokan.mediaexplorer.intent.action.BROWSE_WITH_PATH")
                        .setPackage(MEDIA_EXPLORER).putExtra("from", "input"));
                return browse == null ? null
                        : new Source("USB", "打开外接存储", IconView.Glyph.USB, 0xff326b63, browse);
            }
        }
        return null;
    }

    private Intent xiaomiInput(String action, int source) {
        return supported(new Intent(PLAYER + "." + action).setPackage(PLAYER).putExtra("input", source));
    }

    private void addStandardInputs(List<Source> sources) {
        TvInputManager inputs = context.getSystemService(TvInputManager.class);
        if (inputs == null) return;
        for (TvInputInfo input : inputs.getTvInputList()) {
            if (!input.isPassthroughInput() || input.isHidden(context) || input.getParentId() != null) continue;
            Intent view = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(TvContract.buildChannelUriForPassthroughInput(input.getId()),
                            TvContract.Channels.CONTENT_ITEM_TYPE);
            for (ResolveInfo match : packages.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY)) {
                if ((match.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0
                        || !accessible(match.activityInfo, match.activityInfo.permission)) continue;
                CharSequence label = input.loadCustomLabel(context);
                if (TextUtils.isEmpty(label)) label = input.loadLabel(context);
                boolean hdmi = input.getType() == TvInputInfo.TYPE_HDMI;
                sources.add(new Source(TextUtils.isEmpty(label) ? (hdmi ? "HDMI" : "外接输入") : label.toString(),
                        hdmi ? "HDMI 输入" : "电视输入", hdmi ? IconView.Glyph.HDMI : IconView.Glyph.INPUT,
                        0xff365a84, view.setClassName(match.activityInfo.packageName, match.activityInfo.name)));
                break;
            }
        }
    }

    private Intent supported(Intent intent) {
        if (intent == null) return null;
        for (ResolveInfo match : packages.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (accessible(match.activityInfo, match.activityInfo.permission)) return intent;
        }
        return null;
    }

    private boolean accessible(ComponentInfo component, String permission) {
        return component.exported && (permission == null
                || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED);
    }

    private static void addSource(List<Source> sources, String name, String detail,
            IconView.Glyph icon, int color, Intent intent) {
        if (intent != null) sources.add(new Source(name, detail, icon, color, intent));
    }

    static final class Source {
        final String name;
        final String detail;
        final IconView.Glyph icon;
        final int color;
        final Intent intent;

        Source(String name, String detail, IconView.Glyph icon, int color, Intent intent) {
            this.name = name;
            this.detail = detail;
            this.icon = icon;
            this.color = color;
            this.intent = intent;
        }
    }
}
