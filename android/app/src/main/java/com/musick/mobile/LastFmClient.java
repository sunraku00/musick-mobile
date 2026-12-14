package com.musick.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Last.fm API client and background ScrobbleManager (Now Playing + delayed scrobble).
 */
public final class LastFmClient {
    private static final String ENDPOINT = "https://ws.audioscrobbler.com/2.0/";
    private static final String PREFS_NAME = "musick_lastfm";
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor();

    private static volatile String apiKey = "";
    private static volatile String apiSecret = "";
    private static volatile String sessionKey = "";
    private static volatile boolean enabled = false;
    private static volatile boolean useNowPlaying = true;
    private static volatile int minSongDurationSec = 30;
    private static volatile double scrobbleDelayPercent = 0.5;
    private static volatile int scrobbleDelaySeconds = 240;
    private static volatile ScheduledFuture<?> pendingScrobble;

    private LastFmClient() {}

    public static void loadConfig(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        apiKey = p.getString("apiKey", "");
        apiSecret = p.getString("apiSecret", "");
        sessionKey = p.getString("sessionKey", "");
        enabled = p.getBoolean("enabled", false);
        useNowPlaying = p.getBoolean("useNowPlaying", true);
    }

    public static void saveConfig(Context ctx, String key, String secret, String session, boolean isEnabled, boolean nowPlaying) {
        apiKey = key != null ? key.trim() : "";
        apiSecret = secret != null ? secret.trim() : "";
        sessionKey = session != null ? session.trim() : "";
        enabled = isEnabled;
        useNowPlaying = nowPlaying;
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("apiKey", apiKey)
                .putString("apiSecret", apiSecret)
                .putString("sessionKey", sessionKey)
                .putBoolean("enabled", enabled)
                .putBoolean("useNowPlaying", useNowPlaying)
                .apply();
    }

    public static String authenticateMobileSession(String key, String secret, String username, String password) throws Exception {
        TreeMap<String, String> params = new TreeMap<>();
        params.put("method", "auth.getMobileSession");
        params.put("username", username);
        params.put("password", password);
        params.put("api_key", key);
        JSONObject res = postSigned(params, secret);
        JSONObject session = res.optJSONObject("session");
        if (session == null || !session.has("key")) {
            throw new Exception("Last.fm authentication failed: " + res.toString());
        }
        return session.getString("key");
    }

    public static void onSongStart(String title, String artist, long durationMs) {
        ScheduledFuture<?> prev = pendingScrobble;
        if (prev != null) {
            prev.cancel(false);
            pendingScrobble = null;
        }
        if (!enabled || apiKey.isEmpty() || apiSecret.isEmpty() || sessionKey.isEmpty()) return;
        if (title == null || title.isEmpty() || artist == null || artist.isEmpty()) return;

        final long startedAtSec = System.currentTimeMillis() / 1000L;
        if (useNowPlaying) {
            SCHEDULER.execute(() -> {
                try {
                    updateNowPlaying(title, artist, (int) (durationMs / 1000L));
                } catch (Throwable ignored) {}
            });
        }

        int durationSec = (int) (durationMs / 1000L);
        if (durationSec > minSongDurationSec || durationSec <= 0) {
            long delayMs = durationSec > 0
                    ? Math.min((long) (durationSec * 1000L * scrobbleDelayPercent), scrobbleDelaySeconds * 1000L)
                    : 30_000L;
            pendingScrobble = SCHEDULER.schedule(() -> {
                try {
                    scrobble(title, artist, startedAtSec);
                } catch (Throwable ignored) {}
            }, Math.max(5_000L, delayMs), TimeUnit.MILLISECONDS);
        }
    }

    private static void updateNowPlaying(String track, String artist, int durationSec) throws Exception {
        TreeMap<String, String> params = new TreeMap<>();
        params.put("method", "track.updateNowPlaying");
        params.put("track", track);
        params.put("artist", artist);
        if (durationSec > 0) params.put("duration", String.valueOf(durationSec));
        params.put("api_key", apiKey);
        params.put("sk", sessionKey);
        postSigned(params, apiSecret);
    }

    private static void scrobble(String track, String artist, long timestampSec) throws Exception {
        TreeMap<String, String> params = new TreeMap<>();
        params.put("method", "track.scrobble");
        params.put("track", track);
        params.put("artist", artist);
        params.put("timestamp", String.valueOf(timestampSec));
        params.put("api_key", apiKey);
        params.put("sk", sessionKey);
        postSigned(params, apiSecret);
    }

    private static JSONObject postSigned(TreeMap<String, String> params, String secret) throws Exception {
        StringBuilder sigBuilder = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            sigBuilder.append(e.getKey()).append(e.getValue());
        }
        sigBuilder.append(secret);
        String apiSig = md5Hex(sigBuilder.toString());

        FormBody.Builder form = new FormBody.Builder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            form.add(e.getKey(), e.getValue());
        }
        form.add("api_sig", apiSig);
        form.add("format", "json");

        Request req = new Request.Builder()
                .url(ENDPOINT)
                .post(form.build())
                .build();
        try (Response res = CLIENT.newCall(req).execute()) {
            ResponseBody body = res.body();
            String text = body != null ? body.string() : "{}";
            return new JSONObject(text);
        }
    }

    private static String md5Hex(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            hex.append(String.format("%02x", b & 0xff));
        }
        return hex.toString();
    }
}
