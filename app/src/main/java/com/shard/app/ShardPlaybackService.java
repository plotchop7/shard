package com.shard.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ShardPlaybackService extends Service {
    public static final String CHANNEL_ID = "shard_playback_channel";
    public static final int NOTIF_ID = 701;

    public static final String ACTION_PLAY_TRACK = "com.shard.app.PLAY_TRACK";
    public static final String ACTION_TOGGLE = "com.shard.app.TOGGLE";
    public static final String ACTION_PLAY = "com.shard.app.PLAY";
    public static final String ACTION_PAUSE = "com.shard.app.PAUSE";
    public static final String ACTION_NEXT = "com.shard.app.NEXT";
    public static final String ACTION_PREV = "com.shard.app.PREV";
    public static final String ACTION_SEEK = "com.shard.app.SEEK";
    public static final String ACTION_SET_SHUFFLE = "com.shard.app.SET_SHUFFLE";
    public static final String ACTION_TOGGLE_SHUFFLE = "com.shard.app.TOGGLE_SHUFFLE";
    public static final String ACTION_STOP = "com.shard.app.STOP";

    public interface Callback {
        void onStateChanged(boolean playing, double posSec, double durSec, boolean loading);
        void onTrackEnded();
        void onNextRequested();
        void onPrevRequested();
        void onShuffleToggled(boolean shuffle);
        void onError(String message);
    }

    private static volatile Callback callback;

    public static void setCallback(Callback cb) {
        callback = cb;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService resolveExecutor = Executors.newSingleThreadExecutor();
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus = false;
    private boolean noisyRegistered = false;

    private MediaSession mediaSession;
    private MediaPlayer player;
    private boolean prepared = false;
    private boolean loadingStream = false;
    private boolean pendingPlay = false;
    private int pendingSeekMs = 0;
    private volatile int loadToken = 0;

    private String currentTitle = "shard";
    private String currentArtist = "";
    private long currentDurationMs = 0;
    private boolean shuffleOn = false;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> handler.post(() -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            hasAudioFocus = false;
            pauseInternal();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (player != null && prepared) player.setVolume(0.25f, 0.25f);
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            if (player != null && prepared) player.setVolume(1.0f, 1.0f);
        }
    });

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                handler.post(ShardPlaybackService.this::pauseInternal);
            }
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (player != null && prepared && player.isPlaying()) {
                notifyState(true);
                handler.postDelayed(this, 300);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannel();

        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, filter);
            }
            noisyRegistered = true;
        } catch (Throwable ignored) {
        }

        mediaSession = new MediaSession(this, "ShardMediaSession");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                playInternal();
            }

            @Override
            public void onPause() {
                pauseInternal();
            }

            @Override
            public void onSkipToNext() {
                Callback cb = callback;
                if (cb != null) cb.onNextRequested();
            }

            @Override
            public void onSkipToPrevious() {
                Callback cb = callback;
                if (cb != null) cb.onPrevRequested();
            }

            @Override
            public void onSeekTo(long pos) {
                seekInternal((int) pos);
            }

            @Override
            public void onCustomAction(String action, Bundle extras) {
                if (ACTION_TOGGLE_SHUFFLE.equals(action)) {
                    toggleShuffleInternal();
                }
            }
        });
        mediaSession.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        String action = intent.getAction();
        switch (action) {
            case ACTION_PLAY_TRACK: {
                long mediaId = intent.getLongExtra("mediaId", -1L);
                String filePath = intent.getStringExtra("filePath");
                String remoteId = intent.getStringExtra("remoteId");
                String title = intent.getStringExtra("title");
                String artist = intent.getStringExtra("artist");
                int startMs = intent.getIntExtra("startMs", 0);
                boolean autoplay = intent.getBooleanExtra("autoplay", true);
                shuffleOn = intent.getBooleanExtra("shuffle", shuffleOn);
                loadAndPlay(mediaId, filePath, remoteId, title, artist, startMs, autoplay);
                break;
            }
            case ACTION_TOGGLE:
                if (player != null && prepared && player.isPlaying()) pauseInternal();
                else playInternal();
                break;
            case ACTION_PLAY:
                playInternal();
                break;
            case ACTION_PAUSE:
                pauseInternal();
                break;
            case ACTION_NEXT: {
                Callback cb = callback;
                if (cb != null) cb.onNextRequested();
                break;
            }
            case ACTION_PREV: {
                Callback cb = callback;
                if (cb != null) cb.onPrevRequested();
                break;
            }
            case ACTION_SEEK:
                seekInternal(intent.getIntExtra("posMs", 0));
                break;
            case ACTION_SET_SHUFFLE:
                shuffleOn = intent.getBooleanExtra("shuffle", false);
                updateSessionAndNotification(player != null && prepared && player.isPlaying());
                break;
            case ACTION_TOGGLE_SHUFFLE:
                toggleShuffleInternal();
                break;
            case ACTION_STOP:
                stopInternal();
                break;
        }
        return START_NOT_STICKY;
    }

    private void toggleShuffleInternal() {
        shuffleOn = !shuffleOn;
        updateSessionAndNotification(player != null && prepared && player.isPlaying());
        Callback cb = callback;
        if (cb != null) cb.onShuffleToggled(shuffleOn);
    }

    private void loadAndPlay(
            long mediaId, String filePath, String remoteId, String title, String artist, int startMs, boolean autoplay
    ) {
        releasePlayer();
        currentTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "Без названия";
        currentArtist = artist != null ? artist.trim() : "";
        currentDurationMs = 0;
        pendingPlay = autoplay;
        pendingSeekMs = Math.max(0, startMs);
        final int token = ++loadToken;

        // Локальный файл
        if (mediaId > 0 || (filePath != null && !filePath.isEmpty())) {
            loadingStream = false;
            prepareLocal(mediaId, filePath, token, autoplay);
            return;
        }

        // Нескачанный трек — резолвим аудиопоток на фоновом потоке
        if (remoteId != null && !remoteId.isEmpty()) {
            loadingStream = true;
            updateMetadata();
            updateSessionAndNotification(autoplay);
            notifyState(false);

            resolveExecutor.execute(() -> {
                if (token != loadToken) return;
                try {
                    ShardYtEngine.ResolvedStreamInfo info = ShardYtEngine.getInstance().resolveAudioInfo(remoteId, false);
                    if (token != loadToken) return;
                    handler.post(() -> {
                        if (token != loadToken) return;
                        if (info.durationSec > 0) currentDurationMs = info.durationSec * 1000L;
                        prepareRemoteCandidate(info.candidates, 0, remoteId, token, autoplay);
                    });
                } catch (Exception e) {
                    if (token != loadToken) return;
                    final String msg = ShardYtEngine.safeMsg(e);
                    handler.post(() -> {
                        if (token != loadToken) return;
                        loadingStream = false;
                        updateSessionAndNotification(false);
                        Callback cb = callback;
                        if (cb != null) cb.onError("Поток: " + msg);
                    });
                }
            });
            return;
        }

        Callback cb = callback;
        if (cb != null) cb.onError("Пустой источник трека");
    }

    private void prepareLocal(long mediaId, String filePath, int token, boolean autoplay) {
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        try {
            mp.setAudioAttributes(buildAudioAttrs());
            if (mediaId > 0) {
                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId);
                mp.setDataSource(getApplicationContext(), uri);
            } else {
                mp.setDataSource(filePath);
            }
            attachPlayerListeners(mp, token, null, 0, null, autoplay);
            mp.prepareAsync();
            updateMetadata();
            updateSessionAndNotification(autoplay);
        } catch (Exception e) {
            releasePlayer();
            Callback cb = callback;
            if (cb != null) cb.onError("Файл недоступен");
        }
    }

    private void prepareRemoteCandidate(
            List<ShardYtEngine.StreamCandidate> candidates,
            int idx,
            String remoteId,
            int token,
            boolean autoplay
    ) {
        if (token != loadToken) return;
        if (candidates == null || idx >= candidates.size()) {
            loadingStream = false;
            ShardYtEngine.getInstance().evictStreamCache(remoteId);
            releasePlayer();
            updateSessionAndNotification(false);
            Callback cb = callback;
            if (cb != null) cb.onError("Не удалось запустить поток");
            return;
        }

        releasePlayer();
        loadingStream = true;
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        try {
            mp.setAudioAttributes(buildAudioAttrs());
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", ShardYtEngine.USER_AGENT);
            mp.setDataSource(getApplicationContext(), Uri.parse(candidates.get(idx).url), headers);
            attachPlayerListeners(mp, token, candidates, idx, remoteId, autoplay);
            mp.prepareAsync();
        } catch (Exception e) {
            releasePlayer();
            prepareRemoteCandidate(candidates, idx + 1, remoteId, token, autoplay);
        }
    }

    private void attachPlayerListeners(
            MediaPlayer mp,
            int token,
            List<ShardYtEngine.StreamCandidate> remoteCandidates,
            int remoteIdx,
            String remoteId,
            boolean autoplay
    ) {
        mp.setOnPreparedListener(p -> {
            if (token != loadToken || p != player) return;
            prepared = true;
            loadingStream = false;
            int dur = p.getDuration();
            if (dur > 0) currentDurationMs = dur;
            if (pendingSeekMs > 0 && currentDurationMs > 500) {
                p.seekTo((int) Math.min(pendingSeekMs, currentDurationMs - 300));
            }
            updateMetadata();
            if (pendingPlay) {
                playInternal();
            } else {
                updateSessionAndNotification(false);
                notifyState(false);
            }
        });

        mp.setOnCompletionListener(p -> {
            if (token != loadToken || p != player) return;
            handler.removeCallbacks(progressTicker);
            Callback cb = callback;
            if (cb != null) cb.onTrackEnded();
        });

        mp.setOnErrorListener((p, what, extra) -> {
            if (token != loadToken) return true;
            if (remoteCandidates != null && remoteIdx + 1 < remoteCandidates.size()) {
                prepareRemoteCandidate(remoteCandidates, remoteIdx + 1, remoteId, token, autoplay);
                return true;
            }
            loadingStream = false;
            if (remoteId != null) ShardYtEngine.getInstance().evictStreamCache(remoteId);
            releasePlayer();
            updateSessionAndNotification(false);
            Callback cb = callback;
            if (cb != null) cb.onError(remoteId != null ? "Ошибка аудиопотока" : "Не удалось воспроизвести файл");
            return true;
        });
    }

    private AudioAttributes buildAudioAttrs() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    private void playInternal() {
        pendingPlay = true;
        if (player == null || !prepared) return;
        if (!requestAudioFocus()) return;
        try {
            player.setVolume(1.0f, 1.0f);
            if (!player.isPlaying()) player.start();
            updateSessionAndNotification(true);
            notifyState(true);
            handler.removeCallbacks(progressTicker);
            handler.post(progressTicker);
        } catch (Exception ignored) {
        }
    }

    private void pauseInternal() {
        pendingPlay = false;
        handler.removeCallbacks(progressTicker);
        if (player != null && prepared) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (Exception ignored) {
            }
        }
        updateSessionAndNotification(false);
        notifyState(false);
    }

    private void seekInternal(int posMs) {
        pendingSeekMs = Math.max(0, posMs);
        if (player != null && prepared) {
            try {
                int dur = player.getDuration();
                int target = dur > 500 ? Math.min(pendingSeekMs, dur - 200) : pendingSeekMs;
                player.seekTo(Math.max(0, target));
                boolean playing = player.isPlaying();
                updateSessionAndNotification(playing);
                notifyState(playing);
            } catch (Exception ignored) {
            }
        }
    }

    private void stopInternal() {
        loadToken++;
        loadingStream = false;
        handler.removeCallbacks(progressTicker);
        releasePlayer();
        abandonAudioFocus();
        stopForeground(true);
        notifyState(false);
        stopSelf();
    }

    private void releasePlayer() {
        prepared = false;
        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {
            }
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }

    private void notifyState(boolean playing) {
        Callback cb = callback;
        if (cb == null) return;
        double pos = 0;
        double dur = currentDurationMs / 1000.0;
        if (player != null && prepared) {
            try {
                pos = player.getCurrentPosition() / 1000.0;
                int d = player.getDuration();
                if (d > 0) dur = d / 1000.0;
            } catch (Exception ignored) {
            }
        }
        cb.onStateChanged(playing, pos, dur, loadingStream);
    }

    private void updateMetadata() {
        if (mediaSession == null) return;
        MediaMetadata meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, loadingStream ? "Загрузка потока..." : currentArtist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs)
                .build();
        mediaSession.setMetadata(meta);
    }

    private void updateSessionAndNotification(boolean playing) {
        if (mediaSession == null) return;
        long pos = 0;
        if (player != null && prepared) {
            try {
                pos = player.getCurrentPosition();
            } catch (Exception ignored) {
            }
        }
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO;

        int shuffleIcon = shuffleOn ? R.drawable.ic_notif_shuffle : R.drawable.ic_notif_order;
        String shuffleLabel = shuffleOn ? "Вперемешку" : "По очереди";

        int pbState = loadingStream
                ? PlaybackState.STATE_BUFFERING
                : (playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);

        PlaybackState state = new PlaybackState.Builder()
                .setActions(actions)
                .setState(pbState, pos, playing ? 1.0f : 0.0f)
                .addCustomAction(new PlaybackState.CustomAction.Builder(
                        ACTION_TOGGLE_SHUFFLE, shuffleLabel, shuffleIcon).build())
                .build();
        mediaSession.setPlaybackState(state);

        Notification notif = buildNotification(playing || loadingStream, shuffleIcon, shuffleLabel);
        if (playing || loadingStream) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
            } catch (Throwable ignored) {
            }
        } else {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, notif);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH);
                } else {
                    stopForeground(false);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private PendingIntent serviceIntent(String action, int reqCode) {
        Intent i = new Intent(this, ShardPlaybackService.class).setAction(action);
        return PendingIntent.getService(this, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification(boolean playing, int shuffleIcon, String shuffleLabel) {
        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Action prevAct = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_previous),
                "Назад", serviceIntent(ACTION_PREV, 1)).build();
        Notification.Action playAct = new Notification.Action.Builder(
                Icon.createWithResource(this, playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                playing ? "Пауза" : "Играть", serviceIntent(ACTION_TOGGLE, 2)).build();
        Notification.Action nextAct = new Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_next),
                "Вперёд", serviceIntent(ACTION_NEXT, 3)).build();
        Notification.Action shuffleAct = new Notification.Action.Builder(
                Icon.createWithResource(this, shuffleIcon),
                shuffleLabel, serviceIntent(ACTION_TOGGLE_SHUFFLE, 4)).build();

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(currentTitle)
                .setContentText(loadingStream ? "Загрузка потока..." : currentArtist)
                .setContentIntent(contentPi)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(playing)
                .addAction(prevAct)
                .addAction(playAct)
                .addAction(nextAct)
                .addAction(shuffleAct)
                .setStyle(style)
                .build();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Воспроизведение shard", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }

    private boolean requestAudioFocus() {
        if (hasAudioFocus) return true;
        if (audioManager == null) return false;
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(buildAudioAttrs())
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(focusListener)
                .build();
        hasAudioFocus = (audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        return hasAudioFocus;
    }

    private void abandonAudioFocus() {
        if (!hasAudioFocus || audioManager == null) return;
        if (focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        hasAudioFocus = false;
    }

    @Override
    public void onDestroy() {
        loadToken++;
        handler.removeCallbacks(progressTicker);
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyRegistered = false;
        }
        releasePlayer();
        abandonAudioFocus();
        resolveExecutor.shutdownNow();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
