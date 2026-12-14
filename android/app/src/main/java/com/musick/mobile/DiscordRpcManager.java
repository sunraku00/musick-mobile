package com.musick.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * Lightweight Discord Gateway RPC client (identify, heartbeat, Listening presence).
 */
public final class DiscordRpcManager {
    private static final String GATEWAY_URL = "wss://gateway.discord.gg/?v=10&encoding=json";
    private static final String PREFS_NAME = "musick_discord";
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build();
    private static final ScheduledExecutorService HEARTBEAT_EXEC = Executors.newSingleThreadScheduledExecutor();

    private static volatile String userToken = "";
    private static volatile boolean enabled = false;
    private static volatile WebSocket webSocket;
    private static volatile ScheduledFuture<?> heartbeatTask;
    private static volatile int lastSeq = -1;
    private static volatile String lastTitle = "";
    private static volatile String lastArtist = "";
    private static volatile boolean lastPlaying = false;

    private DiscordRpcManager() {}

    public static void loadConfig(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        userToken = p.getString("token", "");
        enabled = p.getBoolean("enabled", false);
        if (enabled && !userToken.isEmpty()) {
            connect();
        }
    }

    public static void saveConfig(Context ctx, String token, boolean isEnabled) {
        userToken = token != null ? token.trim() : "";
        enabled = isEnabled;
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("token", userToken)
                .putBoolean("enabled", enabled)
                .apply();
        if (enabled && !userToken.isEmpty()) {
            connect();
        } else {
            disconnect();
        }
    }

    public static synchronized void connect() {
        if (!enabled || userToken.isEmpty()) return;
        if (webSocket != null) return;

        Request req = new Request.Builder().url(GATEWAY_URL).build();
        webSocket = CLIENT.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onMessage(WebSocket ws, String text) {
                try {
                    JSONObject msg = new JSONObject(text);
                    if (!msg.isNull("s")) {
                        lastSeq = msg.optInt("s", lastSeq);
                    }
                    int op = msg.optInt("op", -1);
                    if (op == 10) {
                        long interval = msg.getJSONObject("d").optLong("heartbeat_interval", 41250L);
                        startHeartbeat(ws, interval);
                        sendIdentify(ws);
                    }
                } catch (Throwable ignored) {}
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                cleanupSocket();
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                cleanupSocket();
            }
        });
    }

    public static synchronized void disconnect() {
        cleanupSocket();
    }

    private static synchronized void cleanupSocket() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
            heartbeatTask = null;
        }
        if (webSocket != null) {
            try {
                webSocket.close(1000, "closed");
            } catch (Throwable ignored) {}
            webSocket = null;
        }
    }

    private static void startHeartbeat(WebSocket ws, long intervalMs) {
        if (heartbeatTask != null) heartbeatTask.cancel(false);
        heartbeatTask = HEARTBEAT_EXEC.scheduleAtFixedRate(() -> {
            try {
                JSONObject hb = new JSONObject();
                hb.put("op", 1);
                hb.put("d", lastSeq >= 0 ? lastSeq : JSONObject.NULL);
                ws.send(hb.toString());
            } catch (Throwable ignored) {}
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private static void sendIdentify(WebSocket ws) throws Exception {
        JSONObject props = new JSONObject()
                .put("os", "Android")
                .put("browser", "Musick")
                .put("device", "Musick");
        JSONObject d = new JSONObject()
                .put("token", userToken)
                .put("intents", 0)
                .put("properties", props);
        ws.send(new JSONObject().put("op", 2).put("d", d).toString());
        if (lastPlaying && !lastTitle.isEmpty()) {
            updatePresence(lastTitle, lastArtist, true);
        }
    }

    public static void updatePresence(String title, String artist, boolean isPlaying) {
        lastTitle = title != null ? title : "";
        lastArtist = artist != null ? artist : "";
        lastPlaying = isPlaying;

        WebSocket ws = webSocket;
        if (!enabled || userToken.isEmpty()) return;
        if (ws == null) {
            connect();
            return;
        }
        try {
            JSONArray activities = new JSONArray();
            if (isPlaying && !lastTitle.isEmpty()) {
                JSONObject act = new JSONObject()
                        .put("name", "Musick")
                        .put("type", 2) // Listening
                        .put("details", lastTitle)
                        .put("state", lastArtist.isEmpty() ? "Unknown Artist" : lastArtist);
                activities.put(act);
            }
            JSONObject d = new JSONObject()
                    .put("since", JSONObject.NULL)
                    .put("activities", activities)
                    .put("status", "online")
                    .put("afk", false);
            ws.send(new JSONObject().put("op", 3).put("d", d).toString());
        } catch (Throwable ignored) {}
    }
}
