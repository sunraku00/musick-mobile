package com.musick.mobile;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import java.util.HashMap;
import java.util.Map;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class MainActivity extends BridgeActivity {
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(MusickBridgePlugin.class);
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                        this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        1001
                );
            }
        }

        requestBatteryOptimizationExemptionOnce();

        this.bridge.setWebViewClient(new BridgeWebViewClient(this.bridge) {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url != null
                        && "https".equalsIgnoreCase(url.getScheme())
                        && "GET".equalsIgnoreCase(request.getMethod())) {
                    String host = url.getHost() != null ? url.getHost().toLowerCase() : "";
                    if (host.endsWith("googlevideo.com")
                            || host.endsWith("googleusercontent.com")
                            || host.endsWith("ytimg.com")
                            || host.endsWith("ggpht.com")
                            || host.endsWith("gstatic.com")) {
                        WebResourceResponse intercepted = fetchViaOkHttp(request);
                        if (intercepted != null) {
                            return intercepted;
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
    }

    private WebResourceResponse fetchViaOkHttp(WebResourceRequest request) {
        try {
            Request.Builder builder = new Request.Builder()
                    .url(request.getUrl().toString())
                    .header("User-Agent", DEFAULT_UA);

            Map<String, String> reqHeaders = request.getRequestHeaders();
            if (reqHeaders != null) {
                for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
                    String key = entry.getKey();
                    if (key != null && !key.equalsIgnoreCase("User-Agent") && !key.equalsIgnoreCase("Host")) {
                        builder.header(key, entry.getValue());
                    }
                }
            }

            Response res = NewPipeDownloader.getInstance().getClient().newCall(builder.build()).execute();
            ResponseBody body = res.body();
            if (body == null) {
                res.close();
                return null;
            }

            MediaType ct = body.contentType();
            String mimeType = (ct != null) ? (ct.type() + "/" + ct.subtype()) : "application/octet-stream";

            int statusCode = res.code();
            String reasonPhrase = res.message();
            if (reasonPhrase == null || reasonPhrase.trim().isEmpty()) {
                reasonPhrase = (statusCode == 206) ? "Partial Content" : "OK";
            }

            Map<String, String> resHeaders = new HashMap<>();
            for (String name : res.headers().names()) {
                String value = res.header(name);
                if (value != null) {
                    resHeaders.put(name, value);
                }
            }
            resHeaders.put("Access-Control-Allow-Origin", "*");

            return new WebResourceResponse(
                    mimeType,
                    null,
                    statusCode,
                    reasonPhrase,
                    resHeaders,
                    body.byteStream()
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressLint("BatteryLife")
    private void requestBatteryOptimizationExemptionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            SharedPreferences prefs = getSharedPreferences("musick_prefs", MODE_PRIVATE);
            if (prefs.getBoolean("battery_opt_prompted", false)) return;
            prefs.edit().putBoolean("battery_opt_prompted", true).apply();

            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable ignored) {
        }
    }
}
