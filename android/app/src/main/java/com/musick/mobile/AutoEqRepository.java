package com.musick.mobile;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Fetches AutoEQ ParametricEQ profiles from GitHub (ndellagrotte/AutoEq)
 * and persists the active EQ profile in SharedPreferences.
 */
public final class AutoEqRepository {
    private static final String PREFS_NAME = "musick_eq_profiles";
    private static final String KEY_PROFILES = "eq_profiles";
    private static final String KEY_ACTIVE_ID = "active_profile_id";
    private static final String TREE_URL = "https://api.github.com/repos/ndellagrotte/AutoEq/git/trees/master?recursive=1";
    private static final String RAW_BASE = "https://raw.githubusercontent.com/ndellagrotte/AutoEq/master/";
    private static final Pattern PREAMP_RX = Pattern.compile("Preamp:\\s*([-+]?\\d+(?:\\.\\d+)?)\\s*dB", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILTER_RX = Pattern.compile(
            "Filter\\s+\\d+:\\s+ON\\s+(?:PK|LSC|HSC)\\s+Fc\\s+(\\d+(?:\\.\\d+)?)\\s+Hz\\s+Gain\\s+([-+]?\\d+(?:\\.\\d+)?)\\s+dB\\s+Q\\s+(\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE
    );

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    private static volatile List<String> cachedPaths = null;

    private AutoEqRepository() {}

    public static JSONArray searchProfiles(String query) throws Exception {
        List<String> paths = getOrFetchTree();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        JSONArray results = new JSONArray();
        for (String path : paths) {
            if (!q.isEmpty() && !path.toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("path", path);
            String name = path.substring(path.lastIndexOf('/') + 1).replace(" ParametricEQ.txt", "");
            item.put("name", name);
            results.put(item);
            if (results.length() >= 40) break;
        }
        return results;
    }

    private static synchronized List<String> getOrFetchTree() throws Exception {
        if (cachedPaths != null) return cachedPaths;
        Request req = new Request.Builder()
                .url(TREE_URL)
                .header("Accept", "application/vnd.github.v3+json")
                .header("User-Agent", "Musick-Mobile")
                .build();
        try (Response res = CLIENT.newCall(req).execute()) {
            ResponseBody body = res.body();
            if (!res.isSuccessful() || body == null) {
                throw new Exception("AutoEQ tree fetch failed: HTTP " + res.code());
            }
            JSONObject json = new JSONObject(body.string());
            JSONArray tree = json.optJSONArray("tree");
            List<String> list = new ArrayList<>();
            if (tree != null) {
                for (int i = 0; i < tree.length(); i++) {
                    JSONObject node = tree.getJSONObject(i);
                    String path = node.optString("path", "");
                    if (path.endsWith("ParametricEQ.txt")) {
                        list.add(path);
                    }
                }
            }
            cachedPaths = list;
            return list;
        }
    }

    public static JSONObject fetchProfileFromGitHub(String path) throws Exception {
        String encodedPath = encodePathSegments(path);
        Request req = new Request.Builder()
                .url(RAW_BASE + encodedPath)
                .header("User-Agent", "Musick-Mobile")
                .build();
        try (Response res = CLIENT.newCall(req).execute()) {
            ResponseBody body = res.body();
            if (!res.isSuccessful() || body == null) {
                throw new Exception("AutoEQ profile fetch failed: HTTP " + res.code());
            }
            String text = body.string();
            return parseParametricEqText(path, text);
        }
    }

    private static String encodePathSegments(String path) {
        String[] parts = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }

    public static JSONObject parseParametricEqText(String name, String text) throws Exception {
        double preamp = 0.0;
        Matcher pm = PREAMP_RX.matcher(text);
        if (pm.find()) {
            preamp = Double.parseDouble(pm.group(1));
        }
        JSONArray bands = new JSONArray();
        Matcher fm = FILTER_RX.matcher(text);
        while (fm.find()) {
            JSONObject band = new JSONObject();
            band.put("frequency", Double.parseDouble(fm.group(1)));
            band.put("gain", Double.parseDouble(fm.group(2)));
            band.put("q", Double.parseDouble(fm.group(3)));
            bands.put(band);
        }
        JSONObject profile = new JSONObject();
        profile.put("id", name);
        profile.put("name", name.contains("/") ? name.substring(name.lastIndexOf('/') + 1).replace(" ParametricEQ.txt", "") : name);
        profile.put("preamp", preamp);
        profile.put("bands", bands);
        return profile;
    }

    public static void saveActiveProfile(Context ctx, JSONObject profile) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (profile == null) {
            prefs.edit().remove(KEY_ACTIVE_ID).remove(KEY_PROFILES).apply();
        } else {
            prefs.edit()
                    .putString(KEY_ACTIVE_ID, profile.optString("id", "custom"))
                    .putString(KEY_PROFILES, profile.toString())
                    .apply();
        }
    }

    public static JSONObject loadActiveProfile(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_PROFILES, null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            return new JSONObject(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static List<CustomEqualizerAudioProcessor.Band> toProcessorBands(JSONObject profile) {
        List<CustomEqualizerAudioProcessor.Band> list = new ArrayList<>();
        if (profile == null) return list;
        JSONArray arr = profile.optJSONArray("bands");
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject b = arr.optJSONObject(i);
            if (b != null) {
                list.add(new CustomEqualizerAudioProcessor.Band(
                        b.optDouble("frequency", 1000.0),
                        b.optDouble("gain", 0.0),
                        b.optDouble("q", 1.0)
                ));
            }
        }
        return list;
    }
}
