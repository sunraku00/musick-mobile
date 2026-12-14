package com.musick.mobile;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

import androidx.core.content.ContextCompat;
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
import org.schabi.newpipe.extractor.channel.ChannelInfo;
import org.schabi.newpipe.extractor.channel.ChannelInfoItem;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.playlist.PlaylistInfo;
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem;
import org.schabi.newpipe.extractor.search.SearchExtractor;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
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
    private final List<QueueEntry> nativeQueue = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile int nativeIndex = -1;
    private volatile String nativeRepeatMode = "off";
    private ListenableFuture<MediaController> controllerFuture;

    private static final class QueueEntry {
        final String videoId;
        final String title;
        final String artist;
        final String coverUrl;

        QueueEntry(String videoId, String title, String artist, String coverUrl) {
            this.videoId = videoId;
            this.title = title;
            this.artist = artist;
            this.coverUrl = coverUrl;
        }
    }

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
                if (handleNativeAdvance(true)) {
                    return;
                }
                notifyListeners("playbackEnded", new JSObject());
            }

            @Override
            public void onMediaAction(String action) {
                if ("next".equals(action) && handleNativeAdvance(false)) {
                    return;
                }
                if ("previous".equals(action) && handleNativePrevious()) {
                    return;
                }
                JSObject data = new JSObject();
                data.put("action", action);
                notifyListeners("mediaAction", data);
            }
        });
        ensureServiceStarted();
    }

    private boolean handleNativeAdvance(boolean isNaturalEnd) {
        int size = nativeQueue.size();
        if (size == 0) return false;

        int nextIdx;
        if (isNaturalEnd && "one".equals(nativeRepeatMode)) {
            nextIdx = Math.max(0, Math.min(nativeIndex, size - 1));
        } else if (nativeIndex + 1 < size) {
            nextIdx = nativeIndex + 1;
        } else if ("all".equals(nativeRepeatMode)) {
            nextIdx = 0;
        } else {
            return false;
        }
        playQueueIndexNatively(nextIdx);
        return true;
    }

    private boolean handleNativePrevious() {
        int size = nativeQueue.size();
        if (size == 0) return false;
        MusickPlaybackService svc = MusickPlaybackService.getInstance();
        if (svc != null && svc.getCurrentPositionSec() > 3.0) {
            svc.seekToSeconds(0.0);
            return true;
        }
        int prevIdx = nativeIndex > 0 ? nativeIndex - 1 : ("all".equals(nativeRepeatMode) ? size - 1 : 0);
        playQueueIndexNatively(prevIdx);
        return true;
    }

    private void playQueueIndexNatively(int targetIndex) {
        if (targetIndex < 0 || targetIndex >= nativeQueue.size()) return;
        nativeIndex = targetIndex;
        QueueEntry entry = nativeQueue.get(targetIndex);

        JSObject changed = new JSObject();
        changed.put("index", targetIndex);
        notifyListeners("nativeTrackChanged", changed);

        EXECUTOR.execute(() -> {
            android.os.PowerManager.WakeLock wakeLock = null;
            try {
                android.os.PowerManager pm = (android.os.PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "MusickMobile:Transition");
                    wakeLock.acquire(15_000L);
                }
                playEntryNatively(entry, 0.0);
            } catch (Throwable ignored) {
                // Jika gagal di latar belakang, lompat ke lagu berikutnya
                if (nativeIndex == targetIndex && targetIndex + 1 < nativeQueue.size()) {
                    playQueueIndexNatively(targetIndex + 1);
                }
            } finally {
                if (wakeLock != null && wakeLock.isHeld()) {
                    try {
                        wakeLock.release();
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void playEntryNatively(QueueEntry entry, double startSec) throws Exception {
        MusickPlaybackService svc = ensureServiceStarted();
        if (svc == null) throw new IllegalStateException("Layanan pemutar audio belum siap");

        File offlineFile = getOfflineFile(entry.videoId);
        if (offlineFile.exists() && offlineFile.length() > 0) {
            String fileUri = Uri.fromFile(offlineFile).toString();
            svc.playUrl(fileUri, entry.title, entry.artist, entry.coverUrl, startSec);
            return;
        }

        StreamInfo info = getOrFetchStreamInfo(entry.videoId);
        List<AudioStream> audioStreams = info.getAudioStreams();
        if (audioStreams == null || audioStreams.isEmpty()) {
            throw new IllegalStateException("Stream audio tidak ditemukan");
        }
        AudioStream best = Collections.max(
                audioStreams,
                Comparator.comparingInt(AudioStream::getAverageBitrate)
        );
        svc.playUrl(best.getContent(), entry.title, entry.artist, entry.coverUrl, startSec);
        prefetchNextInQueue();
    }

    private void prefetchNextInQueue() {
        int nextIdx = nativeIndex + 1;
        if (nextIdx < 0 || nextIdx >= nativeQueue.size()) return;
        QueueEntry nextEntry = nativeQueue.get(nextIdx);
        if (nextEntry == null || nextEntry.videoId == null || nextEntry.videoId.isEmpty()) return;
        File offlineFile = getOfflineFile(nextEntry.videoId);
        if (offlineFile.exists() && offlineFile.length() > 0) return;

        EXECUTOR.execute(() -> {
            try {
                getOrFetchStreamInfo(nextEntry.videoId);
            } catch (Throwable ignored) {
            }
        });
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
        ContextCompat.startForegroundService(ctx, intent);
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
                CompletableFuture<JSArray> tracksFuture = CompletableFuture.supplyAsync(() -> {
                    JSArray arr = new JSArray();
                    java.util.Set<String> seenVids = new java.util.HashSet<>();
                    String[] filters = new String[] { "music_songs", "music_videos" };
                    for (String contentFilter : filters) {
                        try {
                            SearchExtractor extractor = ServiceList.YouTube.getSearchExtractor(
                                    query,
                                    Collections.singletonList(contentFilter),
                                    ""
                            );
                            extractor.fetchPage();
                            for (InfoItem item : extractor.getInitialPage().getItems()) {
                                if (item instanceof StreamInfoItem) {
                                    StreamInfoItem s = (StreamInfoItem) item;
                                    String vid = extractVideoId(s.getUrl());
                                    if (!vid.isEmpty() && seenVids.add(vid)) {
                                        arr.put(mapStreamItem(s));
                                    }
                                }
                                if (arr.length() >= 30) break;
                            }
                        } catch (Throwable ignored) {}
                        if (arr.length() >= 30) break;
                    }
                    if (arr.length() < 12) {
                        try {
                            SearchExtractor ytExtractor = ServiceList.YouTube.getSearchExtractor(
                                    query,
                                    Collections.singletonList("videos"),
                                    ""
                            );
                            ytExtractor.fetchPage();
                            for (InfoItem item : ytExtractor.getInitialPage().getItems()) {
                                if (item instanceof StreamInfoItem) {
                                    StreamInfoItem s = (StreamInfoItem) item;
                                    String vid = extractVideoId(s.getUrl());
                                    if (!vid.isEmpty() && seenVids.add(vid)) {
                                        arr.put(mapStreamItem(s));
                                    }
                                }
                                if (arr.length() >= 30) break;
                            }
                        } catch (Throwable ignored) {}
                    }
                    return arr;
                }, EXECUTOR);

                CompletableFuture<JSArray> artistsFuture = CompletableFuture.supplyAsync(() -> {
                    JSArray arr = new JSArray();
                    try {
                        SearchExtractor extractor = ServiceList.YouTube.getSearchExtractor(
                                query,
                                Collections.singletonList("music_artists"),
                                ""
                        );
                        extractor.fetchPage();
                        for (InfoItem item : extractor.getInitialPage().getItems()) {
                            if (item instanceof ChannelInfoItem) {
                                ChannelInfoItem c = (ChannelInfoItem) item;
                                JSObject obj = new JSObject();
                                obj.put("id", c.getUrl() != null ? c.getUrl() : "");
                                obj.put("source", "ytmusic");
                                obj.put("sourceId", c.getUrl() != null ? c.getUrl() : "");
                                obj.put("name", c.getName() != null ? c.getName() : "Artis");
                                List<Image> thumbs = c.getThumbnails();
                                String imgUrl = (thumbs != null && !thumbs.isEmpty()) ? thumbs.get(thumbs.size() - 1).getUrl() : "";
                                obj.put("imageUrl", imgUrl);
                                arr.put(obj);
                            }
                            if (arr.length() >= 15) break;
                        }
                    } catch (Throwable ignored) {}
                    return arr;
                }, EXECUTOR);

                CompletableFuture<JSArray> albumsFuture = CompletableFuture.supplyAsync(() -> {
                    JSArray arr = new JSArray();
                    try {
                        SearchExtractor extractor = ServiceList.YouTube.getSearchExtractor(
                                query,
                                Collections.singletonList("music_albums"),
                                ""
                        );
                        extractor.fetchPage();
                        for (InfoItem item : extractor.getInitialPage().getItems()) {
                            if (item instanceof PlaylistInfoItem) {
                                PlaylistInfoItem p = (PlaylistInfoItem) item;
                                JSObject obj = new JSObject();
                                obj.put("id", p.getUrl() != null ? p.getUrl() : "");
                                obj.put("source", "ytmusic");
                                obj.put("sourceId", p.getUrl() != null ? p.getUrl() : "");
                                obj.put("title", p.getName() != null ? p.getName() : "Album");
                                JSArray arts = new JSArray();
                                JSObject art = new JSObject();
                                art.put("id", "");
                                art.put("name", p.getUploaderName() != null ? p.getUploaderName() : "");
                                arts.put(art);
                                obj.put("artists", arts);
                                List<Image> thumbs = p.getThumbnails();
                                String coverUrl = (thumbs != null && !thumbs.isEmpty()) ? thumbs.get(thumbs.size() - 1).getUrl() : "";
                                obj.put("coverUrl", coverUrl);
                                arr.put(obj);
                            }
                            if (arr.length() >= 15) break;
                        }
                    } catch (Throwable ignored) {}
                    return arr;
                }, EXECUTOR);

                JSObject res = new JSObject();
                res.put("query", query);
                res.put("tracks", tracksFuture.get());
                res.put("artists", artistsFuture.get());
                res.put("albums", albumsFuture.get());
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

    private File getOfflineDir() {
        File dir = new File(getContext().getFilesDir(), "offline_audio");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private File getOfflineFile(String videoId) {
        String safeId = videoId.replaceAll("[^a-zA-Z0-9_-]", "");
        return new File(getOfflineDir(), safeId + ".audio");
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
            MusickPlaybackService svc = ensureServiceStarted();
            if (svc != null) {
                svc.setPendingPlay(true);
            }
            try {
                File offlineFile = getOfflineFile(videoId);
                if (offlineFile.exists() && offlineFile.length() > 0) {
                    if (svc == null) {
                        call.reject("Layanan pemutar audio belum siap");
                        return;
                    }
                    String fileUri = Uri.fromFile(offlineFile).toString();
                    svc.playUrl(fileUri, title, artist, coverUrl, startSec);

                    JSObject res = new JSObject();
                    res.put("url", fileUri);
                    res.put("mimeType", "audio/mp4");
                    res.put("bitrateKbps", 0);
                    res.put("fromCache", true);
                    call.resolve(res);
                    return;
                }

                StreamInfo info = getOrFetchStreamInfo(videoId);
                List<AudioStream> audioStreams = info.getAudioStreams();
                if (audioStreams == null || audioStreams.isEmpty()) {
                    if (svc != null) svc.setPendingPlay(false);
                    call.reject("Stream audio tidak ditemukan");
                    return;
                }
                AudioStream best = Collections.max(
                        audioStreams,
                        Comparator.comparingInt(AudioStream::getAverageBitrate)
                );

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
                if (svc != null) svc.setPendingPlay(false);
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
        res.put("currentIndex", nativeIndex);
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
    public void syncQueue(PluginCall call) {
        JSArray arr = call.getArray("queue");
        int currentIdx = call.getInt("currentIndex", -1);
        String repeat = call.getString("repeatMode", "off");

        java.util.List<QueueEntry> nextList = new java.util.ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String vid = item.optString("videoId", "").trim();
                if (vid.isEmpty()) continue;
                nextList.add(new QueueEntry(
                        vid,
                        item.optString("title", "Musick"),
                        item.optString("artist", ""),
                        item.optString("coverUrl", "")
                ));
            }
        }
        nativeQueue.clear();
        nativeQueue.addAll(nextList);
        nativeIndex = currentIdx;
        nativeRepeatMode = repeat != null ? repeat : "off";
        call.resolve();
    }

    @PluginMethod
    public void fetchLyrics(PluginCall call) {
        String videoId = call.getString("videoId", "").trim();
        String title = call.getString("title", "").trim();
        String artist = call.getString("artist", "").trim();
        int durationSec = call.getInt("durationSec", 0);
        JSArray providersArr = call.getArray("providers");

        if (title.isEmpty()) {
            JSObject empty = new JSObject();
            empty.put("found", false);
            call.resolve(empty);
            return;
        }

        List<String> providers = new java.util.ArrayList<>();
        if (providersArr != null && providersArr.length() > 0) {
            for (int i = 0; i < providersArr.length(); i++) {
                String p = providersArr.optString(i, "").trim().toLowerCase();
                if (!p.isEmpty()) providers.add(p);
            }
        }
        if (providers.isEmpty()) {
            providers.add("betterlyrics");
            providers.add("lrclib");
            providers.add("kugou");
            providers.add("paxsenix");
            providers.add("lyricsplus");
            providers.add("zemer");
            providers.add("youtube");
        }

        EXECUTOR.execute(() -> {
            try {
                String rawClean = title.replaceAll("\\s*[(\\[](?:feat\\.?|ft\\.?|official|audio|video|lyrics|live|remix)[^)\\]]*[)\\]]", "").trim();
                String cleanTitle = rawClean.isEmpty() ? title : rawClean;

                for (String provider : providers) {
                    JSObject result = null;
                    try {
                        switch (provider) {
                            case "betterlyrics":
                                result = fetchFromBetterLyrics(cleanTitle, artist);
                                break;
                            case "lrclib":
                                result = fetchFromLrcLib(cleanTitle, artist, durationSec);
                                break;
                            case "lyricsplus":
                                result = fetchFromLyricsPlus(cleanTitle, artist, durationSec);
                                break;
                            case "kugou":
                                result = fetchFromKuGou(cleanTitle, artist, durationSec);
                                break;
                            case "paxsenix":
                                result = fetchFromPaxsenix(cleanTitle, artist);
                                break;
                            case "zemer":
                                result = fetchFromZemer(cleanTitle, artist, durationSec);
                                break;
                            case "youtube":
                                if (!videoId.isEmpty()) {
                                    result = fetchFromYouTubeCaptions(videoId);
                                }
                                break;
                        }
                    } catch (Throwable ignored) {}

                    if (result != null && result.optBoolean("found", false)) {
                        call.resolve(result);
                        return;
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

    private String formatLrcTime(long ms) {
        long clamped = Math.max(0L, ms);
        long mins = clamped / 60000L;
        long secs = (clamped % 60000L) / 1000L;
        long centis = (clamped % 1000L) / 10L;
        return String.format(java.util.Locale.US, "[%02d:%02d.%02d]", mins, secs, centis);
    }

    private long parseTimestampMs(String raw) {
        if (raw == null || raw.isEmpty()) return -1L;
        String s = raw.trim().replace(',', '.');
        if (s.endsWith("s")) {
            try {
                return (long) (Double.parseDouble(s.substring(0, s.length() - 1)) * 1000.0);
            } catch (Throwable ignored) {
                return -1L;
            }
        }
        String[] parts = s.split(":");
        try {
            if (parts.length == 3) {
                double sec = Double.parseDouble(parts[2]);
                return (Long.parseLong(parts[0]) * 3600L + Long.parseLong(parts[1]) * 60L) * 1000L + (long) (sec * 1000.0);
            } else if (parts.length == 2) {
                double sec = Double.parseDouble(parts[1]);
                return Long.parseLong(parts[0]) * 60000L + (long) (sec * 1000.0);
            }
        } catch (Throwable ignored) {}
        return -1L;
    }

    private String ttmlToLrc(String ttml) {
        if (ttml == null || ttml.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        Matcher m = Pattern.compile("<p[^>]*\\bbegin=\"([^\"]+)\"[^>]*>(.*?)</p>", Pattern.DOTALL).matcher(ttml);
        while (m.find()) {
            long ms = parseTimestampMs(m.group(1));
            String text = m.group(2).replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
            if (ms >= 0 && !text.isEmpty()) {
                sb.append(formatLrcTime(ms)).append(text).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private JSObject fetchFromBetterLyrics(String title, String artist) throws Exception {
        String url = "https://lyrics-api.boidu.dev/getLyrics?a="
                + URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
                + "&s="
                + URLEncoder.encode(title, StandardCharsets.UTF_8.name());
        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", "MusickMobile/1.0")
                .build();
        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            String raw = res.body().string();
            if (raw.trim().isEmpty()) return null;
            JSObject json = new JSObject(raw);
            String ttml = json.optString("ttml", "");
            String lrc = !ttml.isEmpty() ? ttmlToLrc(ttml) : json.optString("lrc", "");
            String plain = json.optString("lyrics", "");
            if (lrc.isEmpty() && plain.isEmpty()) return null;
            JSObject out = new JSObject();
            out.put("found", true);
            out.put("syncedLyrics", lrc);
            out.put("plainLyrics", plain);
            out.put("source", "Better Lyrics");
            return out;
        }
    }

    private JSObject fetchFromLrcLib(String title, String artist, int durationSec) throws Exception {
        String url = "https://lrclib.net/api/get?track_name="
                + URLEncoder.encode(title, StandardCharsets.UTF_8.name())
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
                String synced = json.optString("syncedLyrics", "");
                String plain = json.optString("plainLyrics", "");
                if (!synced.isEmpty() || !plain.isEmpty()) {
                    JSObject out = new JSObject();
                    out.put("found", true);
                    out.put("syncedLyrics", synced);
                    out.put("plainLyrics", plain);
                    out.put("source", "LrcLib");
                    return out;
                }
            }
        }

        String searchUrl = "https://lrclib.net/api/search?q="
                + URLEncoder.encode(title + " " + artist, StandardCharsets.UTF_8.name());
        Request searchReq = new Request.Builder()
                .url(searchUrl)
                .header("User-Agent", "MusickMobile/1.0 (https://github.com/musick)")
                .build();

        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(searchReq).execute()) {
            if (res.isSuccessful() && res.body() != null) {
                JSArray arr = new JSArray(res.body().string());
                if (arr.length() > 0) {
                    org.json.JSONObject first = arr.getJSONObject(0);
                    String synced = first.optString("syncedLyrics", "");
                    String plain = first.optString("plainLyrics", "");
                    if (!synced.isEmpty() || !plain.isEmpty()) {
                        JSObject out = new JSObject();
                        out.put("found", true);
                        out.put("syncedLyrics", synced);
                        out.put("plainLyrics", plain);
                        out.put("source", "LrcLib");
                        return out;
                    }
                }
            }
        }
        return null;
    }

    private JSObject fetchFromLyricsPlus(String title, String artist, int durationSec) {
        String[] mirrors = new String[] {
                "https://lyricsplus.binimum.org",
                "https://lyricsplus.atomix.one",
                "https://lyrics-plus-backend.vercel.app"
        };
        for (String base : mirrors) {
            try {
                String url = base + "/v2/lyrics/get?title="
                        + URLEncoder.encode(title, StandardCharsets.UTF_8.name())
                        + "&artist="
                        + URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
                        + (durationSec > 0 ? "&duration=" + durationSec : "");
                Request req = new Request.Builder()
                        .url(url)
                        .header("User-Agent", "MusickMobile/1.0")
                        .build();
                try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
                    if (!res.isSuccessful() || res.body() == null) continue;
                    JSObject json = new JSObject(res.body().string());
                    org.json.JSONArray arr = json.optJSONArray("lyrics");
                    if (arr == null || arr.length() == 0) continue;
                    StringBuilder lrc = new StringBuilder();
                    StringBuilder plain = new StringBuilder();
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject line = arr.optJSONObject(i);
                        if (line == null) continue;
                        String text = line.optString("text", "").trim();
                        if (text.isEmpty()) continue;
                        long timeMs = line.optLong("time", -1L);
                        if (timeMs >= 0) {
                            lrc.append(formatLrcTime(timeMs)).append(text).append('\n');
                        }
                        plain.append(text).append('\n');
                    }
                    if (lrc.length() > 0 || plain.length() > 0) {
                        JSObject out = new JSObject();
                        out.put("found", true);
                        out.put("syncedLyrics", lrc.toString().trim());
                        out.put("plainLyrics", plain.toString().trim());
                        out.put("source", "LyricsPlus");
                        return out;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private JSObject fetchFromKuGou(String title, String artist, int durationSec) throws Exception {
        String keyword = (artist.isEmpty() ? title : artist + " - " + title);
        String searchUrl = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword="
                + URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
                + (durationSec > 0 ? "&duration=" + (durationSec * 1000L) : "");
        Request searchReq = new Request.Builder()
                .url(searchUrl)
                .header("User-Agent", "MusickMobile/1.0")
                .build();

        String id = "";
        String accessKey = "";
        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(searchReq).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            JSObject json = new JSObject(res.body().string());
            org.json.JSONArray candidates = json.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) return null;
            org.json.JSONObject first = candidates.getJSONObject(0);
            id = first.optString("id", "");
            accessKey = first.optString("accesskey", "");
        }
        if (id.isEmpty() || accessKey.isEmpty()) return null;

        String dlUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id="
                + URLEncoder.encode(id, StandardCharsets.UTF_8.name())
                + "&accesskey="
                + URLEncoder.encode(accessKey, StandardCharsets.UTF_8.name())
                + "&fmt=lrc&charset=utf8";
        Request dlReq = new Request.Builder()
                .url(dlUrl)
                .header("User-Agent", "MusickMobile/1.0")
                .build();
        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(dlReq).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            JSObject json = new JSObject(res.body().string());
            String b64 = json.optString("content", "");
            if (b64.isEmpty()) return null;
            byte[] decoded = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            String lrcText = new String(decoded, StandardCharsets.UTF_8).trim();
            if (lrcText.isEmpty()) return null;
            JSObject out = new JSObject();
            out.put("found", true);
            out.put("syncedLyrics", lrcText);
            out.put("plainLyrics", "");
            out.put("source", "KuGou");
            return out;
        }
    }

    private JSObject fetchFromYouTubeCaptions(String videoId) throws Exception {
        StreamInfo info = getOrFetchStreamInfo(videoId);
        List<org.schabi.newpipe.extractor.stream.SubtitlesStream> subs = info.getSubtitles();
        if (subs == null || subs.isEmpty()) return null;

        org.schabi.newpipe.extractor.stream.SubtitlesStream chosen = null;
        for (org.schabi.newpipe.extractor.stream.SubtitlesStream s : subs) {
            if (!s.isAutoGenerated()) {
                chosen = s;
                break;
            }
        }
        if (chosen == null) chosen = subs.get(0);

        String subUrl = chosen.getContent();
        if (subUrl == null || subUrl.isEmpty()) return null;
        Request req = new Request.Builder()
                .url(subUrl)
                .header("User-Agent", "MusickMobile/1.0")
                .build();
        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            String raw = res.body().string();
            String lrc = ttmlToLrc(raw);
            if (lrc.isEmpty()) {
                // Fallback VTT atau teks polos
                StringBuilder vttLrc = new StringBuilder();
                String[] blocks = raw.split("\\r?\\n\\r?\\n");
                for (String block : blocks) {
                    String[] lines = block.split("\\r?\\n");
                    long ms = -1L;
                    StringBuilder txt = new StringBuilder();
                    for (String line : lines) {
                        if (line.contains("-->")) {
                            ms = parseTimestampMs(line.split("-->")[0]);
                        } else if (ms >= 0 && !line.trim().isEmpty()) {
                            txt.append(line.replaceAll("<[^>]+>", "").trim()).append(' ');
                        }
                    }
                    if (ms >= 0 && txt.length() > 0) {
                        vttLrc.append(formatLrcTime(ms)).append(txt.toString().trim()).append('\n');
                    }
                }
                lrc = vttLrc.toString().trim();
            }
            if (lrc.isEmpty()) return null;
            JSObject out = new JSObject();
            out.put("found", true);
            out.put("syncedLyrics", lrc);
            out.put("plainLyrics", "");
            out.put("source", "YouTube Music");
            return out;
        }
    }

    @PluginMethod
    public void getCollectionDetail(PluginCall call) {
        String type = call.getString("type", "album");
        String url = call.getString("url", "").trim();
        if (url.isEmpty()) {
            call.reject("URL kosong");
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                ensureInit();
                JSArray tracks = new JSArray();
                String title = "";
                String subtitle = "";
                String coverUrl = "";

                if ("artist".equalsIgnoreCase(type)) {
                    ChannelInfo channel = ChannelInfo.getInfo(ServiceList.YouTube, url);
                    title = channel.getName() != null ? channel.getName() : "Artis";
                    subtitle = channel.getDescription() != null ? channel.getDescription() : "";
                    List<Image> avatars = channel.getAvatars();
                    if (avatars != null && !avatars.isEmpty()) {
                        coverUrl = avatars.get(avatars.size() - 1).getUrl();
                    }
                    List<ListLinkHandler> tabs = channel.getTabs();
                    if (tabs != null && !tabs.isEmpty()) {
                        ChannelTabInfo tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, tabs.get(0));
                        for (InfoItem item : tabInfo.getRelatedItems()) {
                            if (item instanceof StreamInfoItem) {
                                StreamInfoItem s = (StreamInfoItem) item;
                                if (!extractVideoId(s.getUrl()).isEmpty()) {
                                    tracks.put(mapStreamItem(s));
                                }
                            }
                            if (tracks.length() >= 30) break;
                        }
                    }
                } else {
                    PlaylistInfo playlist = PlaylistInfo.getInfo(ServiceList.YouTube, url);
                    title = playlist.getName() != null ? playlist.getName() : "Album";
                    subtitle = playlist.getUploaderName() != null ? playlist.getUploaderName() : "";
                    List<Image> thumbs = playlist.getThumbnails();
                    if (thumbs != null && !thumbs.isEmpty()) {
                        coverUrl = thumbs.get(thumbs.size() - 1).getUrl();
                    }
                    for (StreamInfoItem s : playlist.getRelatedItems()) {
                        if (!extractVideoId(s.getUrl()).isEmpty()) {
                            tracks.put(mapStreamItem(s));
                        }
                        if (tracks.length() >= 40) break;
                    }
                }

                JSObject res = new JSObject();
                res.put("title", title);
                res.put("subtitle", subtitle);
                res.put("coverUrl", coverUrl);
                res.put("tracks", tracks);
                call.resolve(res);
            } catch (Throwable e) {
                call.reject("Gagal memuat detail: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void downloadTrack(PluginCall call) {
        String videoId = call.getString("videoId", "").trim();
        if (videoId.isEmpty()) {
            call.reject("videoId kosong");
            return;
        }

        EXECUTOR.execute(() -> {
            File target = getOfflineFile(videoId);
            if (target.exists() && target.length() > 0) {
                JSObject res = new JSObject();
                res.put("videoId", videoId);
                res.put("sizeBytes", target.length());
                call.resolve(res);
                return;
            }

            File part = new File(getOfflineDir(), target.getName() + ".part");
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

                Request req = new Request.Builder()
                        .url(best.getContent())
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                        .build();

                try (Response response = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
                    ResponseBody body = response.body();
                    if (!response.isSuccessful() || body == null) {
                        call.reject("Gagal mengunduh audio (" + response.code() + ")");
                        return;
                    }
                    long totalBytes = body.contentLength();
                    long downloadedBytes = 0;
                    long lastEmitMs = 0;
                    try (InputStream in = body.byteStream(); FileOutputStream out = new FileOutputStream(part)) {
                        byte[] buf = new byte[65536];
                        int read;
                        while ((read = in.read(buf)) != -1) {
                            out.write(buf, 0, read);
                            downloadedBytes += read;
                            long now = System.currentTimeMillis();
                            if (now - lastEmitMs >= 150) {
                                lastEmitMs = now;
                                int percent = totalBytes > 0
                                        ? (int) Math.min(99, (downloadedBytes * 100L) / totalBytes)
                                        : -1;
                                JSObject prog = new JSObject();
                                prog.put("videoId", videoId);
                                prog.put("downloadedBytes", downloadedBytes);
                                prog.put("totalBytes", totalBytes);
                                prog.put("percent", percent);
                                notifyListeners("downloadProgress", prog);
                            }
                        }
                    }
                }

                if (target.exists()) {
                    target.delete();
                }
                if (!part.renameTo(target)) {
                    call.reject("Gagal menyimpan file offline");
                    return;
                }

                JSObject res = new JSObject();
                res.put("videoId", videoId);
                res.put("sizeBytes", target.length());
                call.resolve(res);
            } catch (Throwable e) {
                if (part.exists()) part.delete();
                call.reject("Gagal mengunduh lagu: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void deleteOfflineTrack(PluginCall call) {
        String videoId = call.getString("videoId", "").trim();
        if (!videoId.isEmpty()) {
            File target = getOfflineFile(videoId);
            if (target.exists()) {
                target.delete();
            }
        }
        call.resolve();
    }

    @PluginMethod
    public void listOfflineIds(PluginCall call) {
        JSArray ids = new JSArray();
        File[] files = getOfflineDir().listFiles();
        if (files != null) {
            for (File f : files) {
                String name = f.getName();
                if (name.endsWith(".audio") && f.length() > 0) {
                    ids.put(name.substring(0, name.length() - 6));
                }
            }
        }
        JSObject res = new JSObject();
        res.put("videoIds", ids);
        call.resolve(res);
    }

    private JSObject fetchFromPaxsenix(String title, String artist) throws Exception {
        String q = URLEncoder.encode((title + " " + artist).trim(), StandardCharsets.UTF_8.name());
        String searchUrl = "https://lyrics.paxsenix.org/apple-music/search?q=" + q;
        Request req = new Request.Builder().url(searchUrl).header("User-Agent", "Musick-Mobile").build();
        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            org.json.JSONArray arr = new org.json.JSONArray(res.body().string());
            if (arr.length() == 0) return null;
            String id = arr.getJSONObject(0).optString("id", "");
            if (id.isEmpty()) return null;
            Request lrcReq = new Request.Builder()
                    .url("https://lyrics.paxsenix.org/apple-music/lyrics?id=" + URLEncoder.encode(id, StandardCharsets.UTF_8.name()))
                    .header("User-Agent", "Musick-Mobile")
                    .build();
            try (Response lrcRes = NewPipeDownloader.getInstance().getClient().newCall(lrcReq).execute()) {
                if (!lrcRes.isSuccessful() || lrcRes.body() == null) return null;
                org.json.JSONObject obj = new org.json.JSONObject(lrcRes.body().string());
                org.json.JSONArray content = obj.optJSONArray("content");
                if (content == null || content.length() == 0) return null;
                StringBuilder synced = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    org.json.JSONObject line = content.getJSONObject(i);
                    long ms = line.optLong("timestamp", 0);
                    String text = line.optString("text", "").trim();
                    if (!text.isEmpty()) {
                        long min = (ms / 1000) / 60;
                        long sec = (ms / 1000) % 60;
                        long cs = (ms % 1000) / 10;
                        synced.append(String.format(java.util.Locale.US, "[%02d:%02d.%02d]%s\n", min, sec, cs, text));
                    }
                }
                if (synced.length() == 0) return null;
                JSObject out = new JSObject();
                out.put("found", true);
                out.put("syncedLyrics", synced.toString().trim());
                out.put("source", "paxsenix");
                return out;
            }
        }
    }

    private JSObject fetchFromZemer(String title, String artist, int durationSec) throws Exception {
        StringBuilder url = new StringBuilder("https://search.zemer.io/lyrics/resolve?title=")
                .append(URLEncoder.encode(title, StandardCharsets.UTF_8.name()))
                .append("&artist=").append(URLEncoder.encode(artist, StandardCharsets.UTF_8.name()));
        if (durationSec > 0) url.append("&duration=").append(durationSec);
        Request req = new Request.Builder().url(url.toString()).header("User-Agent", "Musick-Mobile").build();
        try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            org.json.JSONObject obj = new org.json.JSONObject(res.body().string());
            String lrc = obj.optString("syncedLyrics", obj.optString("lrc", "")).trim();
            String plain = obj.optString("plainLyrics", obj.optString("lyrics", "")).trim();
            if (lrc.isEmpty() && plain.isEmpty()) return null;
            JSObject out = new JSObject();
            out.put("found", true);
            if (!lrc.isEmpty()) out.put("syncedLyrics", lrc);
            if (!plain.isEmpty()) out.put("plainLyrics", plain);
            out.put("source", "zemer");
            return out;
        }
    }

    @PluginMethod
    public void translateLyrics(PluginCall call) {
        String provider = call.getString("provider", "OpenRouter");
        String text = call.getString("text", "");
        String targetLanguage = call.getString("targetLanguage", "id");
        String apiKey = call.getString("apiKey", "");
        String baseUrl = call.getString("baseUrl", "");
        String model = call.getString("model", "");
        String formality = call.getString("formality", "default");
        String customSystemPrompt = call.getString("customSystemPrompt", "");
        int maxRetries = call.getInt("maxRetries", 2);

        EXECUTOR.execute(() -> {
            try {
                String translated = LyricsTranslator.translate(
                        provider, text, targetLanguage, apiKey, baseUrl, model, formality, customSystemPrompt, maxRetries
                );
                JSObject out = new JSObject();
                out.put("translatedText", translated);
                call.resolve(out);
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        });
    }

    @PluginMethod
    public void searchAutoEq(PluginCall call) {
        String query = call.getString("query", "");
        EXECUTOR.execute(() -> {
            try {
                org.json.JSONArray arr = AutoEqRepository.searchProfiles(query);
                JSObject out = new JSObject();
                out.put("profiles", new JSArray(arr.toString()));
                call.resolve(out);
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        });
    }

    @PluginMethod
    public void applyAutoEqProfile(PluginCall call) {
        String path = call.getString("path", "").trim();
        if (path.isEmpty()) {
            call.reject("path is required");
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                org.json.JSONObject profile = AutoEqRepository.fetchProfileFromGitHub(path);
                AutoEqRepository.saveActiveProfile(getContext(), profile);
                MusickPlaybackService svc = ensureServiceStarted();
                if (svc != null) {
                    svc.setEqProfile(true, profile.optDouble("preamp", 0.0), AutoEqRepository.toProcessorBands(profile));
                }
                JSObject out = new JSObject();
                out.put("profile", new JSObject(profile.toString()));
                call.resolve(out);
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        });
    }

    @PluginMethod
    public void clearEqProfile(PluginCall call) {
        AutoEqRepository.saveActiveProfile(getContext(), null);
        MusickPlaybackService svc = MusickPlaybackService.getInstance();
        if (svc != null) {
            svc.setEqProfile(false, 0.0, Collections.emptyList());
        }
        call.resolve();
    }

    @PluginMethod
    public void getEqState(PluginCall call) {
        org.json.JSONObject active = AutoEqRepository.loadActiveProfile(getContext());
        JSObject out = new JSObject();
        out.put("enabled", active != null);
        if (active != null) {
            try {
                out.put("profile", new JSObject(active.toString()));
            } catch (Exception ignored) {}
        }
        call.resolve(out);
    }

    @PluginMethod
    public void setLastFmConfig(PluginCall call) {
        String apiKey = call.getString("apiKey", "");
        String apiSecret = call.getString("apiSecret", "");
        String sessionKey = call.getString("sessionKey", "");
        boolean enabled = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        boolean useNowPlaying = Boolean.TRUE.equals(call.getBoolean("useNowPlaying", true));
        LastFmClient.saveConfig(getContext(), apiKey, apiSecret, sessionKey, enabled, useNowPlaying);
        call.resolve();
    }

    @PluginMethod
    public void authenticateLastFm(PluginCall call) {
        String apiKey = call.getString("apiKey", "");
        String apiSecret = call.getString("apiSecret", "");
        String username = call.getString("username", "");
        String password = call.getString("password", "");
        EXECUTOR.execute(() -> {
            try {
                String sessionKey = LastFmClient.authenticateMobileSession(apiKey, apiSecret, username, password);
                LastFmClient.saveConfig(getContext(), apiKey, apiSecret, sessionKey, true, true);
                JSObject out = new JSObject();
                out.put("sessionKey", sessionKey);
                call.resolve(out);
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        });
    }

    @PluginMethod
    public void setDiscordConfig(PluginCall call) {
        String token = call.getString("token", "");
        boolean enabled = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        DiscordRpcManager.saveConfig(getContext(), token, enabled);
        call.resolve();
    }

    @PluginMethod
    public void recognizeMusic(PluginCall call) {
        int durationSec = call.getInt("durationSec", 5);
        EXECUTOR.execute(() -> {
            try {
                org.json.JSONObject result = ShazamRecognizer.recognizeFromMic(getContext(), durationSec);
                call.resolve(new JSObject(result.toString()));
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        });
    }

    @PluginMethod
    public void checkForUpdate(PluginCall call) {
        String repo = call.getString("repo", "MetrolistGroup/Metrolist").trim();
        EXECUTOR.execute(() -> {
            try {
                Request req = new Request.Builder()
                        .url("https://api.github.com/repos/" + repo + "/releases/latest")
                        .header("Accept", "application/vnd.github.v3+json")
                        .header("User-Agent", "Musick-Mobile")
                        .build();
                try (Response res = NewPipeDownloader.getInstance().getClient().newCall(req).execute()) {
                    if (!res.isSuccessful() || res.body() == null) {
                        call.reject("HTTP " + res.code());
                        return;
                    }
                    org.json.JSONObject json = new org.json.JSONObject(res.body().string());
                    JSObject out = new JSObject();
                    out.put("tagName", json.optString("tag_name", ""));
                    out.put("name", json.optString("name", ""));
                    out.put("htmlUrl", json.optString("html_url", ""));
                    out.put("body", json.optString("body", ""));
                    call.resolve(out);
                }
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        });
    }
}
