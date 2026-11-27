package com.liuguang.cast.airplay;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import com.liuguang.cast.dlna.DlnaReceiver;
import com.liuguang.cast.dlna.DlnaTransport;
import com.liuguang.cast.dlna.DlnaVideoPlayer;
import com.liuguang.cast.shared.LanIpv4;
import com.liuguang.cast.tv.CastVerification;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import io.github.jqssun.airplay.bridge.NativeBridge;
import io.github.jqssun.airplay.bridge.RaopCallbackHandler;

public final class AirPlayReceiverService extends Service {
    private static final String TAG = "LiuguangAirPlay";
    private static final String CHANNEL = "airplay_receiver";
    private static final int NOTIFICATION_ID = 0x4169;
    private static final int WIDTH = 1920;
    private static final int HEIGHT = 1080;
    private static final int FPS = 60;
    private static final int DLNA_PORT_OFFSET = 10;
    private static final long PIN_DISPLAY_MS = 60_000;

    private static AirPlayReceiverService current;
    private static WeakReference<Activity> host = new WeakReference<>(null);

    public static void launch(Context context) {
        if (context instanceof Activity activity) host = new WeakReference<>(activity);
        Intent intent = new Intent(context, AirPlayReceiverService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (IllegalStateException | SecurityException error) {
            Log.w(TAG, "Could not start AirPlay receiver", error);
        }
    }

    public static void refreshVerification(Activity activity) {
        AirPlayReceiverService service = current;
        if (service == null || !service.foreground) {
            launch(activity);
            return;
        }
        service.dismissPin();
        if (service.mirroring) service.finishPlayback();
        service.control.post(() -> {
            if (service.closing || service.requirePin == CastVerification.airPlayCodeRequired(service)) return;
            service.stopServer();
            service.video.endSession();
            service.startServer(service.port);
        });
    }

    static AirPlayReceiverService current() {
        return current;
    }

    private static Activity visibleHost() {
        Activity activity = host.get();
        return activity != null && !activity.isFinishing() && !activity.isDestroyed() && activity.hasWindowFocus()
                ? activity : null;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable closePin = this::dismissPin;
    private Dialog pinDialog;
    private AlertDialog dlnaPrompt;
    private long pendingDlnaSession;
    private final Runnable expireDlnaPrompt = () -> rejectDlnaPrompt(pendingDlnaSession);
    private AirPlayPlaybackActivity player;
    private Surface playbackSurface;
    private boolean mirroring;
    private int width = WIDTH;
    private int height = HEIGHT;
    private int dlnaWidth = WIDTH;
    private int dlnaHeight = HEIGHT;
    private DlnaVideoPlayer dlnaVideo;
    private DlnaTransport dlnaTransport;
    private boolean foreground;

    // The control thread owns the native handle and discovery registrations.
    private HandlerThread thread;
    private Handler control;
    private final ArrayList<NsdManager.RegistrationListener> registrations = new ArrayList<>();
    private NsdManager nsd;
    private WifiManager.MulticastLock multicast;
    private long handle;
    private int connections;
    private int port;
    private boolean requirePin;
    private String name;
    private volatile boolean closing;
    private volatile ReceiverCallbacks callbacks;
    private AirPlayVideoRenderer video;
    private DlnaReceiver dlnaReceiver;

    @Override public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("AirPlayControl");
        thread.start();
        control = new Handler(thread.getLooper());
        video = new AirPlayVideoRenderer(this);
        dlnaTransport = new DlnaTransport(new DlnaTransport.Player() {
            @Override public void open(long session, URI media, long positionMs, InetAddress peer) {
                main.post(() -> {
                    if (!dlnaTransport.isActive(session)) return;
                    if (CastVerification.otherConfirmationRequired(AirPlayReceiverService.this)) {
                        confirmDlna(session, media, positionMs, peer);
                    } else {
                        openDlnaPlayback(session, media, positionMs);
                    }
                });
            }

            @Override public void setPlaying(long session, boolean playing) {
                main.post(() -> {
                    if (isDlnaPlayback(session)) dlnaVideo.setPlaying(playing);
                });
            }

            @Override public void seek(long session, long positionMs) {
                main.post(() -> {
                    if (isDlnaPlayback(session)) dlnaVideo.seek(positionMs);
                });
            }

            @Override public void close(long session) {
                main.post(() -> {
                    if (pendingDlnaSession == session) dismissDlnaPrompt();
                    if (isDlnaPlayback(session)) finishPlayback();
                });
            }
        });
        dlnaVideo = new DlnaVideoPlayer(main, new DlnaVideoPlayer.Listener() {
            @Override public void onVideoSize(int width, int height) {
                dlnaWidth = width;
                dlnaHeight = height;
                if (player != null) player.setVideoSize(width, height);
            }

            @Override public void onProgress(long session, DlnaTransport.State state, long positionMs, long durationMs) {
                dlnaTransport.progress(session, state, positionMs, durationMs);
            }

            @Override public void onEnded(long session, boolean failed) {
                dlnaTransport.ended(session, failed);
                closePlaybackActivity();
            }
        });
        current = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!foreground) {
            try {
                Bundle profile = getPackageManager().getServiceInfo(
                        new ComponentName(this, AirPlayReceiverService.class), PackageManager.GET_META_DATA).metaData;
                name = profile.getString("com.liuguang.cast.airplay.NAME");
                port = profile.getInt("com.liuguang.cast.airplay.PORT");
                if (name == null || name.isEmpty() || port <= 0 || port > 65535) {
                    throw new IllegalArgumentException("Missing AirPlay service name or port");
                }
                promote();
                foreground = true;
                control.post(() -> {
                    startServer(port);
                    if (!closing && nsd != null) startDlna(port + DLNA_PORT_OFFSET);
                });
            } catch (PackageManager.NameNotFoundException | RuntimeException error) {
                Log.e(TAG, "AirPlay service could not start", error);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onDestroy() {
        closing = true;
        if (current == this) current = null;
        finishPlayback();
        control.post(() -> {
            try {
                if (dlnaReceiver != null) dlnaReceiver.close();
                stopServer();
            } finally {
                video.close();
                thread.quitSafely();
            }
        });
        super.onDestroy();
    }

    private void promote() {
        Notification.Builder notification;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, "投屏接收", NotificationManager.IMPORTANCE_LOW));
            notification = new Notification.Builder(this, CHANNEL);
        } else {
            notification = new Notification.Builder(this);
        }
        startForeground(NOTIFICATION_ID, notification
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(name)
                .setContentText("等待投屏")
                .setOngoing(true)
                .build());
    }

    private void startDlna(int port) {
        try {
            dlnaReceiver = new DlnaReceiver(name, UUID.nameUUIDFromBytes(receiverAddress()), port,
                    () -> {
                        ArrayList<Inet4Address> addresses = new ArrayList<>();
                        for (LanIpv4 link : LanIpv4.links(this)) addresses.add(link.address());
                        return addresses;
                    }, dlnaTransport);
            Log.i(TAG, "DLNA receiver listening on " + dlnaReceiver.port());
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not start DLNA receiver", error);
        }
    }

    private void startServer(int port) {
        if (closing) return;
        try {
            NativeBridge nativeBridge = NativeBridge.INSTANCE;
            AudioManager audio = getSystemService(AudioManager.class);
            nativeBridge.nativeSetDefaultStreamValues(
                    audioProperty(audio, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE),
                    audioProperty(audio, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER));
            ReceiverCallbacks events = new ReceiverCallbacks(port);
            callbacks = events;
            File key = new File(getFilesDir(), "airplay.pem");
            requirePin = CastVerification.airPlayCodeRequired(this);
            handle = nativeBridge.nativeInit(events, receiverAddress(), name, key.getAbsolutePath(), false, requirePin);
            if (handle == 0) throw new IllegalStateException("AirPlay runtime failed to initialize");

            nativeBridge.nativeSetH265Enabled(handle, false);
            nativeBridge.nativeSetCodecs(handle, false, true);
            nativeBridge.nativeSetHlsEnabled(handle, false);
            nativeBridge.nativeSetLang(handle, Locale.getDefault().toLanguageTag());
            nativeBridge.nativeSetFeature(handle, NativeBridge.FT_MIRROR, true);
            nativeBridge.nativeSetFeature(handle, NativeBridge.FT_AUDIO, true);
            nativeBridge.nativeSetDisplaySize(handle, WIDTH, HEIGHT, FPS);
            nativeBridge.nativeSetPlist(handle, "maxFPS", FPS);
            nativeBridge.nativeSetPlist(handle, "overscanned", 0);
            nativeBridge.nativeServerAudioConfigure(handle, 0, 95, 0, false, false, true, true, false);
            int boundPort = nativeBridge.nativeStart(handle, port);
            if (boundPort <= 0) throw new IllegalStateException("AirPlay runtime could not listen on " + port);

            nsd = getSystemService(NsdManager.class);
            WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
            if (wifi != null && multicast == null) {
                multicast = wifi.createMulticastLock("AirPlayReceiver");
                multicast.setReferenceCounted(false);
                multicast.acquire();
            }
            announce(nativeBridge.nativeGetServerName(handle), "_airplay._tcp", boundPort,
                    nativeBridge.nativeGetAirplayTxtRecords(handle));
            announce(nativeBridge.nativeGetRaopServiceName(handle), "_raop._tcp", boundPort,
                    nativeBridge.nativeGetRaopTxtRecords(handle));
            Log.i(TAG, "Started " + name + " on port " + boundPort);
        } catch (RuntimeException | LinkageError error) {
            Log.e(TAG, "AirPlay receiver failed to start", error);
            stopSelf();
        }
    }

    private void stopServer() {
        callbacks = null;
        connections = 0;
        for (NsdManager.RegistrationListener listener : registrations) {
            try {
                nsd.unregisterService(listener);
            } catch (RuntimeException error) {
                Log.d(TAG, "AirPlay announcement already removed", error);
            }
        }
        registrations.clear();
        if (multicast != null) {
            if (multicast.isHeld()) multicast.release();
            multicast = null;
        }
        if (handle != 0) {
            NativeBridge.INSTANCE.nativeStop(handle);
            NativeBridge.INSTANCE.nativeDestroy(handle);
            handle = 0;
        }
    }

    private void announce(String serviceName, String type, int port, Map<String, String> attributes) {
        if (serviceName == null || attributes == null) {
            throw new IllegalStateException("AirPlay DNS-SD data unavailable");
        }
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(serviceName);
        info.setServiceType(type);
        info.setPort(port);
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            info.setAttribute(entry.getKey(), entry.getValue());
        }
        NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo service) {
                Log.d(TAG, "Discovered as " + service.getServiceName() + " " + type);
            }
            @Override public void onRegistrationFailed(NsdServiceInfo service, int error) {
                Log.w(TAG, "Could not announce " + type + ", error " + error);
            }
            @Override public void onServiceUnregistered(NsdServiceInfo service) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo service, int error) {
                Log.w(TAG, "Could not withdraw " + type + ", error " + error);
            }
        };
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        registrations.add(listener);
    }

    private byte[] receiverAddress() {
        SharedPreferences prefs = getSharedPreferences("airplay", MODE_PRIVATE);
        String saved = prefs.getString("receiver_address", "");
        if (!saved.isEmpty()) {
            byte[] address = Base64.decode(saved, Base64.NO_WRAP);
            if (address.length == 6) return address;
        }
        byte[] address = new byte[6];
        new SecureRandom().nextBytes(address);
        address[0] = (byte) ((address[0] & 0xfc) | 2);
        prefs.edit().putString("receiver_address", Base64.encodeToString(address, Base64.NO_WRAP)).apply();
        return address;
    }

    private static int audioProperty(AudioManager audio, String property) {
        try {
            return Integer.parseInt(audio.getProperty(property));
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private void presentPin(String pin) {
        if (mirroring || pin == null || !pin.matches("[0-9]{4}")) return;
        boolean overlay = Settings.canDrawOverlays(this);
        Activity activity = overlay ? null : visibleHost();
        if (!overlay && activity == null) return;
        dismissPin();
        try {
            pinDialog = AirPlayPairPrompt.show(this, activity, name, pin);
            main.postDelayed(closePin, PIN_DISPLAY_MS);
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException error) {
            Log.w(TAG, "Could not show AirPlay pairing code", error);
        }
    }

    private void dismissPin() {
        main.removeCallbacks(closePin);
        if (pinDialog != null) {
            pinDialog.dismiss();
            pinDialog = null;
        }
    }

    private void openPlayback() {
        dismissPin();
        if (mirroring) return;
        stopDlnaPlayback();
        mirroring = true;
        if (player != null) {
            player.setVideoSize(width, height);
            video.setSurface(playbackSurface);
        } else {
            showPlaybackActivity();
        }
    }

    private void confirmDlna(long session, URI media, long positionMs, InetAddress peer) {
        if (pendingDlnaSession != 0) rejectDlnaPrompt(pendingDlnaSession);
        boolean overlay = Settings.canDrawOverlays(this);
        Activity activity = visibleHost();
        if (closing || mirroring || (activity == null && !overlay)) {
            dlnaTransport.ended(session, true);
            return;
        }
        Context context = activity == null ? this : activity;
        pendingDlnaSession = session;
        dlnaPrompt = new AlertDialog.Builder(context)
                .setTitle("允许视频投屏？")
                .setMessage("来自同一局域网的设备 " + peer.getHostAddress())
                .setNegativeButton("拒绝", (dialog, button) -> rejectDlnaPrompt(session))
                .setPositiveButton("允许", (dialog, button) -> {
                    dismissDlnaPrompt();
                    openDlnaPlayback(session, media, positionMs);
                })
                .setOnCancelListener(dialog -> rejectDlnaPrompt(session))
                .create();
        if (activity == null) dlnaPrompt.getWindow().setType(
                Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE);
        try {
            dlnaPrompt.show();
            dlnaPrompt.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus();
            main.postDelayed(expireDlnaPrompt, PIN_DISPLAY_MS);
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException | SecurityException error) {
            rejectDlnaPrompt(session);
            Log.w(TAG, "Could not show DLNA confirmation", error);
        }
    }

    private void rejectDlnaPrompt(long session) {
        if (session == 0 || pendingDlnaSession != session) return;
        dismissDlnaPrompt();
        dlnaTransport.ended(session, true);
    }

    private void dismissDlnaPrompt() {
        main.removeCallbacks(expireDlnaPrompt);
        pendingDlnaSession = 0;
        if (dlnaPrompt == null) return;
        dlnaPrompt.dismiss();
        dlnaPrompt = null;
    }

    private boolean isDlnaPlayback(long session) {
        return dlnaVideo.hasMedia() && dlnaVideo.session() == session;
    }

    private void openDlnaPlayback(long session, URI media, long positionMs) {
        if (!dlnaTransport.isActive(session)) return;
        if (closing || mirroring) {
            dlnaTransport.ended(session, true);
            return;
        }
        dismissPin();
        dlnaWidth = WIDTH;
        dlnaHeight = HEIGHT;
        dlnaVideo.open(session, media, positionMs, playbackSurface);
        if (!dlnaVideo.hasMedia()) return;
        if (player != null) player.setVideoSize(dlnaWidth, dlnaHeight);
        else showPlaybackActivity();
    }

    private void stopDlnaPlayback() {
        rejectDlnaPrompt(pendingDlnaSession);
        if (!dlnaVideo.hasMedia()) return;
        dlnaTransport.ended(dlnaVideo.session(), false);
        dlnaVideo.release();
    }

    private void showPlaybackActivity() {
        try {
            Intent intent = new Intent(this, AirPlayPlaybackActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            Activity activity = visibleHost();
            if (activity != null) activity.startActivity(intent);
            else startActivity(intent);
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not show AirPlay playback", error);
        }
    }

    private void finishPlayback() {
        mirroring = false;
        dismissPin();
        stopDlnaPlayback();
        closePlaybackActivity();
        width = WIDTH;
        height = HEIGHT;
    }

    private void closePlaybackActivity() {
        playbackSurface = null;
        if (player != null) {
            AirPlayPlaybackActivity activity = player;
            player = null;
            video.setSurface(null);
            activity.finish();
        }
    }

    boolean attachPlayer(AirPlayPlaybackActivity activity) {
        if (closing || (!mirroring && !dlnaVideo.hasMedia())) return false;
        player = activity;
        activity.setVideoSize(mirroring ? width : dlnaWidth, mirroring ? height : dlnaHeight);
        return true;
    }

    void playerSurface(AirPlayPlaybackActivity activity, Surface surface) {
        if (player != activity) return;
        playbackSurface = surface;
        if (mirroring) video.setSurface(surface);
        else dlnaVideo.setSurface(surface);
    }

    void detachPlayer(AirPlayPlaybackActivity activity) {
        if (player != activity) return;
        video.setSurface(null);
        playbackSurface = null;
        player = null;
        stopDlnaPlayback();
    }

    boolean canToggleVideo(AirPlayPlaybackActivity activity) {
        return player == activity && dlnaVideo.hasMedia();
    }

    void toggleVideo(AirPlayPlaybackActivity activity) {
        if (canToggleVideo(activity)) dlnaVideo.setPlaying(!dlnaVideo.wantsToPlay());
    }

    void disconnect(AirPlayPlaybackActivity activity) {
        if (player != activity) return;
        if (!mirroring) {
            finishPlayback();
            return;
        }
        ReceiverCallbacks session = callbacks;
        finishPlayback();
        video.endSession();
        if (session != null) session.onControl(() -> {
            stopServer();
            startServer(session.port);
        });
    }

    private final class ReceiverCallbacks implements RaopCallbackHandler {
        private final int port;
        private volatile float clientVolume;

        private ReceiverCallbacks(int port) {
            this.port = port;
        }

        private boolean active() {
            return !closing && callbacks == this;
        }

        private void onMain(Runnable action) {
            main.post(() -> {
                if (active()) action.run();
            });
        }

        private void onControl(Runnable action) {
            control.post(() -> {
                if (active() && handle != 0) action.run();
            });
        }

        @Override public void onDisplayPin(String pin) {
            onMain(() -> presentPin(pin));
        }

        @Override public void onMirrorRunning(boolean running) {
            if (!active()) return;
            if (running) {
                video.startSession();
                onMain(AirPlayReceiverService.this::openPlayback);
            } else {
                video.endSession();
                onMain(() -> {
                    if (mirroring) finishPlayback();
                });
            }
        }

        @Override public void onVideoData(byte[] data, long timestampNs, boolean hevc) {
            if (active()) video.onVideoData(data, timestampNs, hevc);
        }

        @Override public void onVideoSize(float sourceWidth, float sourceHeight, float videoWidth, float videoHeight) {
            if (!active() || !(videoWidth >= 16 && videoWidth <= 8192 && videoHeight >= 16 && videoHeight <= 8192)) return;
            int newWidth = Math.round(videoWidth);
            int newHeight = Math.round(videoHeight);
            video.setSize(newWidth, newHeight);
            onMain(() -> {
                width = newWidth;
                height = newHeight;
                if (mirroring && player != null) player.setVideoSize(width, height);
            });
        }

        @Override public void onAudioFormat(int type, int samplesPerFrame, boolean usingScreen) {
            onMain(AirPlayReceiverService.this::dismissPin);
            onControl(() -> {
                NativeBridge.INSTANCE.nativeServerAudioStart(handle);
                NativeBridge.INSTANCE.nativeServerAudioFormat(handle, type, samplesPerFrame);
            });
        }

        @Override public void onClientVolume(float db) {
            if (Float.isNaN(db)) return;
            clientVolume = Math.max(-144f, Math.min(db, 0f));
            onControl(() -> {
                float gain = clientVolume <= -144f ? 0f : (float) Math.pow(10, clientVolume / 20);
                NativeBridge.INSTANCE.nativeServerAudioSetClientGain(handle, gain);
            });
        }

        @Override public float onClientVolumeQuery() {
            return clientVolume;
        }

        @Override public void onConnectionInit() {
            onControl(() -> connections++);
        }

        @Override public void onConnectionDestroy() {
            onControl(() -> {
                connections = Math.max(connections - 1, 0);
                if (connections == 0) {
                    NativeBridge.INSTANCE.nativeServerAudioStop(handle);
                    clientVolume = 0;
                    NativeBridge.INSTANCE.nativeServerAudioSetClientGain(handle, 1);
                }
            });
        }

        @Override public void onConnectionReset(int reason) {}
        @Override public void onAudioTeardown() {}
    }
}
