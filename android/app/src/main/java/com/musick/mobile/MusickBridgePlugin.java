package com.musick.mobile;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.common.util.concurrent.ListenableFuture;

import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.search.SearchExtractor;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

@CapacitorPlugin(name = "MusickBridge")
public class MusickBridgePlugin extends Plugin {
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final Pattern VID_RX = Pattern.compile("(?:v=|/)([a-zA-Z0-9_-]{11})");
    private static volatile boolean initialized = false;
    private static final long STREAM_CACHE_TTL_MS = 10 * 60 * 1000L;
    private final ConcurrentHashMap<String, CachedStreamInfo> streamCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<StreamInfo>> inFlightStreams = new ConcurrentHashMap<>();
    private ListenableFuture<MediaController> controllerFuture;

    private static final class CachedStreamInfo {
        final StreamInfo info;
        final long expiresAtMs;

        CachedStreamInfo(StreamInfo info, long expiresAtMs) {
            this.info = info;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private StreamInfo getOrFetchStreamInfo(String videoId) throws Exception {
        long now = System.currentTimeMillis();
        CachedStreamInfo cached = streamCache.get(videoId);
        if (cached != null && now < cached.expiresAtMs) {
            return cached.info;
        }

        CompletableFuture<StreamInfo> created = new CompletableFuture<>();
        CompletableFuture<StreamInfo> existing = inFlightStreams.putIfAbsent(videoId, created);
        if (existing != null) {
            return existing.get();
        }

        try {
            ensureInit();
            StreamInfo info = StreamInfo.getInfo(
                    ServiceList.YouTube,
                    "https://www.youtube.com/watch?v=" + videoId
            );
            streamCache.put(videoId, new CachedStreamInfo(info, System.currentTimeMillis() + STREAM_CACHE_TTL_MS));
            created.complete(info);
            return info;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        } finally {
            inFlightStreams.remove(videoId, created);
        }
    }

    @Override
    public void load() {
        super.load();
        MusickPlaybackService.setListener(new MusickPlaybackService.PlaybackListener() {
            @Override
            public void onPlaybackUpdate(String status, double positionSec, double durationSec, String errorMessage) {
                JSObject data = new JSObject();
                data.put("status", status);
                data.put("positionSec", positionSec);
                data.put("durationSec", durationSec);
                if (errorMessage != null) {
                    data.put("error", errorMessage);
                }
                notifyListeners("playbackState", data);
            }

            @Override
            public void onTrackEnded() {
                notifyListeners("playbackEnded", new JSObject());
            }

            @Override
            public void onMediaAction(String action) {
                JSObject data = new JSObject();
                data.put("action", action);
                notifyListeners("mediaAction", data);
            }
        });
        ensureServiceStarted();
    }

    private synchronized MusickPlaybackService ensureServiceStarted() {
        MusickPlaybackService svc = MusickPlaybackService.getInstance();
        if (svc != null) return svc;

        Context ctx = getContext();
        if (controllerFuture == null) {
            SessionToken token = new SessionToken(ctx, new ComponentName(ctx, MusickPlaybackService.class));
            controllerFuture = new MediaController.Builder(ctx, token).buildAsync();
        }
        Intent intent = new Intent(ctx, MusickPlaybackService.class);
        ctx.startService(intent);
        for (int i = 0; i < 30; i++) {
            svc = MusickPlaybackService.getInstance();
            if (svc != null) return svc;
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        return MusickPlaybackService.getInstance();
    }

    private static synchronized void ensureInit() {
        if (!initialized) {
            NewPipe.init(NewPipeDownloader.getInstance(), new Localization("id", "ID"));
            initialized = true;
        }
    }

    private static String extractVideoId(String url) {
        if (url == null) return "";
        Matcher m = VID_RX.matcher(url);
        return m.find() ? m.group(1) : "";
    }

    private static JSObject mapStreamItem(StreamInfoItem item) {
        String vid = extractVideoId(item.getUrl());
        JSObject obj = new JSObject();
        obj.put("id", "ytmusic:" + vid);
        obj.put("source", "ytmusic");
        obj.put("sourceId", vid);
        obj.put("title", item.getName() != null ? item.getName() : "Unknown Title");

        JSArray artists = new JSArray();
        JSObject artist = new JSObject();
        artist.put("id", item.getUploaderUrl() != null ? item.getUploaderUrl() : "");
        artist.put("name", item.getUploaderName() != null ? item.getUploaderName() : "Artis Tidak Diketahui");
        artists.put(artist);
        obj.put("artists", artists);

        obj.put("durationSec", Math.max(0, item.getDuration()));
        List<Image> thumbs = item.getThumbnails();
        String coverUrl = (thumbs != null && !thumbs.isEmpty()) ? thumbs.get(thumbs.size() - 1).getUrl() : "";
        if ((coverUrl == null || coverUrl.isEmpty()) && !vid.isEmpty()) {
            coverUrl = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
        }
        obj.put("coverUrl", coverUrl);
        obj.put("isAvailable", true);
        return obj;
    }

    @PluginMethod
    public void search(PluginCall call) {
        String query = call.getString("query", "").trim();
        if (query.isEmpty()) {
            JSObject empty = new JSObject();
            empty.put("query", "");
            empty.put("tracks", new JSArray());
            empty.put("artists", new JSArray());
            empty.put("albums", new JSArray());
            call.resolve(empty);
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                ensureInit();
                SearchExtractor extractor = ServiceList.YouTube.getSearchExtractor(
                        query,
                        Collections.singletonList("music_songs"),
                        ""
                );
                extractor.fetchPage();
                List<InfoItem> items = extractor.getInitialPage().getItems();
                JSArray tracks = new JSArray();
                for (InfoItem item : items) {
                    if (item instanceof StreamInfoItem) {
                        StreamInfoItem s = (StreamInfoItem) item;
                        if (!extractVideoId(s.getUrl()).isEmpty()) {
                            tracks.put(mapStreamItem(s));
                        }
                    }
                    if (tracks.length() >= 25) break;
                }

                JSObject res = new JSObject();
                res.put("query", query);
                res.put("tracks", tracks);
                res.put("artists", new JSArray());
                res.put("albums", new JSArray());
                call.resolve(res);
            } catch (Throwable e) {
                call.reject("Gagal mencari lagu: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void resolveStream(PluginCall call) {
        String videoId = call.getString("videoId", "").trim();
        if (videoId.isEmpty()) {
            call.reject("videoId kosong");
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                StreamInfo info = getOrFetchStreamInfo(videoId);
                List<AudioStream> audioStreams = info.getAudioStreams();
                if (audioStreams == null || audioStreams.isEmpty()) {
                    call.reject("Stream audio tidak ditemukan");
                    return;
                }
                AudioStream best = Collections.max(
                        audioStreams,
                        Comparator.comparingInt(AudioStream::getAverageBitrate)
                );

                JSObject res = new JSObject();
                res.put("url", best.getContent());
                res.put("mimeType", best.getFormat() != null ? best.getFormat().getMimeType() : "audio/mp4");
                res.put("bitrateKbps", best.getAverageBitrate());
                call.resolve(res);
            } catch (Throwable e) {
                call.reject("Gagal memuat stream audio: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void getRelatedTracks(PluginCall call) {
        String videoId = call.getString("videoId", "").trim();
        if (videoId.isEmpty()) {
            JSObject empty = new JSObject();
            empty.put("tracks", new JSArray());
            call.resolve(empty);
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                StreamInfo info = getOrFetchStreamInfo(videoId);
                JSArray tracks = new JSArray();
                if (info.getRelatedItems() != null) {
                    for (InfoItem item : info.getRelatedItems()) {
                        if (item instanceof StreamInfoItem) {
                            StreamInfoItem s = (StreamInfoItem) item;
                            if (!extractVideoId(s.getUrl()).isEmpty()) {
                                tracks.put(mapStreamItem(s));
                            }
                        }
                        if (tracks.length() >= 20) break;
                    }
                }
                JSObject res = new JSObject();
                res.put("tracks", tracks);
                call.resolve(res);
            } catch (Throwable e) {
                JSObject empty = new JSObject();
                empty.put("tracks", new JSArray());
                call.resolve(empty);
            }
        });
    }

    @PluginMethod
    public void playNativeTrack(PluginCall call) {
        String videoId = call.getString("videoId", "").trim();
        String title = call.getString("title", "Musick");
        String artist = call.getString("artist", "");
        String coverUrl = call.getString("coverUrl", "");
        double startSec = call.getDouble("startPositionSec", 0.0);

        if (videoId.isEmpty()) {
            call.reject("videoId kosong");
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                StreamInfo info = getOrFetchStreamInfo(videoId);
                List<AudioStream> audioStreams = info.getAudioStreams();
                if (audioStreams == null || audioStreams.isEmpty()) {
                    call.reject("Stream audio tidak ditemukan");
                    return;
                }
                AudioStream best = Collections.max(
                        audioStreams,
                        Comparator.comparingInt(AudioStream::getAverageBitrate)
                );

                MusickPlaybackService svc = ensureServiceStarted();
                if (svc == null) {
                    call.reject("Layanan pemutar audio belum siap");
                    return;
                }
                svc.playUrl(best.getContent(), title, artist, coverUrl, startSec);

                JSObject res = new JSObject();
                res.put("url", best.getContent());
                res.put("mimeType", best.getFormat() != null ? best.getFormat().getMimeType() : "audio/mp4");
                res.put("bitrateKbps", best.getAverageBitrate());
                call.resolve(res);
            } catch (Throwable e) {
                call.reject("Gagal memutar lagu: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void setNativePlaying(PluginCall call) {
        boolean playing = Boolean.TRUE.equals(call.getBoolean("playing", true));
        MusickPlaybackService svc = ensureServiceStarted();
        if (svc != null) {
            svc.setPlaying(playing);
        }
        call.resolve();
    }

    @PluginMethod
    public void seekNative(PluginCall call) {
        double positionSec = call.getDouble("positionSec", 0.0);
        MusickPlaybackService svc = ensureServiceStarted();
        if (svc != null) {
            svc.seekToSeconds(positionSec);
        }
        call.resolve();
    }

    @PluginMethod
    public void setNavAvailability(PluginCall call) {
        boolean hasNext = Boolean.TRUE.equals(call.getBoolean("hasNext", true));
        boolean hasPrevious = Boolean.TRUE.equals(call.getBoolean("hasPrevious", true));
        MusickPlaybackService svc = MusickPlaybackService.getInstance();
        if (svc != null) {
            svc.setNavAvailability(hasNext, hasPrevious);
        }
        call.resolve();
    }

    @PluginMethod
    public void getPlaybackState(PluginCall call) {
        MusickPlaybackService svc = MusickPlaybackService.getInstance();
        JSObject res = new JSObject();
        if (svc == null) {
            res.put("status", "idle");
            res.put("positionSec", 0.0);
            res.put("durationSec", 0.0);
            call.resolve(res);
            return;
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            res.put("status", svc.getCurrentStatus());
            res.put("positionSec", svc.getCurrentPositionSec());
            res.put("durationSec", svc.getDurationSec());
            call.resolve(res);
        });
    }

    @PluginMethod
    public void fetchLyrics(PluginCall call) {
        String title = call.getString("title", "").trim();
        String artist = call.getString("artist", "").trim();
        int durationSec = call.getInt("durationSec", 0);

        if (title.isEmpty()) {
            JSObject empty = new JSObject();
            empty.put("found", false);
            call.resolve(empty);
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                String cleanTitle = title.replaceAll("\\s*[(\\[](?:feat\\.?|ft\\.?|official|audio|video|lyrics|live|remix)[^)\\]]*[)\\]]", "").trim();
                String url = "https://lrclib.net/api/get?track_name="
                        + URLEncoder.encode(cleanTitle.isEmpty() ? title : cleanTitle, StandardCharsets.UTF_8.name())
                        + "&artist_name="
                        + URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
                        + (durationSec > 0 ? "&duration=" + durationSec : "");

                Request req = new Request.Builder()
                        .url(url)
                        .header("User-Agent", "MusickMobile/1.0 (https://github.com/musick)")
                        .build();

                try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
                    if (res.isSuccessful() && res.body() != null) {
                        JSObject json = new JSObject(res.body().string());
                        JSObject out = new JSObject();
                        out.put("found", true);
                        out.put("syncedLyrics", json.optString("syncedLyrics", ""));
                        out.put("plainLyrics", json.optString("plainLyrics", ""));
                        call.resolve(out);
                        return;
                    }
                }

                // Fallback ke search endpoint jika exact match tidak ketemu
                String searchUrl = "https://lrclib.net/api/search?q="
                        + URLEncoder.encode((cleanTitle.isEmpty() ? title : cleanTitle) + " " + artist, StandardCharsets.UTF_8.name());
                Request searchReq = new Request.Builder()
                        .url(searchUrl)
                        .header("User-Agent", "MusickMobile/1.0 (https://github.com/musick)")
                        .build();

                try (Response res = NewPipeDownloader.getInstance().getClient().newCall(searchReq).execute()) {
                    if (res.isSuccessful() && res.body() != null) {
                        JSArray arr = new JSArray(res.body().string());
                        if (arr.length() > 0) {
                            org.json.JSONObject first = arr.getJSONObject(0);
                            JSObject out = new JSObject();
                            out.put("found", true);
                            out.put("syncedLyrics", first.optString("syncedLyrics", ""));
                            out.put("plainLyrics", first.optString("plainLyrics", ""));
                            call.resolve(out);
                            return;
                        }
                    }
                }

                JSObject empty = new JSObject();
                empty.put("found", false);
                call.resolve(empty);
            } catch (Throwable e) {
                JSObject empty = new JSObject();
                empty.put("found", false);
                call.resolve(empty);
            }
        });
    }
}
