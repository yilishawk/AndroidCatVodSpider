package com.github.catvod.spider;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.github.catvod.crawler.SpiderDebug;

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

    /**
     * 壳子运行时 OkHttp 是新版（5.x），Dns 接口多了 newCall(Dns.Request)，
     * jar 按 3.12 编译的匿名 Dns 实现缺该方法，调用即 AbstractMethodError。
     * 因此不直接 implements Dns，改用动态代理在运行时实现整个接口：
     * lookup 走 IPv4 过滤/钉 IP，newCall 构造 Dns.Call 代理，
     * enqueue 时把过滤后的地址以 Dns.Record.IpAddress 列表回调 onRecords。
     * URL 保持域名，TLS SNI/证书校验/连接池键都不受影响。
     * 反射构造失败时回退委托 Dns.SYSTEM 的 newCall（不滤 IPv6，至少能播）。
     */
    private static final Dns IPV4_DNS = ipv4Dns(null);

    private static Dns ipv4Dns(final String pinnedIp) {
        return (Dns) Proxy.newProxyInstance(Dns.class.getClassLoader(),
                new Class<?>[]{Dns.class}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if (name.equals("lookup")) return resolve((String) args[0], pinnedIp);
                        if (name.equals("newCall")) return dnsCall(args[0], pinnedIp);
                        if (name.equals("toString")) return "YspIpv4Dns(pinned=" + pinnedIp + ")";
                        if (name.equals("hashCode")) return System.identityHashCode(proxy);
                        if (name.equals("equals")) return proxy == args[0];
                        // 未来接口再加方法：委托系统实现，拿不到就明确抛错
                        try {
                            return method.invoke(Dns.SYSTEM, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                });
    }

    private static List<InetAddress> resolve(String hostname, String pinnedIp) throws UnknownHostException {
        if (pinnedIp != null) return Collections.singletonList(InetAddress.getByName(pinnedIp));
        List<InetAddress> all = Dns.SYSTEM.lookup(hostname);
        List<InetAddress> v4 = new ArrayList<>();
        for (InetAddress addr : all) if (addr instanceof Inet4Address) v4.add(addr);
        return v4.isEmpty() ? all : v4;
    }

    private static Object dnsCall(final Object request, final String pinnedIp) {
        final String hostname = requestHostname(request);
        final AtomicBoolean canceled = new AtomicBoolean(false);
        Class<?> callClass;
        try {
            callClass = Class.forName("okhttp3.Dns$Call");
        } catch (Throwable e) {
            // 旧版 OkHttp 没有 Dns.Call，newCall 不会被调用到这里
            throw new UnsupportedOperationException("Dns.Call not present", e);
        }
        if (!callClass.isInterface()) {
            // Dns.Call 若为抽象类则无法动态代理，委托系统实现（不滤 IPv6）
            try {
                SpiderDebug.log("[YSP] dns Call not interface, delegate system host=" + hostname);
                return Dns.SYSTEM.getClass().getMethod("newCall", request.getClass())
                        .invoke(Dns.SYSTEM, request);
            } catch (Exception e) {
                throw new UnsupportedOperationException("Dns.Call delegate failed", e);
            }
        }
        final Object[] self = new Object[1];
        Object call = Proxy.newProxyInstance(callClass.getClassLoader(),
                new Class<?>[]{callClass}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if (name.equals("cancel")) {
                            canceled.set(true);
                            return null;
                        }
                        if (name.equals("isCanceled")) return canceled.get();
                        if (name.equals("enqueue")) {
                            enqueueDns(self[0], args[0], request, hostname, pinnedIp, canceled);
                            return null;
                        }
                        if (name.equals("toString")) return "YspDnsCall(" + hostname + ")";
                        if (name.equals("hashCode")) return System.identityHashCode(proxy);
                        if (name.equals("equals")) return proxy == args[0];
                        throw new UnsupportedOperationException("Dns.Call." + name);
                    }
                });
        self[0] = call;
        return call;
    }

    private static void enqueueDns(Object call, Object callback, Object request,
                                   String hostname, String pinnedIp, AtomicBoolean canceled) {
        try {
            List<InetAddress> addresses = resolve(hostname, pinnedIp);
            Class<?> ipRecord = Class.forName("okhttp3.Dns$Record$IpAddress");
            List<Object> records = new ArrayList<>();
            for (InetAddress addr : addresses) {
                records.add(ipRecord.getConstructor(String.class, InetAddress.class)
                        .newInstance(hostname, addr));
            }
            if (canceled.get()) return;
            invokeCallback(callback, "onRecords", call, Boolean.TRUE, records);
        } catch (Throwable e) {
            SpiderDebug.log("[YSP] dns newCall fallback host=" + hostname + " err=" + e);
            // 回退：委托系统 Dns 的 newCall（未过滤 IPv6）
            try {
                Method newCall = Dns.SYSTEM.getClass().getMethod("newCall", request.getClass());
                Object systemCall = newCall.invoke(Dns.SYSTEM, request);
                Method enqueue = systemCall.getClass().getMethod("enqueue", callback.getClass().getInterfaces()[0]);
                enqueue.invoke(systemCall, callback);
            } catch (Throwable fallbackError) {
                try {
                    IOException io = e instanceof IOException ? (IOException) e
                            : new IOException("dns failed for " + hostname, e);
                    invokeCallback(callback, "onFailure", call, io);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void invokeCallback(Object callback, String name, Object... args) throws Exception {
        for (Method method : callback.getClass().getMethods()) {
            if (method.getName().equals(name) && method.getParameterTypes().length == args.length) {
                method.invoke(callback, args);
                return;
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static String requestHostname(Object request) {
        for (String getter : new String[]{"getHostname", "hostname"}) {
            try {
                Object value = request.getClass().getMethod(getter).invoke(request);
                if (value instanceof String) return (String) value;
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    /**
     * RequestBody.create(MediaType, String) 旧参数序在 OkHttp 5 已删除，
     * MediaType.parse 亦为旧 API。两者都反射调用，兼容 3.12 与新版。
     */
    private static RequestBody requestBody(String body, String contentType) throws IOException {
        try {
            Object mediaType = null;
            if (contentType != null) {
                try {
                    mediaType = MediaType.class.getMethod("parse", String.class).invoke(null, contentType);
                } catch (NoSuchMethodException e) {
                    mediaType = MediaType.class.getMethod("get", String.class).invoke(null, contentType);
                }
            }
            try {
                return (RequestBody) RequestBody.class
                        .getMethod("create", String.class, MediaType.class)
                        .invoke(null, body, mediaType);
            } catch (NoSuchMethodException e) {
                return (RequestBody) RequestBody.class
                        .getMethod("create", MediaType.class, String.class)
                        .invoke(null, mediaType, body);
            }
        } catch (InvocationTargetException e) {
            throw new IOException("request body failed", e.getCause());
        } catch (Exception e) {
            throw new IOException("request body failed", e);
        }
    }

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
            builder.dns(pinnedIp != null ? ipv4Dns(pinnedIp) : IPV4_DNS);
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

    /** 流式 GET（凤凰 HTTP-FLV 长流）：不缓冲整流，关流即关响应。 */
    static class StreamResult {
        final int code;
        final InputStream stream;
        final Map<String, String> headers;

        StreamResult(int code, InputStream stream, Map<String, String> headers) {
            this.code = code;
            this.stream = stream;
            this.headers = headers;
        }
    }

    static StreamResult openStream(String url, Map<String, String> headers, long readTimeoutMs) throws IOException {
        Request.Builder builder = new Request.Builder().url(url);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String name = entry.getKey().toLowerCase(Locale.US);
                if (name.equals("host") || name.equals("connection") || name.equals("content-length")
                        || name.equals("expect") || name.equals("upgrade") || name.equals("transfer-encoding")) continue;
                builder.header(entry.getKey(), entry.getValue());
            }
        }
        final Response response = client(isCctv(url), readTimeoutMs, null).newCall(builder.build()).execute();
        Map<String, String> respHeaders = new HashMap<>();
        for (String name : response.headers().names()) {
            respHeaders.put(name.toLowerCase(Locale.US), response.header(name));
        }
        InputStream raw = response.body() != null ? response.body().byteStream() : new java.io.ByteArrayInputStream(new byte[0]);
        InputStream wrapped = new FilterInputStream(raw) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    response.close();
                }
            }
        };
        return new StreamResult(response.code(), wrapped, respHeaders);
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
            builder.post(requestBody(body, contentType));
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
