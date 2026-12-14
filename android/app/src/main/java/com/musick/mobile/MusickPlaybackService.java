package com.musick.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

@OptIn(markerClass = UnstableApi.class)
public class MusickPlaybackService extends MediaSessionService {
    public interface PlaybackListener {
        void onPlaybackUpdate(String status, double positionSec, double durationSec, String errorMessage);
        void onTrackEnded();
        void onMediaAction(String action);
    }

    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final String CHANNEL_ID = "musick_playback_channel";
    private static final int FALLBACK_NOTIFICATION_ID = 1001;

    private static volatile MusickPlaybackService instance;
    private static volatile PlaybackListener listener;

    private ExoPlayer player;
    private MediaSession mediaSession;
    private final CustomEqualizerAudioProcessor eqProcessor = new CustomEqualizerAudioProcessor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean canGoNext = true;
    private boolean canGoPrevious = true;
    private String currentTitle = "";
    private String currentArtist = "";

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (player != null) {
                emitState(null);
                if (player.isPlaying() || player.getPlaybackState() == Player.STATE_BUFFERING) {
                    mainHandler.postDelayed(this, 500);
                }
            }
        }
    };

    public static MusickPlaybackService getInstance() {
        return instance;
    }

    public static void setListener(PlaybackListener l) {
        listener = l;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        ensureNotificationChannel();
        startForegroundSafely();
        LastFmClient.loadConfig(this);
        DiscordRpcManager.loadConfig(this);
        org.json.JSONObject savedEq = AutoEqRepository.loadActiveProfile(this);
        if (savedEq != null) {
            eqProcessor.setProfile(true, savedEq.optDouble("preamp", 0.0), AutoEqRepository.toProcessorBands(savedEq));
        }

        OkHttpDataSource.Factory okHttpFactory =
                new OkHttpDataSource.Factory(NewPipeDownloader.getInstance().getClient())
                        .setUserAgent(DEFAULT_UA);
        DefaultDataSource.Factory dataSourceFactory = new DefaultDataSource.Factory(this, okHttpFactory);

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build();

        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this) {
            @Nullable
            @Override
            protected AudioSink buildAudioSink(
                    @NonNull android.content.Context context,
                    boolean enableFloatOutput,
                    boolean enableAudioTrackPlaybackParams
            ) {
                return new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(new AudioProcessor[]{eqProcessor})
                        .build();
            }
        };

        player = new ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(dataSourceFactory))
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();

        TrackSelectionParameters.AudioOffloadPreferences offloadPrefs =
                new TrackSelectionParameters.AudioOffloadPreferences.Builder()
                        .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                        .setIsGaplessSupportRequired(false)
                        .setIsSpeedChangeSupportRequired(false)
                        .build();
        player.setTrackSelectionParameters(
                player.getTrackSelectionParameters()
                        .buildUpon()
                        .setAudioOffloadPreferences(offloadPrefs)
                        .build()
        );

        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_ENDED) {
                    mainHandler.removeCallbacks(progressTicker);
                    PlaybackListener l = listener;
                    if (l != null) l.onTrackEnded();
                } else {
                    emitState(null);
                    if (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) {
                        mainHandler.removeCallbacks(progressTicker);
                        mainHandler.post(progressTicker);
                    }
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                emitState(null);
                DiscordRpcManager.updatePresence(currentTitle, currentArtist, isPlaying);
                mainHandler.removeCallbacks(progressTicker);
                if (isPlaying) {
                    mainHandler.post(progressTicker);
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                mainHandler.removeCallbacks(progressTicker);
                emitState(error.getMessage() != null ? error.getMessage() : "Playback error");
            }
        });

        ForwardingPlayer sessionPlayer = new ForwardingPlayer(player) {
            @Override
            public boolean isCommandAvailable(int command) {
                if (command == COMMAND_SEEK_TO_NEXT || command == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
                    return canGoNext;
                }
                if (command == COMMAND_SEEK_TO_PREVIOUS || command == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
                    return canGoPrevious;
                }
                return super.isCommandAvailable(command);
            }

            @Override
            public void seekToNext() {
                PlaybackListener l = listener;
                if (l != null) l.onMediaAction("next");
            }

            @Override
            public void seekToNextMediaItem() {
                seekToNext();
            }

            @Override
            public void seekToPrevious() {
                PlaybackListener l = listener;
                if (l != null) l.onMediaAction("previous");
            }

            @Override
            public void seekToPreviousMediaItem() {
                seekToPrevious();
            }
        };

        Intent launchIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent sessionActivity = launchIntent != null
                ? PendingIntent.getActivity(this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
                : null;

        MediaSession.Builder builder = new MediaSession.Builder(this, sessionPlayer);
        if (sessionActivity != null) {
            builder.setSessionActivity(sessionActivity);
        }
        mediaSession = builder.build();
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "Pemutar Musik",
                        NotificationManager.IMPORTANCE_LOW
                );
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
        }
    }

    private void startForegroundSafely() {
        try {
            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("Musick")
                    .setContentText("Memutar audio di latar belakang")
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setOngoing(true)
                    .setSilent(true)
                    .build();
            int fgsType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    : 0;
            ServiceCompat.startForeground(this, FALLBACK_NOTIFICATION_ID, notification, fgsType);
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    @Override
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    private volatile boolean pendingPlay = false;

    public void setPendingPlay(boolean pending) {
        this.pendingPlay = pending;
    }

    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        if (player == null || (!player.getPlayWhenReady() && !pendingPlay)) {
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(progressTicker);
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    public void playUrl(String url, String title, String artist, String coverUrl, double startSec) {
        mainHandler.post(() -> {
            if (player == null) return;
            currentTitle = title != null ? title : "Musick";
            currentArtist = artist != null ? artist : "";
            MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .setTitle(currentTitle)
                    .setArtist(currentArtist);
            if (coverUrl != null && !coverUrl.isEmpty()) {
                meta.setArtworkUri(Uri.parse(coverUrl));
            }
            MediaItem item = new MediaItem.Builder()
                    .setUri(url)
                    .setMediaMetadata(meta.build())
                    .build();
            player.setMediaItem(item);
            if (startSec > 0) {
                player.seekTo((long) (startSec * 1000L));
            }
            player.prepare();
            player.play();
            pendingPlay = false;
            LastFmClient.onSongStart(currentTitle, currentArtist, Math.max(0L, player.getDuration()));
            DiscordRpcManager.updatePresence(currentTitle, currentArtist, true);
            mainHandler.removeCallbacks(progressTicker);
            mainHandler.post(progressTicker);
        });
    }

    public void setPlaying(boolean play) {
        mainHandler.post(() -> {
            if (player == null) return;
            if (play) {
                player.play();
            } else {
                player.pause();
            }
        });
    }

    public void seekToSeconds(double sec) {
        mainHandler.post(() -> {
            if (player == null) return;
            player.seekTo(Math.max(0L, (long) (sec * 1000L)));
            emitState(null);
        });
    }

    public void setNavAvailability(boolean hasNext, boolean hasPrevious) {
        this.canGoNext = hasNext;
        this.canGoPrevious = hasPrevious;
    }

    public void setEqProfile(boolean enabled, double preampDb, java.util.List<CustomEqualizerAudioProcessor.Band> bands) {
        eqProcessor.setProfile(enabled, preampDb, bands);
    }

    public synchronized String getCurrentStatus() {
        if (player == null) return "idle";
        int state = player.getPlaybackState();
        if (state == Player.STATE_BUFFERING) return "loading";
        if (player.isPlaying()) return "playing";
        if (state == Player.STATE_READY) return "paused";
        return "idle";
    }

    public synchronized double getCurrentPositionSec() {
        if (player == null) return 0.0;
        return Math.max(0.0, player.getCurrentPosition() / 1000.0);
    }

    public synchronized double getDurationSec() {
        if (player == null) return 0.0;
        long raw = player.getDuration();
        return raw > 0 ? raw / 1000.0 : 0.0;
    }

    private void emitState(@Nullable String errorMessage) {
        PlaybackListener l = listener;
        if (l == null || player == null) return;
        String status;
        int state = player.getPlaybackState();
        if (errorMessage != null) {
            status = "error";
        } else if (state == Player.STATE_BUFFERING) {
            status = "loading";
        } else if (player.isPlaying()) {
            status = "playing";
        } else if (state == Player.STATE_READY) {
            status = "paused";
        } else {
            status = "idle";
        }
        double posSec = Math.max(0.0, player.getCurrentPosition() / 1000.0);
        long rawDur = player.getDuration();
        double durSec = rawDur > 0 ? rawDur / 1000.0 : 0.0;
        l.onPlaybackUpdate(status, posSec, durSec, errorMessage);
    }
}
