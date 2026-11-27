package com.liuguang.cast.dlna;

import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.net.URI;

public final class DlnaVideoPlayer {
    public interface Listener {
        void onVideoSize(int width, int height);
        void onProgress(long session, DlnaTransport.State state, long positionMs, long durationMs);
        void onEnded(long session, boolean failed);
    }

    private static final String TAG = "LiuguangDlna";
    private static final long SURFACE_GRACE_MS = 5_000;
    private final Handler main;
    private final Listener listener;
    private final Runnable prepareTimeout = () -> end(true);
    private final Runnable surfaceTimeout = () -> end(false);
    private final Runnable tick = this::reportProgress;
    private MediaPlayer player;
    private Surface surface;
    private long session;
    private long startPositionMs;
    private boolean prepared;
    private boolean buffering;
    private boolean playing;

    public DlnaVideoPlayer(Handler main, Listener listener) {
        this.main = main;
        this.listener = listener;
    }

    public boolean hasMedia() {
        return player != null;
    }

    public long session() {
        return session;
    }

    public boolean wantsToPlay() {
        return playing;
    }

    public void open(long session, URI media, long positionMs, Surface surface) {
        release();
        this.session = session;
        this.startPositionMs = positionMs;
        this.surface = surface;
        playing = true;
        try {
            MediaPlayer next = new MediaPlayer();
            player = next;
            next.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
            next.setOnPreparedListener(this::onPrepared);
            next.setOnCompletionListener(current -> { if (player == current) end(false); });
            next.setOnErrorListener((current, what, extra) -> {
                if (player == current) {
                    Log.w(TAG, "Video playback error " + what + "/" + extra);
                    end(true);
                }
                return true;
            });
            next.setOnInfoListener((current, what, extra) -> {
                if (player != current) return false;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) buffering = true;
                else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) buffering = false;
                else return false;
                reportProgress();
                return true;
            });
            next.setOnVideoSizeChangedListener((current, width, height) -> {
                if (player == current && width > 0 && height > 0) listener.onVideoSize(width, height);
            });
            next.setDataSource(media.toASCIIString());
            next.setSurface(surface);
            next.prepareAsync();
            main.postDelayed(prepareTimeout, 20_000);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not prepare video (" + error.getClass().getSimpleName() + ")");
            if (player == null) listener.onEnded(session, true);
            else end(true);
        }
    }

    private void onPrepared(MediaPlayer current) {
        if (player != current) return;
        prepared = true;
        if (startPositionMs > 0) seek(startPositionMs);
        applyPlaybackState();
    }

    public void setSurface(Surface surface) {
        boolean lostSurface = this.surface != null && surface == null;
        this.surface = surface;
        if (player == null) return;
        try {
            player.setSurface(surface);
            if (surface != null) main.removeCallbacks(surfaceTimeout);
            else if (lostSurface && prepared) main.postDelayed(surfaceTimeout, SURFACE_GRACE_MS);
            applyPlaybackState();
        } catch (IllegalStateException error) {
            end(true);
        }
    }

    public void setPlaying(boolean playing) {
        this.playing = playing;
        applyPlaybackState();
    }

    public void seek(long positionMs) {
        startPositionMs = positionMs;
        if (player == null || !prepared) return;
        try {
            int duration = player.getDuration();
            long target = duration > 0 ? Math.min(positionMs, duration) : positionMs;
            if (Build.VERSION.SDK_INT >= 26) player.seekTo(target, MediaPlayer.SEEK_CLOSEST);
            else player.seekTo((int) Math.min(target, Integer.MAX_VALUE));
        } catch (IllegalStateException error) {
            end(true);
        }
    }

    public void release() {
        main.removeCallbacks(prepareTimeout);
        main.removeCallbacks(surfaceTimeout);
        main.removeCallbacks(tick);
        MediaPlayer previous = player;
        player = null;
        prepared = false;
        buffering = false;
        playing = false;
        surface = null;
        if (previous != null) previous.release();
    }

    private void applyPlaybackState() {
        if (player == null || !prepared) return;
        try {
            boolean visible = surface != null && surface.isValid();
            if (visible) main.removeCallbacks(prepareTimeout);
            if (playing && visible) {
                if (!player.isPlaying()) player.start();
            } else if (player.isPlaying()) {
                player.pause();
            }
            reportProgress();
        } catch (IllegalStateException error) {
            end(true);
        }
    }

    private void reportProgress() {
        main.removeCallbacks(tick);
        if (player == null || !prepared) return;
        try {
            boolean visible = surface != null && surface.isValid();
            DlnaTransport.State state = !visible || (playing && buffering) ? DlnaTransport.State.TRANSITIONING
                    : playing ? DlnaTransport.State.PLAYING : DlnaTransport.State.PAUSED_PLAYBACK;
            listener.onProgress(session, state, player.getCurrentPosition(), player.getDuration());
            main.postDelayed(tick, 400);
        } catch (IllegalStateException error) {
            end(true);
        }
    }

    private void end(boolean failed) {
        if (player == null) return;
        release();
        listener.onEnded(session, failed);
    }
}
