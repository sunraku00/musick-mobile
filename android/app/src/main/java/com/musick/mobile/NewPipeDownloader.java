package com.musick.mobile;

import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import okhttp3.dnsoverhttps.DnsOverHttps;

public class NewPipeDownloader extends Downloader {
    private static volatile NewPipeDownloader instance;
    private static final long DNS_CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final long SYSTEM_DNS_COOLDOWN_MS = 2 * 60 * 1000L;
    private final OkHttpClient client;
    private final ConcurrentHashMap<String, CachedDns> dnsCache = new ConcurrentHashMap<>();
    private final ExecutorService dnsExecutor = Executors.newCachedThreadPool();
    private volatile long systemDnsBlockedUntilMs = 0L;

    private static final class CachedDns {
        final List<InetAddress> addresses;
        final long expiresAtMs;

        CachedDns(List<InetAddress> addresses, long expiresAtMs) {
            this.addresses = addresses;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private NewPipeDownloader() {
        OkHttpClient bootstrapClient = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build();

        DnsOverHttps cloudflareDoh = new DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url(HttpUrl.get("https://1.1.1.1/dns-query"))
                .bootstrapDnsHosts(
                        getInetByAddress("1.1.1.1"),
                        getInetByAddress("1.0.0.1")
                )
                .build();

        DnsOverHttps googleDoh = new DnsOverHttps.Builder()
                .client(bootstrapClient)
                .url(HttpUrl.get("https://dns.google/dns-query"))
                .bootstrapDnsHosts(
                        getInetByAddress("8.8.8.8"),
                        getInetByAddress("8.8.4.4")
                )
                .build();

        Dns resilientDns = hostname -> {
            long now = System.currentTimeMillis();
            CachedDns cached = dnsCache.get(hostname);
            if (cached != null && now < cached.expiresAtMs && !cached.addresses.isEmpty()) {
                return cached.addresses;
            }

            List<InetAddress> resolved = null;
            if (now >= systemDnsBlockedUntilMs) {
                try {
                    Future<List<InetAddress>> f = dnsExecutor.submit(() -> Dns.SYSTEM.lookup(hostname));
                    resolved = f.get(700, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    systemDnsBlockedUntilMs = System.currentTimeMillis() + SYSTEM_DNS_COOLDOWN_MS;
                }
            }

            if (resolved == null || resolved.isEmpty()) {
                try {
                    resolved = cloudflareDoh.lookup(hostname);
                } catch (UnknownHostException cfError) {
                    resolved = googleDoh.lookup(hostname);
                }
            }

            if (resolved != null && !resolved.isEmpty()) {
                dnsCache.put(hostname, new CachedDns(resolved, System.currentTimeMillis() + DNS_CACHE_TTL_MS));
            }
            return resolved;
        };

        this.client = new OkHttpClient.Builder()
                .dns(resilientDns)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build();
    }

    private static InetAddress getInetByAddress(String ip) {
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Invalid bootstrap IP: " + ip, e);
        }
    }

    public static NewPipeDownloader getInstance() {
        if (instance == null) {
            synchronized (NewPipeDownloader.class) {
                if (instance == null) {
                    instance = new NewPipeDownloader();
                }
            }
        }
        return instance;
    }

    public OkHttpClient getClient() {
        return client;
    }

    @Override
    public Response execute(Request request) throws IOException, ReCaptchaException {
        String httpMethod = request.httpMethod();
        String url = request.url();
        Map<String, List<String>> headers = request.headers();
        byte[] dataToSend = request.dataToSend();

        RequestBody body = null;
        if (dataToSend != null) {
            body = RequestBody.create(dataToSend);
        } else if ("POST".equalsIgnoreCase(httpMethod) || "PUT".equalsIgnoreCase(httpMethod)) {
            body = RequestBody.create(new byte[0]);
        }

        okhttp3.Request.Builder builder = new okhttp3.Request.Builder()
                .method(httpMethod, body)
                .url(url)
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36");

        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            for (String value : entry.getValue()) {
                builder.addHeader(key, value);
            }
        }

        try (okhttp3.Response res = client.newCall(builder.build()).execute()) {
            if (res.code() == 429) {
                throw new ReCaptchaException("reCaptcha Challenge requested", url);
            }
            ResponseBody resBody = res.body();
            String bodyStr = resBody != null ? resBody.string() : "";
            return new Response(
                    res.code(),
                    res.message(),
                    res.headers().toMultimap(),
                    bodyStr,
                    res.request().url().toString()
            );
        }
    }
}
