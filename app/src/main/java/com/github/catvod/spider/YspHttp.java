package com.github.catvod.spider;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 央视频回源 HTTP 层，移植自 ysp 的 AndroidHttp.kt：
 * cctv.cn/cctv.com 强制 HTTP/1.1 + IPv4-only（H2/IPv6 全线 403），
 * GET 403 时换 IPv4 节点（最多 4 个，记住好 IP），普通路径 IOException 立即重试一次。
 * 全程共用一个连接池 keep-alive、限并发，避免裸请求被判异常流量。
 */
class YspHttp {

    static class Result {
        final int code;
        final byte[] body;
        final String finalUrl;
        final Map<String, String> headers;

        Result(int code, byte[] body, String finalUrl, Map<String, String> headers) {
            this.code = code;
            this.body = body;
            this.finalUrl = finalUrl;
            this.headers = headers;
        }

        String text() {
            return new String(body, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static final ConnectionPool POOL = new ConnectionPool(8, 5, TimeUnit.MINUTES);
    private static final Dispatcher DISPATCHER = new Dispatcher();
    private static final ConcurrentHashMap<String, String> GOOD_IP = new ConcurrentHashMap<>();
    private static final int MAX_FAILOVER_IPS = 4;

    static {
        DISPATCHER.setMaxRequests(16);
        DISPATCHER.setMaxRequestsPerHost(6);
    }

    private static final Dns IPV4_DNS = new Dns() {
        @Override
        public List<InetAddress> lookup(String hostname) throws UnknownHostException {
            List<InetAddress> all = Dns.SYSTEM.lookup(hostname);
            List<InetAddress> v4 = new ArrayList<>();
            for (InetAddress addr : all) if (addr instanceof Inet4Address) v4.add(addr);
            return v4.isEmpty() ? all : v4;
        }
    };

    private static OkHttpClient client(boolean cctv, long timeoutMs, final String pinnedIp) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectionPool(POOL)
                .dispatcher(DISPATCHER)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(Math.max(1000, timeoutMs), TimeUnit.MILLISECONDS)
                .writeTimeout(Math.max(1000, timeoutMs), TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true);
        if (cctv) {
            builder.protocols(Collections.singletonList(Protocol.HTTP_1_1));
            if (pinnedIp != null) {
                builder.dns(new Dns() {
                    @Override
                    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
                        return Collections.singletonList(InetAddress.getByName(pinnedIp));
                    }
                });
            } else {
                builder.dns(IPV4_DNS);
            }
        }
        return builder.build();
    }

    static boolean isCctv(String url) {
        return url != null && (url.contains("cctv.cn") || url.contains("cctv.com"));
    }

    static Result get(String url, Map<String, String> headers, long timeoutMs) throws IOException {
        if (isCctv(url)) {
            String host = hostOf(url);
            List<String> ips = ipv4List(host);
            if (ips.size() > 1) return getWithFailover(url, headers, timeoutMs, host, ips);
        }
        try {
            return execute(url, headers, null, null, timeoutMs, null);
        } catch (IOException e) {
            return execute(url, headers, null, null, timeoutMs, null);
        }
    }

    static Result post(String url, String body, String contentType, Map<String, String> headers, long timeoutMs) throws IOException {
        try {
            return execute(url, headers, body, contentType, timeoutMs, null);
        } catch (IOException e) {
            return execute(url, headers, body, contentType, timeoutMs, null);
        }
    }

    private static Result getWithFailover(String url, Map<String, String> headers, long timeoutMs, String host, List<String> ips) throws IOException {
        List<String> ordered = new ArrayList<>();
        String good = GOOD_IP.get(host);
        if (good != null && ips.contains(good)) ordered.add(good);
        for (String ip : ips) if (!ordered.contains(ip)) ordered.add(ip);
        if (ordered.size() > MAX_FAILOVER_IPS) ordered = ordered.subList(0, MAX_FAILOVER_IPS);
        Result last403 = null;
        IOException lastError = null;
        for (String ip : ordered) {
            try {
                Result result = execute(url, headers, null, null, timeoutMs, ip);
                if (result.code != 403) {
                    GOOD_IP.put(host, ip);
                    return result;
                }
                last403 = result;
            } catch (IOException e) {
                lastError = e;
            }
        }
        if (last403 != null) return last403;
        if (lastError != null) throw lastError;
        throw new IOException("no ip tried for " + host);
    }

    private static Result execute(String url, Map<String, String> headers, String body, String contentType, long timeoutMs, String pinnedIp) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String name = entry.getKey().toLowerCase(Locale.US);
                if (name.equals("host") || name.equals("connection") || name.equals("content-length")
                        || name.equals("expect") || name.equals("upgrade") || name.equals("transfer-encoding")) continue;
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        if (body != null) {
            builder.post(RequestBody.create(MediaType.parse(contentType), body));
        }
        try (Response response = client(isCctv(url), timeoutMs, pinnedIp).newCall(builder.build()).execute()) {
            byte[] bytes = response.body() != null ? response.body().bytes() : new byte[0];
            Map<String, String> respHeaders = new HashMap<>();
            for (String name : response.headers().names()) {
                respHeaders.put(name.toLowerCase(Locale.US), response.header(name));
            }
            return new Result(response.code(), bytes, response.request().url().toString(), respHeaders);
        }
    }

    private static List<String> ipv4List(String host) {
        if (host == null) return Collections.emptyList();
        try {
            List<String> ips = new ArrayList<>();
            for (InetAddress addr : Dns.SYSTEM.lookup(host)) {
                if (addr instanceof Inet4Address) ips.add(addr.getHostAddress());
            }
            return ips;
        } catch (UnknownHostException e) {
            return Collections.emptyList();
        }
    }

    static String hostOf(String url) {
        try {
            return new java.net.URL(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }
}
