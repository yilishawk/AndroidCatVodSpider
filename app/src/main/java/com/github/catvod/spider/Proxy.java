package com.github.catvod.spider;

import android.text.TextUtils;
import android.util.Base64;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.ProxyVideo;
import com.github.catvod.utils.TmdbUtil;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Proxy {

    private static final int PROXY_PORT = 9978;
    public static final StringBuilder sb = new StringBuilder("<div style='color:#888;'>--- 凱哥全能矩陣引擎已啟動---</div>");

    // ====================== 缓存和线程池 ======================
    private static final ConcurrentHashMap<String, String> titleCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> posterCache = new ConcurrentHashMap<>();
    private static final ExecutorService executor = Executors.newCachedThreadPool();

    // ====================== PPnix 分片网关竞速 ======================
    // 段在 ipfs.ppnix.com/ipfs/{CID}，302 到随机 {1-16}.ppnix.com 再 301 到境外
    // 公共 IPFS 网关，单网关经常挂死。旧实现每段随机选域名 + 串行候选重试
    // （单次 30s 超时），撞上挂死网关整段卡 30s。改为：粘性最快网关优先、
    // 每批 4 路并发竞速首字节、短超时、落选 call 取消并关 resp。
    private static final int PPNIX_GATEWAYS = 16;
    private static final int PPNIX_BATCH = 4;
    private static final long PPNIX_BATCH_DEADLINE_MS = 6000L;
    private static final long PPNIX_STICKY_TTL_MS = 15 * 60 * 1000L;
    private static volatile int ppnixStickyGateway = 0;
    private static volatile long ppnixStickyAt = 0L;
    private static final ConcurrentHashMap<Integer, Long> ppnixGatewayLatency = new ConcurrentHashMap<>();
    private static volatile okhttp3.OkHttpClient ppnixSegmentClient;

    public static int getPort() {
        return PROXY_PORT;
    }

    public static String getUrl() {
        return "http://127.0.0.1:" + PROXY_PORT + "/proxy";
    }

    // ====================== 兼容 FongMi 官方调用 ======================
    /**
     * 官方 Local 等爬虫会调用这个方法
     */
    public static String getUrl(String siteKey, String param) {
        return "proxy://do=csp&siteKey=" + siteKey + param;
    }

    /**
     * 官方会调用带 boolean 的版本
     */
    public static String getUrl(boolean local) {
        return getUrl();
    }

    public static void log(String msg) {
        if (msg == null) return;
        if (sb.length() > 200000) sb.delete(0, 100000);
        String time = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
        sb.append("<div class='line'><span class='time'>[").append(time).append("]</span> ")
                .append("<span class='msg'>").append(msg).append("</span></div>");
    }

    public static String getStackTrace(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString().replace("\n", "<br>");
    }

    public static Object[] proxy(Map<String, String> params) {
        String action = params.get("do");
        if ("logs".equals(action) || "kaige_debug".equals(action)) return handleLogsPage();
        if ("get_logs".equals(action)) return handleGetLogs();
        if ("clean".equals(action)) return handleClean();
        if ("quark".equals(action) || "uc".equals(action)) {
            // 网盘代理入口：params 含编码后的直链与 Cookie，只记 action/type，不打 params
            SpiderDebug.log("proxy entry do=" + action + " type=" + params.get("type"));
            try {
                Object[] result = "quark".equals(action) ? Quark.proxy(params) : UC.proxy(params);
                if (result == null) return errorResponse(400, "Unknown type: " + params.get("type"));
                return result;
            } catch (Exception e) {
                SpiderDebug.log("proxy entry do=" + action + " failed: " + e.getMessage());
                return errorResponse(500, e.getMessage());
            }
        }
        if ("ysp".equals(action)) {
            // 央视频直播代理：只记 type/ref，不打 params
            SpiderDebug.log("proxy entry do=ysp type=" + params.get("type") + " ref=" + params.get("ref"));
            try {
                Object[] result = YspLive.proxy(params);
                if (result == null) return errorResponse(400, "Unknown type: " + params.get("type"));
                return result;
            } catch (Throwable e) {
                // Error（类加载/方法缺失等）也要打出来，否则壳子只回裸 500 无从定位
                SpiderDebug.log("proxy entry do=ysp failed: " + e.getClass().getName() + ": " + e.getMessage()
                        + (e.getCause() != null ? " cause=" + e.getCause().getClass().getName() + ": " + e.getCause().getMessage() : ""));
                return errorResponse(500, "ysp failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        if ("sailei".equals(action) || "saileiPlay".equals(action) || "saileiDiag".equals(action)) {
            SpiderDebug.log("proxy entry do=" + action + " channelId=" + params.get("channelId"));
            try {
                return SaileiStandalone.proxy(params);
            } catch (Throwable e) {
                SpiderDebug.log("proxy entry do=sailei failed: " + e.getClass().getName() + ": " + e.getMessage());
                return errorResponse(500, "sailei failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        log("📨 [Proxy] 收到请求: " + params);
        if ("getPoster".equals(action)) return handleGetPoster(params);
        if ("getTitle".equals(action)) return handleGetTitle(params);
        if ("proxyM3u8".equals(action)) return handleProxyM3u8(params);
        if ("proxySegment".equals(action)) return handleProxySegment(params);
        if ("ppnixKey".equals(action)) return handlePpnixKey(params);
        if ("danmu".equals(action)) return DanmuProxy.proxy(params);
        if ("proxy".equals(action)) return handleCommonProxy(params);
        if ("iptvzb".equals(action)) return handleIptvZb(params);
        if ("iptv361".equals(action)) return handleIptv361(params);
        return errorResponse(400, "Unknown action: " + action);
    }

    // ====================== 对外公开的异步方法 ======================
    /**
     * 异步获取中文标题（立即返回，后台线程处理）
     */
    public static String getTitle(String title) {
        if (title == null || title.trim().isEmpty()) return "";
        String cached = titleCache.get(title);
        if (cached != null) return cached;
        executor.submit(() -> {
            try {
                Map<String, String> params = new HashMap<>();
                params.put("do", "getTitle");
                params.put("title", title);
                Object[] result = proxy(params);
                if (result != null && result.length >= 3 && result[2] instanceof ByteArrayInputStream) {
                    ByteArrayInputStream bis = (ByteArrayInputStream) result[2];
                    byte[] bytes = new byte[bis.available()];
                    bis.read(bytes);
                    String zhTitle = new String(bytes, "UTF-8");
                    if (!TextUtils.isEmpty(zhTitle)) {
                        titleCache.put(title, zhTitle);
                        log("✅ 异步获取标题成功: " + title + " → " + zhTitle);
                    }
                }
            } catch (Exception e) {
                log("❌ 异步获取标题失败: " + title + " → " + e.getMessage());
            }
        });
        return "";
    }

    /**
     * 异步获取海报（立即返回，后台线程处理）
     */
    public static String getPoster(String title) {
        if (title == null || title.trim().isEmpty()) return "";
        String cached = posterCache.get(title);
        if (cached != null) return cached;
        executor.submit(() -> {
            try {
                Map<String, String> params = new HashMap<>();
                params.put("do", "getPoster");
                params.put("title", title);
                Object[] result = proxy(params);
                if (result != null && result.length >= 3 && result[2] instanceof ByteArrayInputStream) {
                    String posterUrl = TmdbUtil.getPosterUrl(title);
                    if (!TextUtils.isEmpty(posterUrl)) {
                        posterCache.put(title, posterUrl);
                        log("✅ 异步获取海报成功: " + title + " → " + posterUrl);
                    }
                }
            } catch (Exception e) {
                log("❌ 异步获取海报失败: " + title + " → " + e.getMessage());
            }
        });
        return "";
    }

    /**
     * 同步获取中文标题
     */
    public static String getTitleSync(String title) {
        if (title == null || title.trim().isEmpty()) return "";
        String cached = titleCache.get(title);
        if (cached != null) return cached;
        try {
            Map<String, String> params = new HashMap<>();
            params.put("do", "getTitle");
            params.put("title", title);
            Object[] result = proxy(params);
            if (result != null && result.length >= 3 && result[2] instanceof ByteArrayInputStream) {
                ByteArrayInputStream bis = (ByteArrayInputStream) result[2];
                byte[] bytes = new byte[bis.available()];
                bis.read(bytes);
                String zhTitle = new String(bytes, "UTF-8");
                if (!TextUtils.isEmpty(zhTitle)) {
                    titleCache.put(title, zhTitle);
                    log("✅ 同步获取标题成功: " + title + " → " + zhTitle);
                }
                return zhTitle;
            }
        } catch (Exception e) {
            log("❌ getTitleSync 失败: " + e.getMessage());
        }
        return "";
    }

    /**
     * 同步获取海报
     */
    public static String getPosterSync(String title) {
        if (title == null || title.trim().isEmpty()) return "";
        String cached = posterCache.get(title);
        if (cached != null) return cached;
        try {
            String posterUrl = TmdbUtil.getPosterUrl(title);
            if (!TextUtils.isEmpty(posterUrl)) {
                posterCache.put(title, posterUrl);
                log("✅ 同步获取海报成功: " + title + " → " + posterUrl);
            }
            return posterUrl;
        } catch (Exception e) {
            log("❌ getPosterSync 失败: " + e.getMessage());
        }
        return "";
    }

    /**
     * 清除所有缓存
     */
    public static void clearCache() {
        titleCache.clear();
        posterCache.clear();
        log("🧹 缓存已清除");
    }

    // ====================== 搜索词标准化 ======================
    private static String normalizeSearchTitle(String title) {
        if (title == null) return "";
        String s = title.trim();
        Pattern seasonPattern = Pattern.compile("第([0-9]+)季");
        Matcher seasonMatcher = seasonPattern.matcher(s);
        StringBuffer seasonBuf = new StringBuffer();
        while (seasonMatcher.find()) {
            int num = Integer.parseInt(seasonMatcher.group(1));
            seasonMatcher.appendReplacement(seasonBuf, "第" + toChineseNum(num) + "季");
        }
        seasonMatcher.appendTail(seasonBuf);
        s = seasonBuf.toString();
        s = s.replaceAll("[(（]粤[)）]", "粤语版");
        s = s.replaceAll("[(（]国[)）]", "国语版");
        s = s.replaceAll("[(（]英[)）]", "英语版");
        s = s.replaceAll("[(（]日[)）]", "日语版");
        s = s.replaceAll("[(（]韩[)）]", "韩语版");
        return s;
    }

    private static String toChineseNum(int n) {
        String[] chinese = {
                "零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十",
                "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十"
        };
        if (n >= 0 && n < chinese.length) return chinese[n];
        return String.valueOf(n);
    }

    // ====================== TMDB/图片代理与标题获取 ======================
    private static Object[] handleGetPoster(Map<String, String> params) {
        String title = params.get("title");
        if (title == null || title.trim().isEmpty()) return defaultImage();
        try {
            String posterUrl = TmdbUtil.getPosterUrl(title);
            if (posterUrl.isEmpty()) {
                String cleanTitle = normalizeSearchTitle(title);
                String searchUrl = "https://hongniuzy.tv/index.php/ajax/suggest.html?mid=1&wd="
                        + URLEncoder.encode(cleanTitle.trim(), "UTF-8");
                String jsonStr = OkHttp.string(searchUrl);
                JSONObject obj = new JSONObject(jsonStr);
                JSONArray list = obj.optJSONArray("list");
                if (list != null && list.length() > 0) {
                    posterUrl = list.getJSONObject(0).optString("pic");
                }
            }
            if (posterUrl.startsWith("http")) {
                okhttp3.Response resp = OkHttp.newCall(posterUrl, new HashMap<>());
                if (resp != null && resp.isSuccessful() && resp.body() != null) {
                    String contentType = resp.header("Content-Type", "image/jpeg");
                    return new Object[]{200, contentType, resp.body().byteStream()};
                }
            }
        } catch (Exception e) {
            log("❌ getPoster 失败: " + e.getMessage());
        }
        return defaultImage();
    }

    private static Object[] handleGetTitle(Map<String, String> params) {
        String title = params.get("title");
        if (title == null || title.trim().isEmpty()) {
            return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream("".getBytes())};
        }
        try {
            String zhTitle = TmdbUtil.getZhTitle(title);
            byte[] bytes = zhTitle.getBytes("UTF-8");
            return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream(bytes)};
        } catch (Exception e) {
            log("❌ getTitle 失败: " + e.getMessage());
            return errorResponse(500, e.getMessage());
        }
    }

    private static Object[] defaultImage() {
        return new Object[]{200, "image/jpeg", new ByteArrayInputStream(new byte[0])};
    }

    // ====================== M3U8 代理 ======================
    private static Object[] handleProxyM3u8(Map<String, String> params) {
        String url = params.get("url");
        if (url == null) return errorResponse(400, "Missing url");
        long start = System.currentTimeMillis();
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            headers.put("Referer", "https://www.ppnix.com/");
            headers.put("Origin", "https://www.ppnix.com");
            headers.put("Accept", "*/*");
            String content = OkHttp.string(url, headers);
            if (content == null || content.isEmpty()) {
                log("❌ [PPnix] proxyM3u8 返回空 url=" + url);
                SpiderDebug.log("[PPnix] proxyM3u8 empty url=" + url);
                return errorResponse(502, "m3u8 empty");
            }
            // 无效集会 301 回首页 HTML，旧实现不校验直接当 m3u8 返回，播放器无从报错。
            if (!content.trim().startsWith("#EXTM3U")) {
                String head = content.trim().replace("\n", " ").replace("\r", " ");
                if (head.length() > 200) head = head.substring(0, 200);
                log("❌ [PPnix] proxyM3u8 非 m3u8（疑似无效集跳回首页）url=" + url + " head=" + head);
                SpiderDebug.log("[PPnix] proxyM3u8 invalid url=" + url + " head=" + head);
                return errorResponse(502, "invalid m3u8: not #EXTM3U");
            }
            content = proxifySegments(content);
            // KEY URI 通用改写：只动 #EXT-X-KEY 行里的 URI="..."，不依赖具体写法
            // （../key、绝对地址、单双引号都覆盖），不误伤 EXT-X-MAP 等其他 URI。
            String localKeyUrl = getUrl() + "?do=ppnixKey";
            Pattern keyUri = Pattern.compile("URI\\s*=\\s*\"[^\"]*\"|URI\\s*=\\s*'[^']*'");
            String[] lines = content.split("\n", -1);
            StringBuilder out = new StringBuilder(content.length());
            int keyCount = 0;
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (line.trim().startsWith("#EXT-X-KEY")) {
                    Matcher m = keyUri.matcher(line);
                    if (m.find()) {
                        line = m.replaceFirst(Matcher.quoteReplacement("URI=\"" + localKeyUrl + "\""));
                        keyCount++;
                    } else {
                        log("⚠️ [PPnix] EXT-X-KEY 行无 URI，未改写: " + line.trim());
                    }
                }
                out.append(line);
                if (i < lines.length - 1) out.append("\n");
            }
            content = out.toString();
            long elapsed = System.currentTimeMillis() - start;
            log("✅ [PPnix] proxyM3u8 完成 elapsed=" + elapsed + "ms key改写=" + keyCount + " url=" + url);
            SpiderDebug.log("[PPnix] proxyM3u8 ok elapsed=" + elapsed + "ms key=" + keyCount);
            byte[] bytes = content.getBytes("UTF-8");
            return new Object[]{200, "application/vnd.apple.mpegurl", new ByteArrayInputStream(bytes)};
        } catch (Throwable e) {
            log("❌ [PPnix] proxyM3u8 失败 " + e.getClass().getName() + ": " + e.getMessage() + " url=" + url);
            SpiderDebug.log("[PPnix] proxyM3u8 failed " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return errorResponse(500, "proxyM3u8 failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static String proxifySegments(String m3u8Content) {
        if (m3u8Content == null || !m3u8Content.contains("ppnix.com")) return m3u8Content;
        // 段形态：https://ipfs.ppnix.com/ipfs/<cid>（无扩展名，实测主流），
        // 也兼容已带 {n}.ppnix.com 的写法。保留原始 URL 不再随机改域名，
        // 网关选择统一由 handleProxySegment 竞速决定（粘性最快优先）。
        Pattern pattern = Pattern.compile("(https?://(?:ipfs|\\d{1,2})\\.ppnix\\.com/[^\\s'\"\\)]+)");
        Matcher matcher = pattern.matcher(m3u8Content);
        StringBuffer out = new StringBuffer();
        int count = 0;
        try {
            while (matcher.find()) {
                String proxied = getUrl() + "?do=proxySegment&url=" + URLEncoder.encode(matcher.group(1), "UTF-8");
                matcher.appendReplacement(out, Matcher.quoteReplacement(proxied));
                count++;
            }
            matcher.appendTail(out);
        } catch (Throwable e) {
            log("❌ [PPnix] proxifySegments 失败 " + e.getClass().getSimpleName() + ": " + e.getMessage() + "，回退为原始内容");
            SpiderDebug.log("[PPnix] proxifySegments failed " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return m3u8Content;
        }
        log("✅ [PPnix] proxifySegments 改写段数: " + count);
        return out.toString();
    }

    // ====================== 分片代理（网关竞速） ======================
    private static class SegResult {
        final int gateway;
        final okhttp3.Call call;
        final okhttp3.Response resp;
        final InputStream in;
        final byte[] first;
        final int firstLen;
        final long elapsed;

        SegResult(int gateway, okhttp3.Call call, okhttp3.Response resp,
                  InputStream in, byte[] first, int firstLen, long elapsed) {
            this.gateway = gateway;
            this.call = call;
            this.resp = resp;
            this.in = in;
            this.first = first;
            this.firstLen = firstLen;
            this.elapsed = elapsed;
        }
    }

    /**
     * 分片专用短超时客户端（写法同 YspHttp，Android 6 已验证）：
     * 连接 4s、读 15s（流式读的无数据间隔，慢但持续出数据的网关不会被误杀；
     * 首字节迟迟不来的由批次竞速 deadline 淘汰）。只用 Builder 公开方法，
     * 不 implements OkHttp 接口，避免 jar 编译版与壳子运行时版本不一致时崩。
     */
    private static okhttp3.OkHttpClient ppnixSegmentClient() {
        okhttp3.OkHttpClient client = ppnixSegmentClient;
        if (client != null) return client;
        synchronized (Proxy.class) {
            if (ppnixSegmentClient == null) {
                okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
                dispatcher.setMaxRequests(32);
                dispatcher.setMaxRequestsPerHost(8);
                ppnixSegmentClient = new okhttp3.OkHttpClient.Builder()
                        .dispatcher(dispatcher)
                        .connectionPool(new okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
                        .connectTimeout(4, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS)
                        .writeTimeout(4, TimeUnit.SECONDS)
                        .followRedirects(true)
                        .followSslRedirects(true)
                        .build();
            }
            return ppnixSegmentClient;
        }
    }

    /** 网关排序：粘性最快（15 分钟内胜出过）第一，其余按已知首字节耗时升序，未知随机。 */
    private static List<Integer> orderedGateways() {
        List<Integer> known = new ArrayList<>();
        List<Integer> unknown = new ArrayList<>();
        for (int i = 1; i <= PPNIX_GATEWAYS; i++) {
            if (ppnixGatewayLatency.containsKey(i)) known.add(i);
            else unknown.add(i);
        }
        Collections.sort(known, (a, b) -> Long.compare(
                ppnixGatewayLatency.get(a), ppnixGatewayLatency.get(b)));
        Collections.shuffle(unknown);
        List<Integer> order = new ArrayList<>();
        int sticky = ppnixStickyGateway;
        if (sticky >= 1 && sticky <= PPNIX_GATEWAYS
                && System.currentTimeMillis() - ppnixStickyAt < PPNIX_STICKY_TTL_MS) {
            order.add(sticky);
        }
        for (int gw : known) if (!order.contains(gw)) order.add(gw);
        for (int gw : unknown) if (!order.contains(gw)) order.add(gw);
        return order;
    }

    private static Object[] handleProxySegment(Map<String, String> params) {
        String url = params.get("url");
        if (url == null) return errorResponse(400, "Missing url");
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        headers.put("Referer", "https://www.ppnix.com/");
        headers.put("Origin", "https://www.ppnix.com");
        headers.put("Accept", "*/*");
        // 任意 *.ppnix.com 下的 /ipfs/<cid>（cid 无扩展名）或 .ts/.m4s 段
        Matcher hostMatcher = Pattern.compile("(https?://)[\\w.-]+\\.ppnix\\.com(/.*)").matcher(url);
        if (!hostMatcher.matches()) {
            // 非 PPnix 段：保持旧单发直取，失败关 resp
            try {
                okhttp3.Response resp = OkHttp.newCall(url, headers);
                if (resp == null || resp.body() == null) {
                    if (resp != null) resp.close();
                    log("❌ [PPnix] 非 ppnix 分片无 body: " + url);
                    return errorResponse(502, "segment empty");
                }
                if (!resp.isSuccessful()) {
                    log("❌ [PPnix] 非 ppnix 分片失败 code=" + resp.code() + " url=" + url);
                    resp.close();
                    return errorResponse(502, "segment http " + resp.code());
                }
                return new Object[]{200, "video/mp2t", resp.body().byteStream()};
            } catch (Throwable e) {
                log("❌ [PPnix] 非 ppnix 分片异常 " + e.getClass().getSimpleName() + ": " + e.getMessage() + " url=" + url);
                SpiderDebug.log("[PPnix] segment direct failed " + e.getClass().getSimpleName() + ": " + e.getMessage());
                return errorResponse(502, "segment failed: " + e.getClass().getSimpleName());
            }
        }
        String path = hostMatcher.group(2);
        List<Integer> order = orderedGateways();
        long start = System.currentTimeMillis();
        int batchIndex = 0;
        for (int from = 0; from < order.size(); from += PPNIX_BATCH) {
            batchIndex++;
            List<Integer> batch = order.subList(from, Math.min(from + PPNIX_BATCH, order.size()));
            SegResult winner = raceSegmentBatch(batch, path, headers, batchIndex);
            if (winner != null) {
                ppnixStickyGateway = winner.gateway;
                ppnixStickyAt = System.currentTimeMillis();
                Long old = ppnixGatewayLatency.get(winner.gateway);
                ppnixGatewayLatency.put(winner.gateway,
                        old == null ? winner.elapsed : (old * 2 + winner.elapsed) / 3);
                long total = System.currentTimeMillis() - start;
                log("✅ [PPnix] 分片命中 gw=" + winner.gateway + ".ppnix.com batch=" + batchIndex
                        + " 首字节=" + winner.elapsed + "ms 总耗时=" + total + "ms path=" + path);
                SpiderDebug.log("[PPnix] segment gw=" + winner.gateway
                        + " batch=" + batchIndex + " firstByte=" + winner.elapsed + "ms total=" + total + "ms");
                InputStream stream = new SequenceInputStream(
                        new ByteArrayInputStream(winner.first, 0, winner.firstLen), winner.in);
                return new Object[]{200, "video/mp2t", stream};
            }
            log("⚠️ [PPnix] 分片批次 " + batchIndex + " 全败 gateways=" + batch
                    + " 已耗时=" + (System.currentTimeMillis() - start) + "ms path=" + path);
        }
        long total = System.currentTimeMillis() - start;
        log("❌ [PPnix] 分片所有网关均失败 total=" + total + "ms url=" + url);
        SpiderDebug.log("[PPnix] segment all gateways failed total=" + total + "ms path=" + path);
        return errorResponse(502, "all segment gateways failed");
    }

    /**
     * 一批网关并发竞速：首个拿到首字节的胜出，其余 call 取消；
     * 已返回但落选的结果在后台 drain 关闭 resp，不漏连接。
     */
    private static SegResult raceSegmentBatch(List<Integer> batch, String path,
                                              Map<String, String> headers, int batchIndex) {
        ExecutorCompletionService<SegResult> completion = new ExecutorCompletionService<>(executor);
        List<Future<SegResult>> futures = new ArrayList<>();
        ConcurrentLinkedQueue<okhttp3.Call> calls = new ConcurrentLinkedQueue<>();
        AtomicBoolean claimed = new AtomicBoolean(false);
        for (final int gw : batch) {
            futures.add(completion.submit(() -> fetchSegment(gw, path, headers, calls, claimed)));
        }
        long deadline = System.currentTimeMillis() + PPNIX_BATCH_DEADLINE_MS;
        SegResult winner = null;
        int finished = 0;
        while (finished < futures.size()) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            Future<SegResult> done;
            try {
                done = completion.poll(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log("⚠️ [PPnix] 分片竞速被中断 batch=" + batchIndex);
                break;
            }
            if (done == null) break;
            finished++;
            try {
                SegResult result = done.get();
                if (result != null) {
                    winner = result;
                    break;
                }
            } catch (Throwable e) {
                log("⚠️ [PPnix] 分片竞速任务异常 batch=" + batchIndex + " "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        if (winner != null) claimed.set(true);
        for (okhttp3.Call call : calls) {
            if (winner == null || call != winner.call) {
                try {
                    call.cancel();
                } catch (Throwable e) {
                    log("⚠️ [PPnix] 分片 call.cancel 异常 " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        }
        // 后台回收落选结果：已完成但没被取走的关 resp；被取消的任务在
        // fetchSegment 内自行关 resp 后返回 null，这里只兜底等待回收。
        final SegResult keep = winner;
        executor.submit(() -> {
            long drainDeadline = System.currentTimeMillis() + 20000L;
            for (Future<SegResult> future : futures) {
                try {
                    long remain = drainDeadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    SegResult result = future.get(remain, TimeUnit.MILLISECONDS);
                    if (result != null && result != keep) {
                        log("ℹ️ [PPnix] 分片竞速落选关闭 gw=" + result.gateway
                                + " 首字节=" + result.elapsed + "ms");
                        result.resp.close();
                    }
                } catch (Throwable e) {
                    log("⚠️ [PPnix] 分片竞速回收异常 " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
            }
        });
        return winner;
    }

    /** 单网关取段：成功标准是拿到首字节（只回响应头就挂死的网关不算胜出）。 */
    private static SegResult fetchSegment(int gateway, String path, Map<String, String> headers,
                                          ConcurrentLinkedQueue<okhttp3.Call> calls,
                                          AtomicBoolean claimed) {
        long start = System.currentTimeMillis();
        String candidate = "https://" + gateway + ".ppnix.com" + path;
        okhttp3.Response resp = null;
        try {
            okhttp3.Request request = new okhttp3.Request.Builder()
                    .url(candidate)
                    .headers(okhttp3.Headers.of(headers))
                    .build();
            okhttp3.Call call = ppnixSegmentClient().newCall(request);
            calls.add(call);
            if (claimed.get()) {
                call.cancel();
                return null;
            }
            resp = call.execute();
            long elapsed = System.currentTimeMillis() - start;
            if (resp == null || resp.body() == null) {
                log("⚠️ [PPnix] 分片 gw=" + gateway + " 无 body elapsed=" + elapsed + "ms");
                if (resp != null) resp.close();
                return null;
            }
            if (!resp.isSuccessful()) {
                log("⚠️ [PPnix] 分片 gw=" + gateway + " code=" + resp.code() + " elapsed=" + elapsed + "ms");
                resp.close();
                return null;
            }
            String contentType = resp.header("Content-Type", "");
            if (contentType != null && contentType.toLowerCase().contains("text/html")) {
                log("⚠️ [PPnix] 分片 gw=" + gateway + " 返回 HTML 非段数据 elapsed=" + elapsed + "ms");
                resp.close();
                return null;
            }
            InputStream in = resp.body().byteStream();
            byte[] first = new byte[65536];
            int firstLen = in.read(first);
            elapsed = System.currentTimeMillis() - start;
            if (firstLen <= 0) {
                log("⚠️ [PPnix] 分片 gw=" + gateway + " 首字节为空 elapsed=" + elapsed + "ms");
                resp.close();
                return null;
            }
            if (claimed.get()) {
                resp.close();
                return null;
            }
            return new SegResult(gateway, call, resp, in, first, firstLen, elapsed);
        } catch (Throwable e) {
            long elapsed = System.currentTimeMillis() - start;
            log("⚠️ [PPnix] 分片 gw=" + gateway + " 失败 elapsed=" + elapsed + "ms "
                    + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + (claimed.get() ? " (竞速落选取消)" : ""));
            if (resp != null) {
                try {
                    resp.close();
                } catch (Throwable closeError) {
                    log("⚠️ [PPnix] 分片 gw=" + gateway + " 关 resp 异常 "
                            + closeError.getClass().getSimpleName() + ": " + closeError.getMessage());
                }
            }
            return null;
        }
    }

    // ====================== PPnix AES Key ======================
    /**
     * 关键修正：www.ppnix.com/info/m3u8/key 返回的是 32 个【可打印明文字符串】
     * （如 "ba9bf05693b9fa202d922dd43a08f281"），它本身就是 AES 密钥的明文形式，
     * 前 16 个字符 = AES-128 key。它【不是】十六进制编码的 key。
     * 旧实现误用 hexStringToByteArray(把每个字符当 16 进制解 2 字节=1 字节)，
     * 得到错误 key，播放器解密全部失败(黑屏)。正确做法：直接取前 16 字节。
     */
    private static Object[] handlePpnixKey(Map<String, String> params) {
        try {
            String keyUrl = "https://www.ppnix.com/info/m3u8/key";
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            headers.put("Referer", "https://www.ppnix.com/");
            headers.put("Origin", "https://www.ppnix.com");
            String keyStr = OkHttp.string(keyUrl, headers);
            if (keyStr == null || keyStr.trim().isEmpty()) {
                log("❌ ppnixKey 获取失败：返回空");
                return errorResponse(500, "key empty");
            }
            keyStr = keyStr.trim();
            if (isCloudflareChallenge(keyStr)) {
                log("🛡️ ppnixKey 疑似被 Cloudflare 拦截（返回的是挑战页而非 key），前200字符: "
                        + keyStr.substring(0, Math.min(200, keyStr.length())));
                return errorResponse(403, "blocked by cloudflare challenge");
            }
            // key 是明文：前 16 字节即 AES-128 key（按 UTF-8 字节取，非 16 进制解析）
            byte[] full = keyStr.getBytes("UTF-8");
            byte[] keyBytes;
            if (full.length >= 16) {
                keyBytes = new byte[16];
                System.arraycopy(full, 0, keyBytes, 0, 16);
            } else if (full.length > 0) {
                // 不足 16 字节时补 0（实测不会发生，防御）
                keyBytes = new byte[16];
                System.arraycopy(full, 0, keyBytes, 0, full.length);
            } else {
                log("❌ key 内容为空");
                return errorResponse(500, "invalid key");
            }
            log("🔑 获取到 key(明文前16B hex): " + bytesToHex(keyBytes)
                    + "  原始长度=" + full.length + "  前200: " + keyStr.substring(0, Math.min(200, keyStr.length())));
            return new Object[]{200, "application/octet-stream", new ByteArrayInputStream(keyBytes)};
        } catch (Exception e) {
            log("❌ ppnixKey 失败: " + e.getMessage());
            return errorResponse(500, e.getMessage());
        }
    }

    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static boolean isCloudflareChallenge(String content) {
        if (content == null || content.isEmpty()) return false;
        if (content.matches("^[0-9a-fA-F]+$")) return false;
        String lower = content.toLowerCase();
        return lower.contains("cf-browser-verification")
                || lower.contains("just a moment")
                || lower.contains("checking your browser")
                || lower.contains("challenge-platform")
                || lower.contains("cf-chl")
                || lower.contains("<html");
    }

    private static byte[] hexStringToByteArray(String hex) {
        if (hex == null) return null;
        hex = hex.trim().replace(" ", "");
        if (hex.length() % 2 != 0) return null;
        byte[] data = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            data[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return data;
    }

    // ====================== 通用带Header视频代理 ======================
    private static Object[] handleCommonProxy(Map<String, String> params) {
        try {
            String url = new String(Base64.decode(params.get("url"), Base64.DEFAULT), "UTF-8");
            Map<String, String> headers = new HashMap<>();
            String headerParam = params.get("header");
            if (headerParam != null && !headerParam.isEmpty()) {
                String headerJson = new String(Base64.decode(headerParam, Base64.DEFAULT), "UTF-8");
                JsonObject obj = Json.safeObject(headerJson);
                for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                    headers.put(e.getKey(), e.getValue().getAsString());
                }
            }
            return ProxyVideo.proxy(url, headers);
        } catch (Exception e) {
            log("❌ [proxy] 失败: " + e.getMessage());
            return errorResponse(500, e.getMessage());
        }
    }

    // ====================== IPTV 直播源代理 ======================
    private static Object[] handleIptvZb(Map<String, String> params) {
        try {
            if (TaoIPTV.isLoading()) {
                log("⏳ IPTV[taoiptv] 爬虫运行中，暂不返回数据");
                return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream("".getBytes("UTF-8"))};
            }
            String keyword = params.get("kw");
            String txt = TaoIPTV.getCache(keyword);
            byte[] bytes = (txt == null ? "" : txt).getBytes("UTF-8");
            return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream(bytes)};
        } catch (Exception e) {
            log("❌ iptvzb 失败: " + e.getMessage() + "<br><pre>" + getStackTrace(e) + "</pre>");
            return errorResponse(500, e.getMessage());
        }
    }

    // ====================== IPTV 361 Live Source Proxy ======================
    private static Object[] handleIptv361(Map<String, String> params) {
        try {
            IPlay361.triggerAsyncCrawl();
            
            // Wait for crawl to complete (max 15 seconds)
            long start = System.currentTimeMillis();
            while (IPlay361.isLoading() && (System.currentTimeMillis() - start) < 15000) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            
            String source = params.get("source");
            String key;
            if ("migu".equals(source) || "pmigu".equals(source)) {
                key = IPlay361.OUTPUT_PROXY;
            } else {
                key = IPlay361.OUTPUT_HOTEL;
            }
            String txt = IPlay361.getCache(key);
            if (txt == null) txt = "";
            byte[] bytes = txt.getBytes("UTF-8");
            return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream(bytes)};
        } catch (Exception e) {
            log("? iptv361 error: " + e.getMessage());
            return errorResponse(500, e.getMessage());
        }
    }

    // ====================== 弹幕 ======================
    private static Object[] handleDanmu(Map<String, String> params) {
        String title = params.get("title");
        String episode = params.get("episode");
        try {
            params.put("title", URLDecoder.decode(title, "UTF-8"));
        } catch (Exception ignored) {
        }
        try {
            params.put("episode", URLDecoder.decode(episode, "UTF-8"));
        } catch (Exception ignored) {
        }
        return DanmuHelper.getDanmuResponse(params);
    }

    // ====================== 日志面板 ======================
    private static Object[] handleLogsPage() {
        String html = "<html><head><meta charset='utf-8'><style>" +
                "body{background:#fff;color:#000;font-family:monospace;font-size:12px;margin:0;padding:10px;}" +
                ".header{position:sticky;top:0;background:#fff;padding:5px;border-bottom:1px solid #000;display:flex;justify-content:space-between;z-index:9;}" +
                ".time{color:#888;margin-right:5px;}.line{border-bottom:1px solid #eee;padding:2px 0;}" +
                "button{background:#000;color:#fff;border:none;padding:4px 8px;border-radius:3px;}" +
                "</style></head><body>" +
                "<div class='header'><b>📟 凱哥監聽</b><button onclick='clr()'>🧹 清空</button></div>" +
                "<div id='logs'>正在對接矩陣數據...</div>" +
                "<script>" +
                "function clr(){fetch('?do=clean').then(()=>location.reload());}" +
                "let last = '';" +
                "setInterval(() => {" +
                " fetch('?do=get_logs').then(r=>r.text()).then(data=>{" +
                " if(data !== last) {" +
                " document.getElementById('logs').innerHTML = data;" +
                " last = data;" +
                " window.scrollTo(0, document.body.scrollHeight);" +
                " }" +
                " });" +
                "}, 1000);" +
                "</script></body></html>";
        try {
            return new Object[]{200, "text/html; charset=utf-8", new ByteArrayInputStream(html.getBytes("UTF-8"))};
        } catch (Exception e) {
            return errorResponse(500, e.getMessage());
        }
    }

    private static Object[] handleGetLogs() {
        try {
            return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream(sb.toString().getBytes("UTF-8"))};
        } catch (Exception e) {
            return errorResponse(500, e.getMessage());
        }
    }

    private static Object[] handleClean() {
        sb.setLength(0);
        sb.append("<div style='color:red;'>--- 日誌已手動清空 ---</div>");
        return new Object[]{200, "text/plain; charset=utf-8", new ByteArrayInputStream("OK".getBytes())};
    }

    private static Object[] errorResponse(int code, String message) {
        return new Object[]{code, "text/plain; charset=utf-8", new ByteArrayInputStream(message.getBytes())};
    }
}

