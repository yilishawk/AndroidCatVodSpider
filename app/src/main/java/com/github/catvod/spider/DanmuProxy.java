package com.github.catvod.spider;

import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

import okhttp3.Response;

/**
 * 本地代理弹幕接口（do=danmu），逻辑移植自自有 danmu-worker v2：
 * 搜索走优酷聚合（腾讯/优酷/芒果入口）+ 爱奇艺 suggest（精确标题），
 * 内容优先级 腾讯直取 > 爱奇艺直取 > 弹幕库(zxz)，placeholder(count<=1) 不算命中。
 * 360/B站 在 CF 出口已死，本地省略，优先保证腾讯/爱奇艺。
 *
 * 壳子弹幕搜索接口填：
 *   http://127.0.0.1:9978/proxy?do=danmu&name={name}&episode={episode}
 * 返回 [{name,url}]，url 指向本代理 type=content 返回 B站 XML。
 * 旧用法 do=danmu&title=&episode=（无 name/type）仍直接返回 XML，兼容旧 DanmuHelper 调用方。
 *
 * Android 6 兼容：不用 API26+ 类，deflate 用 java.util.zip.Inflater；
 * HTTP 只用 jar 现有 OkHttp 封装，不直接 implements OkHttp 接口；
 * 异常不吞，日志统一 [弹幕] 前缀；并发有界、每阶段有明确超时；
 * 内容按 片名+集 内存缓存 1 小时，搜索时后台预取、内容请求与预取去重合并。
 */
public class DanmuProxy {

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";
    private static final long OVERALL_MS = 28000;
    private static final long SEARCH_MS = 9000;
    private static final long DIRECT_MS = 16000;
    private static final long LIBRARY_RESERVE_MS = 6000;
    private static final long CACHE_TTL_MS = 3600_000L;
    private static final int CACHE_MAX = 50;
    private static final int QQ_SEGMENTS_MAX = 160;
    private static final int IQIYI_PAGES_MAX = 20;

    private static final Pattern VIDEO_IDS = Pattern.compile("\"video_ids\"\\s*:\\s*\\[([^\\]]+)\\]");
    private static final Pattern ID_TOKEN = Pattern.compile("[a-z0-9]{8,}");
    private static final Pattern QQ_COVER = Pattern.compile("v\\.qq\\.com/x/cover/([a-z0-9]+)(?:/([a-z0-9]+)\\.html)?");
    private static final Pattern BULLET_INFO = Pattern.compile("<bulletInfo>([\\s\\S]*?)</bulletInfo>");
    private static final Pattern DURATION = Pattern.compile("<duration>(\\d+)</duration>");
    private static final Pattern ENCODED = Pattern.compile("%[0-9a-fA-F]{2}");

    // 有界线程池：IO 跑搜索/分段/分片，WORK 跑整集取弹幕（阻塞等 IO），PREFETCH 跑搜索预取
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
            16, 16, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(256),
            daemonFactory("danmu-io"), new ThreadPoolExecutor.CallerRunsPolicy());
    private static final ThreadPoolExecutor WORK = new ThreadPoolExecutor(
            4, 4, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(16),
            daemonFactory("danmu-work"), new ThreadPoolExecutor.AbortPolicy());
    private static final ThreadPoolExecutor PREFETCH = new ThreadPoolExecutor(
            2, 2, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8),
            daemonFactory("danmu-prefetch"), new ThreadPoolExecutor.AbortPolicy());

    private static final ConcurrentHashMap<String, CacheEntry> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Future<Result>> INFLIGHT = new ConcurrentHashMap<>();

    private static ThreadFactory daemonFactory(final String name) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }
        };
    }

    private static void log(String msg) {
        SpiderDebug.log("[弹幕] " + msg);
    }

    // ====================== 入口 ======================

    public static Object[] proxy(Map<String, String> params) {
        String type = params.get("type");
        String name = cleanParam(params.get("name"));
        String title = cleanParam(params.get("title"));
        String keyword = !name.isEmpty() ? name : title;
        int ep = parseEpisode(params.get("episode"));
        try {
            if ("debug".equals(type)) {
                Result r = keyword.isEmpty() ? placeholder(keyword, ep) : getDanmu(keyword, ep);
                JsonObject obj = new JsonObject();
                obj.addProperty("title", keyword);
                obj.addProperty("episode", ep);
                obj.addProperty("found", r.count > 1);
                obj.addProperty("count", r.count);
                obj.addProperty("source", r.source);
                return jsonResponse(obj.toString());
            }
            // 内容：type=content，或旧用法（只有 title、无 name/type）直接回 XML
            if ("content".equals(type) || (name.isEmpty() && !title.isEmpty() && type == null)) {
                if (keyword.isEmpty()) return xmlResponse(placeholder(keyword, ep).xml);
                return xmlResponse(getDanmu(keyword, ep).xml);
            }
            // 搜索：返回 [{name,url}]，url 指向本代理 content；同时后台预取，内容请求直接命中缓存/合并
            if (keyword.isEmpty()) return jsonResponse("[]");
            log("search title=" + keyword + " episode=" + ep);
            prefetch(keyword, ep);
            JsonObject item = new JsonObject();
            item.addProperty("name", keyword + " 第" + ep + "集");
            item.addProperty("url", Proxy.getUrl() + "?do=danmu&type=content&title="
                    + encode(keyword) + "&episode=" + ep);
            JsonArray arr = new JsonArray();
            arr.add(item);
            return jsonResponse(arr.toString());
        } catch (Throwable e) {
            // Error（类加载/方法缺失等）也要打出来，否则壳子只回裸 500 无从定位
            log("proxy failed type=" + type + " title=" + keyword + " episode=" + ep
                    + " err=" + e.getClass().getName() + ": " + e.getMessage()
                    + (e.getCause() != null ? " cause=" + e.getCause().getClass().getName()
                    + ": " + e.getCause().getMessage() : ""));
            if ("content".equals(type) || (name.isEmpty() && !title.isEmpty())) {
                return xmlResponse(placeholder(keyword, ep).xml);
            }
            return jsonResponse("[]");
        }
    }

    private static void prefetch(final String title, final int ep) {
        try {
            PREFETCH.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        getDanmu(title, ep);
                    } catch (Throwable e) {
                        log("prefetch failed title=" + title + " episode=" + ep + " err=" + e);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            log("prefetch rejected title=" + title + " episode=" + ep);
        }
    }

    // ====================== 整集取弹幕（缓存 + 去重 + 优先级） ======================

    private static class Result {
        final String xml;
        final int count;
        final String source;

        Result(String xml, int count, String source) {
            this.xml = xml;
            this.count = count;
            this.source = source;
        }
    }

    private static class CacheEntry {
        final Result result;
        final long expireAt;

        CacheEntry(Result result, long expireAt) {
            this.result = result;
            this.expireAt = expireAt;
        }
    }

    private static Result getDanmu(final String title, final int ep) {
        final String key = title + "|" + ep;
        CacheEntry cached = CACHE.get(key);
        if (cached != null) {
            if (cached.expireAt > System.currentTimeMillis()) {
                log("cache hit title=" + title + " episode=" + ep
                        + " source=" + cached.result.source + " count=" + cached.result.count);
                return cached.result;
            }
            CACHE.remove(key, cached);
        }
        Future<Result> future;
        synchronized (INFLIGHT) {
            future = INFLIGHT.get(key);
            if (future == null) {
                try {
                    future = WORK.submit(new Callable<Result>() {
                        @Override
                        public Result call() {
                            try {
                                return doGetDanmu(title, ep);
                            } finally {
                                INFLIGHT.remove(key);
                            }
                        }
                    });
                    INFLIGHT.put(key, future);
                } catch (RejectedExecutionException e) {
                    log("work rejected, run inline title=" + title + " episode=" + ep);
                    return doGetDanmu(title, ep);
                }
            } else {
                log("join inflight title=" + title + " episode=" + ep);
            }
        }
        try {
            return future.get(OVERALL_MS + 4000, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log("getDanmu timeout title=" + title + " episode=" + ep);
            return placeholder(title, ep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log("getDanmu interrupted title=" + title + " episode=" + ep);
            return placeholder(title, ep);
        } catch (ExecutionException e) {
            log("getDanmu failed title=" + title + " episode=" + ep + " err=" + e.getCause());
            return placeholder(title, ep);
        }
    }

    private static Result doGetDanmu(String title, int ep) {
        long start = System.currentTimeMillis();
        log("start title=" + title + " episode=" + ep);

        // 搜索阶段：优酷聚合 + 爱奇艺 suggest 并行
        Future<YoukuResult> youkuFuture = IO.submit(new Callable<YoukuResult>() {
            @Override
            public YoukuResult call() {
                return searchYoukuAgg(title, ep);
            }
        });
        Future<IqiyiMeta> iqiyiMetaFuture = IO.submit(new Callable<IqiyiMeta>() {
            @Override
            public IqiyiMeta call() {
                return searchIqiyiSuggest(title, ep);
            }
        });
        long searchDeadline = start + SEARCH_MS;
        YoukuResult youku = await(youkuFuture, searchDeadline, "youku-agg");
        IqiyiMeta iqiyiMeta = await(iqiyiMetaFuture, searchDeadline, "iqiyi-suggest");
        if (youku == null) youku = new YoukuResult();

        LinkedHashSet<String> urlSet = new LinkedHashSet<>();
        urlSet.addAll(youku.playUrls);
        if (iqiyiMeta != null && iqiyiMeta.playUrl != null) urlSet.add(iqiyiMeta.playUrl);
        List<String> playUrls = new ArrayList<>();
        for (String u : urlSet) {
            // 专辑页(a_)不是单集播放页，弹幕库只会回占位
            if (!u.contains("iqiyi.com/a_")) playUrls.add(u);
        }
        // 单集页(v_)优先
        Collections.sort(playUrls, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return (b.contains("/v_") ? 1 : 0) - (a.contains("/v_") ? 1 : 0);
            }
        });
        log("playUrls=" + playUrls + " qqVid=" + youku.qqVid
                + " iqiyiAid=" + (iqiyiMeta == null ? null : iqiyiMeta.aid)
                + " searchMs=" + (System.currentTimeMillis() - start));

        long reserve = playUrls.isEmpty() ? 0 : LIBRARY_RESERVE_MS;
        long directDeadline = Math.min(start + OVERALL_MS - reserve,
                System.currentTimeMillis() + DIRECT_MS);

        // 腾讯/爱奇艺直取并行启动，但按优先级判定：腾讯命中立即返回，不等爱奇艺
        Future<Result> qqFuture = null;
        if (youku.qqVid != null) {
            final String qqVid = youku.qqVid;
            qqFuture = IO.submit(new Callable<Result>() {
                @Override
                public Result call() {
                    return fetchQqDanmu(qqVid);
                }
            });
        }
        final IqiyiMeta meta = iqiyiMeta;
        Future<Result> iqiyiFuture = IO.submit(new Callable<Result>() {
            @Override
            public Result call() {
                return fetchIqiyiDanmu(title, ep, meta);
            }
        });

        Result hit = null;
        if (qqFuture != null) {
            Result qq = await(qqFuture, directDeadline, "qq-direct");
            if (qq != null && qq.count > 1) {
                hit = qq;
                iqiyiFuture.cancel(true);
            }
        }
        if (hit == null) {
            Result iqiyi = await(iqiyiFuture, directDeadline, "iqiyi-direct");
            if (iqiyi != null && iqiyi.count > 1) hit = iqiyi;
        }
        if (hit == null && !playUrls.isEmpty()) {
            long remain = start + OVERALL_MS - System.currentTimeMillis();
            if (remain > 1000) {
                final List<String> urls = playUrls;
                Future<Result> libFuture = IO.submit(new Callable<Result>() {
                    @Override
                    public Result call() {
                        return fetchLibrary(urls);
                    }
                });
                Result lib = await(libFuture, start + OVERALL_MS, "danmu-library");
                if (lib != null && lib.count > 1) hit = lib;
            } else {
                log("library skipped, no time remainMs=" + remain);
            }
        }

        long cost = System.currentTimeMillis() - start;
        if (hit == null) {
            log("pick none title=" + title + " episode=" + ep + " costMs=" + cost);
            return placeholder(title, ep);
        }
        log("pick source=" + hit.source + " count=" + hit.count
                + " title=" + title + " episode=" + ep + " costMs=" + cost);
        putCache(title + "|" + ep, hit);
        return hit;
    }

    private static void putCache(String key, Result result) {
        synchronized (CACHE) {
            long now = System.currentTimeMillis();
            if (CACHE.size() >= CACHE_MAX) {
                String oldestKey = null;
                long oldestExpire = Long.MAX_VALUE;
                for (Map.Entry<String, CacheEntry> e : CACHE.entrySet()) {
                    if (e.getValue().expireAt <= now) {
                        oldestKey = e.getKey();
                        break;
                    }
                    if (e.getValue().expireAt < oldestExpire) {
                        oldestExpire = e.getValue().expireAt;
                        oldestKey = e.getKey();
                    }
                }
                if (oldestKey != null) CACHE.remove(oldestKey);
            }
            CACHE.put(key, new CacheEntry(result, now + CACHE_TTL_MS));
        }
    }

    private static Result placeholder(String title, int ep) {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<i><chatserver></chatserver><chatid>0</chatid><mission>0</mission>"
                + "<maxlimit>1500</maxlimit><state>0</state><real_name>0</real_name>"
                + "<source>danmu-proxy</source>"
                + "<d p=\"0,1,25,16777215,0,0,0,0\">暂无弹幕: " + xmlEscape(title)
                + " 第" + ep + "集</d></i>";
        return new Result(xml, 1, "none");
    }

    // ====================== 搜索：优酷聚合 ======================

    private static class YoukuResult {
        final List<String> playUrls = new ArrayList<>();
        String qqVid;
    }

    private static YoukuResult searchYoukuAgg(String title, int ep) {
        YoukuResult out = new YoukuResult();
        try {
            String url = "https://search.youku.com/api/search?keyword=" + encode(title) + "&pz=5";
            HttpResult r = fetch(url, "https://so.youku.com/");
            log("youku-agg status=" + r.code + " len=" + r.body.length);
            if (!r.ok()) return out;
            JsonObject root = parseObject(r.text(), "youku-agg");
            if (root == null) return out;
            JsonArray list = optArray(root, "pageComponentList");
            if (list == null) return out;
            for (JsonElement el : list) {
                if (!el.isJsonObject()) continue;
                JsonObject cd = optObject(el.getAsJsonObject(), "commonData");
                if (cd == null) continue;
                JsonObject titleDTO = optObject(cd, "titleDTO");
                String displayName = titleDTO == null ? null : optString(titleDTO, "displayName");
                if (!norm(title).equals(norm(displayName))) continue;
                JsonObject left = optObject(cd, "leftButtonDTO");
                JsonObject action = left == null ? null : optObject(left, "action");
                String link = action == null ? null : optString(action, "value");
                if (link == null) continue;
                link = link.split("\\?")[0];
                if (!link.contains("v.qq.com") && !link.contains("v.youku.com")
                        && !link.contains("www.mgtv.com")) continue; // 咪咕等弹幕源不支持
                log("youku-agg-hit source=" + optString(cd, "sourceName") + " link=" + link);
                Matcher cover = QQ_COVER.matcher(link);
                if (cover.find()) {
                    String cid = cover.group(1);
                    String linkVid = cover.group(2);
                    // 腾讯：移动页取 video_ids 按集序拼单集页（cover 页喂弹幕库会超时）
                    List<String> ids = fetchQqVideoIds(cid);
                    log("qq-video-ids cid=" + cid + " count=" + ids.size());
                    if (ep >= 1 && ep <= ids.size()) {
                        out.qqVid = ids.get(ep - 1);
                        out.playUrls.add("https://v.qq.com/x/cover/" + cid + "/" + out.qqVid + ".html");
                    } else if (ep == 1 && linkVid != null) {
                        out.qqVid = linkVid;
                        out.playUrls.add(link);
                    } else {
                        log("qq episode out of range ep=" + ep + " ids=" + ids.size());
                    }
                    continue;
                }
                if (link.contains("v.youku.com") && ep > 1) {
                    // 优酷 componentMap 只有部分集数，命中才用，否则宁缺毋错
                    JsonObject compMap = optObject(el.getAsJsonObject(), "componentMap");
                    JsonObject comp = compMap == null ? null : optObject(compMap, "1035");
                    JsonArray data = comp == null ? null : optArray(comp, "data");
                    if (data != null) {
                        for (JsonElement dEl : data) {
                            if (!dEl.isJsonObject()) continue;
                            JsonObject d = dEl.getAsJsonObject();
                            String videoId = optString(d, "videoId");
                            if (videoId != null && parseEpisode(optString(d, "displayName")) == ep) {
                                out.playUrls.add("https://v.youku.com/v_show/id_" + videoId + ".html");
                                break;
                            }
                        }
                    }
                    continue;
                }
                // 芒果/优酷按钮即第1集，ep>1 不拿错集链接喂弹幕库
                if (ep == 1) out.playUrls.add(link);
            }
        } catch (Throwable e) {
            log("youku-agg failed err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return out;
    }

    private static List<String> fetchQqVideoIds(String cid) {
        List<String> ids = new ArrayList<>();
        try {
            HttpResult r = fetch("https://m.v.qq.com/x/m/play?cid=" + cid, null);
            log("qq-mobile status=" + r.code + " len=" + r.body.length);
            if (!r.ok()) return ids;
            Matcher m = VIDEO_IDS.matcher(r.text());
            if (m.find()) {
                Matcher token = ID_TOKEN.matcher(m.group(1));
                while (token.find()) ids.add(token.group());
            }
        } catch (Throwable e) {
            log("qq-video-ids failed cid=" + cid + " err=" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
        return ids;
    }

    // ====================== 搜索：爱奇艺 suggest ======================

    private static class IqiyiMeta {
        String aid;
        String vid;
        String playUrl;
    }

    private static IqiyiMeta searchIqiyiSuggest(String title, int ep) {
        try {
            String url = "https://suggest.video.iqiyi.com/?if=mobile&key=" + encode(title);
            HttpResult r = fetch(url, null);
            log("iqiyi-suggest status=" + r.code + " len=" + r.body.length);
            if (!r.ok()) return null;
            JsonObject root = parseObject(r.text(), "iqiyi-suggest");
            if (root == null) return null;
            JsonArray data = optArray(root, "data");
            if (data == null) return null;
            for (JsonElement el : data) {
                if (!el.isJsonObject()) continue;
                JsonObject item = el.getAsJsonObject();
                if (!norm(title).equals(norm(optString(item, "name")))) continue;
                IqiyiMeta meta = new IqiyiMeta();
                meta.aid = optString(item, "aid");
                meta.vid = optString(item, "vid");
                log("iqiyi-meta aid=" + meta.aid + " vid=" + meta.vid
                        + " cname=" + optString(item, "cname"));
                JsonArray addrs = optArray(item, "link_address");
                JsonArray titles = optArray(item, "show_title");
                if (addrs != null && titles != null) {
                    for (int i = 0; i < titles.size() && i < addrs.size(); i++) {
                        if (parseEpisode(elementString(titles.get(i))) == ep) {
                            meta.playUrl = elementString(addrs.get(i));
                            break;
                        }
                    }
                }
                if (meta.playUrl == null && addrs != null && ep >= 1 && ep <= addrs.size()) {
                    meta.playUrl = elementString(addrs.get(ep - 1));
                }
                if (meta.playUrl == null && addrs != null && addrs.size() > 0 && ep == 1) {
                    meta.playUrl = elementString(addrs.get(0));
                }
                return meta;
            }
            log("iqiyi-suggest no exact title=" + title);
        } catch (Throwable e) {
            log("iqiyi-suggest failed err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return null;
    }

    // ====================== 腾讯直取 ======================

    private static Result fetchQqDanmu(final String vid) {
        long start = System.currentTimeMillis();
        try {
            HttpResult base = fetch("https://dm.video.qq.com/barrage/base/" + vid,
                    "https://v.qq.com/");
            log("qq-danmu-base vid=" + vid + " status=" + base.code + " len=" + base.body.length);
            if (!base.ok()) return new Result(null, 0, "qq-direct");
            JsonObject root = parseObject(base.text(), "qq-danmu-base");
            JsonObject index = root == null ? null : optObject(root, "segment_index");
            if (index == null) return new Result(null, 0, "qq-direct");
            List<String> names = new ArrayList<>();
            for (Map.Entry<String, JsonElement> e : index.entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                String segName = optString(e.getValue().getAsJsonObject(), "segment_name");
                if (segName != null && !segName.isEmpty()) names.add(segName);
                if (names.size() >= QQ_SEGMENTS_MAX) break;
            }
            if (names.isEmpty()) return new Result(null, 0, "qq-direct");

            List<Future<SegResult>> futures = new ArrayList<>();
            for (final String segName : names) {
                futures.add(IO.submit(new Callable<SegResult>() {
                    @Override
                    public SegResult call() {
                        return fetchQqSegment(vid, segName);
                    }
                }));
            }
            long deadline = start + DIRECT_MS;
            StringBuilder ds = new StringBuilder();
            int count = 0;
            int failed = 0;
            for (Future<SegResult> f : futures) {
                SegResult seg = await(f, deadline, "qq-segment");
                if (seg == null) {
                    failed++;
                    continue;
                }
                ds.append(seg.xml);
                count += seg.count;
            }
            log("qq-direct vid=" + vid + " segments=" + names.size() + " failed=" + failed
                    + " count=" + count + " costMs=" + (System.currentTimeMillis() - start));
            if (count <= 1) return new Result(null, count, "qq-direct");
            return new Result(wrapXml("qq-direct", ds.toString()), count, "qq-direct");
        } catch (Throwable e) {
            log("qq-direct failed vid=" + vid + " err=" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            return new Result(null, 0, "qq-direct");
        }
    }

    private static class SegResult {
        final String xml;
        final int count;

        SegResult(String xml, int count) {
            this.xml = xml;
            this.count = count;
        }
    }

    private static SegResult fetchQqSegment(String vid, String segName) {
        try {
            HttpResult r = fetch("https://dm.video.qq.com/barrage/segment/" + vid + "/" + segName,
                    "https://v.qq.com/");
            if (!r.ok()) {
                log("qq-segment status=" + r.code + " vid=" + vid + " segment=" + segName);
                return new SegResult("", 0);
            }
            JsonObject root = parseObject(r.text(), "qq-segment");
            JsonArray list = root == null ? null : optArray(root, "barrage_list");
            if (list == null) return new SegResult("", 0);
            StringBuilder ds = new StringBuilder();
            int count = 0;
            for (JsonElement el : list) {
                if (!el.isJsonObject()) continue;
                JsonObject b = el.getAsJsonObject();
                String content = optString(b, "content");
                if (content == null || content.isEmpty()) continue;
                double t = optLong(b, "time_offset", 0) / 1000.0;
                long color = 16777215L;
                JsonElement styleEl = b.get("content_style");
                JsonObject style = null;
                if (styleEl != null && styleEl.isJsonObject()) {
                    style = styleEl.getAsJsonObject();
                } else if (styleEl != null && styleEl.isJsonPrimitive()) {
                    style = parseObject(styleEl.getAsString(), "qq-content-style");
                }
                if (style != null) {
                    String colorHex = optString(style, "color");
                    if (colorHex != null) {
                        try {
                            color = Long.parseLong(colorHex.replace("#", "").trim(), 16);
                        } catch (NumberFormatException e) {
                            log("qq color parse failed color=" + colorHex);
                        }
                    }
                }
                long createTime = optLong(b, "create_time", 0);
                String id = optString(b, "id");
                if (id == null || !id.matches("\\d+")) id = "0";
                ds.append("<d p=\"").append(formatTime(t)).append(",1,25,").append(color)
                        .append(",").append(createTime).append(",0,0,").append(id)
                        .append("\">").append(xmlEscape(content)).append("</d>");
                count++;
            }
            return new SegResult(ds.toString(), count);
        } catch (Throwable e) {
            log("qq-segment failed vid=" + vid + " segment=" + segName
                    + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return new SegResult("", 0);
        }
    }

    // ====================== 爱奇艺直取 ======================

    private static Result fetchIqiyiDanmu(String title, int ep, IqiyiMeta meta) {
        long start = System.currentTimeMillis();
        try {
            String tvid = resolveIqiyiTvId(title, ep, meta);
            if (tvid == null || tvid.length() < 4) {
                log("iqiyi-direct no tvid title=" + title + " episode=" + ep);
                return new Result(null, 0, "iqiyi-direct");
            }
            String first = fetchIqiyiShard(tvid, 1);
            if (first == null) return new Result(null, 0, "iqiyi-direct");
            int duration = 0;
            Matcher dm = DURATION.matcher(first);
            if (dm.find()) duration = Integer.parseInt(dm.group(1));
            int pages = Math.min(IQIYI_PAGES_MAX, Math.max(1, (duration + 299) / 300));
            List<String> texts = new ArrayList<>();
            texts.add(first);
            if (pages > 1) {
                List<Future<String>> futures = new ArrayList<>();
                for (int p = 2; p <= pages; p++) {
                    final int page = p;
                    final String id = tvid;
                    futures.add(IO.submit(new Callable<String>() {
                        @Override
                        public String call() {
                            return fetchIqiyiShard(id, page);
                        }
                    }));
                }
                long deadline = start + DIRECT_MS;
                for (Future<String> f : futures) {
                    String text = await(f, deadline, "iqiyi-shard");
                    if (text != null) texts.add(text);
                }
            }
            StringBuilder ds = new StringBuilder();
            Map<Integer, Integer> perSec = new HashMap<>();
            int count = 0;
            for (String text : texts) {
                Matcher m = BULLET_INFO.matcher(text);
                while (m.find()) {
                    String block = m.group(1);
                    String content = tagValue(block, "content");
                    String showTimeStr = tagValue(block, "showTime");
                    if (content == null || showTimeStr == null) continue;
                    int showTime;
                    try {
                        showTime = Integer.parseInt(showTimeStr.trim());
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    if (showTime < 0) continue;
                    content = unescapeXml(stripCdata(content));
                    if (content.isEmpty()) continue;
                    Integer idxBox = perSec.get(showTime);
                    int idx = idxBox == null ? 1 : idxBox + 1;
                    perSec.put(showTime, idx);
                    double t = showTime + Math.min(0.95, idx * 0.05);
                    long color = 16777215L;
                    String colorHex = tagValue(block, "color");
                    if (colorHex != null && colorHex.trim().matches("[0-9a-fA-F]{6}")) {
                        color = Long.parseLong(colorHex.trim(), 16);
                    }
                    String font = tagValue(block, "font");
                    int size = "14".equals(font) ? 18 : "30".equals(font) ? 36 : 25;
                    String cid = tagValue(block, "contentId");
                    if (cid == null || !cid.trim().matches("\\d+")) cid = "0";
                    ds.append("<d p=\"").append(formatTime(t)).append(",1,").append(size)
                            .append(",").append(color).append(",0,0,0,").append(cid.trim())
                            .append("\">").append(xmlEscape(content)).append("</d>");
                    count++;
                }
            }
            log("iqiyi-direct tvid=" + tvid + " duration=" + duration + " pages=" + pages
                    + " count=" + count + " costMs=" + (System.currentTimeMillis() - start));
            if (count <= 1) return new Result(null, count, "iqiyi-direct");
            return new Result(wrapXml("iqiyi-direct", ds.toString()), count, "iqiyi-direct");
        } catch (Throwable e) {
            log("iqiyi-direct failed title=" + title + " episode=" + ep
                    + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return new Result(null, 0, "iqiyi-direct");
        }
    }

    private static String resolveIqiyiTvId(String title, int ep, IqiyiMeta meta) {
        if (meta != null && meta.aid != null) {
            String tvid = iqiyiAvlistTvId(meta.aid, ep, "iqiyi-avlist-suggest");
            if (tvid != null) return tvid;
            if (ep == 1 && meta.vid != null) return meta.vid;
        }
        try {
            String url = "https://search.video.iqiyi.com/o?if=html5&key=" + encode(title)
                    + "&pageNum=1&pageSize=20";
            HttpResult r = fetch(url, "https://www.iqiyi.com/");
            log("iqiyi-search status=" + r.code + " len=" + r.body.length);
            if (!r.ok()) return null;
            JsonObject root = parseObject(r.text(), "iqiyi-search");
            JsonObject data = root == null ? null : optObject(root, "data");
            JsonArray docs = data == null ? null : optArray(data, "docinfos");
            if (docs == null) return null;
            for (JsonElement el : docs) {
                if (!el.isJsonObject()) continue;
                JsonObject album = optObject(el.getAsJsonObject(), "albumDocInfo");
                if (album == null) continue;
                if (!norm(title).equals(norm(optString(album, "albumTitle")))) continue;
                String channel = optString(album, "channel");
                if (channel == null || (!channel.contains("电视剧") && !channel.contains("电影"))) continue;
                JsonArray videos = optArray(album, "videoinfos");
                if (videos != null) {
                    for (JsonElement vEl : videos) {
                        if (!vEl.isJsonObject()) continue;
                        JsonObject v = vEl.getAsJsonObject();
                        if (parseEpisode(optString(v, "itemNumber")) == ep) {
                            String tvid = optString(v, "tvId");
                            if (tvid != null) return tvid;
                        }
                    }
                }
                String albumId = optString(album, "albumId");
                if (albumId != null) return iqiyiAvlistTvId(albumId, ep, "iqiyi-avlist");
                return null;
            }
        } catch (Throwable e) {
            log("iqiyi-search failed err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return null;
    }

    private static String iqiyiAvlistTvId(String aid, int ep, String stage) {
        try {
            int page = (ep + 49) / 50;
            String url = "https://pcw-api.iqiyi.com/albums/album/avlistinfo?aid=" + aid
                    + "&page=" + page + "&size=50";
            HttpResult r = fetch(url, "https://www.iqiyi.com/");
            log(stage + " aid=" + aid + " page=" + page + " status=" + r.code
                    + " len=" + r.body.length);
            if (!r.ok()) return null;
            JsonObject root = parseObject(r.text(), stage);
            JsonObject data = root == null ? null : optObject(root, "data");
            JsonArray eps = data == null ? null : optArray(data, "epsodelist");
            if (eps == null) return null;
            for (JsonElement el : eps) {
                if (!el.isJsonObject()) continue;
                JsonObject e = el.getAsJsonObject();
                if (optLong(e, "order", -1) == ep && optLong(e, "contentType", -1) == 1) {
                    return optString(e, "tvId");
                }
            }
        } catch (Throwable e) {
            log(stage + " failed aid=" + aid + " err=" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
        return null;
    }

    private static String fetchIqiyiShard(String tvid, int page) {
        String url = "https://cmts.iqiyi.com/bullet/"
                + tvid.substring(tvid.length() - 4, tvid.length() - 2) + "/"
                + tvid.substring(tvid.length() - 2) + "/"
                + tvid + "_300_" + page + ".z";
        try {
            HttpResult r = fetch(url, null);
            if (!r.ok()) {
                log("iqiyi-shard status=" + r.code + " tvid=" + tvid + " page=" + page);
                return null;
            }
            return new String(inflate(r.body), "UTF-8");
        } catch (Throwable e) {
            log("iqiyi-shard failed tvid=" + tvid + " page=" + page
                    + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    /** zlib(RFC1950) deflate 解压，Android 6 可用。 */
    private static byte[] inflate(byte[] input) throws Exception {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(input);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break;
                } else {
                    out.write(buffer, 0, n);
                    if (out.size() > 16 * 1024 * 1024) {
                        throw new IllegalStateException("iqiyi shard too large");
                    }
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    // ====================== 弹幕库兜底 ======================

    private static Result fetchLibrary(List<String> playUrls) {
        for (String playUrl : playUrls) {
            try {
                String url = "https://danmu.zxz.ee/?type=xml&id=" + encode(playUrl);
                HttpResult r = fetch(url, null);
                String xml = r.ok() ? r.text() : "";
                int count = countDanmu(xml);
                log("danmu-zxz status=" + r.code + " len=" + r.body.length
                        + " count=" + count + " playUrl=" + playUrl);
                if (count > 1) return new Result(xml, count, "zxz");
                if (count == 1) log("danmu-zxz only-placeholder playUrl=" + playUrl);
            } catch (Throwable e) {
                log("danmu-zxz failed playUrl=" + playUrl
                        + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        return new Result(null, 0, "zxz");
    }

    // ====================== HTTP / JSON / 工具 ======================

    private static class HttpResult {
        final int code;
        final byte[] body;

        HttpResult(int code, byte[] body) {
            this.code = code;
            this.body = body == null ? new byte[0] : body;
        }

        boolean ok() {
            return code >= 200 && code < 300;
        }

        String text() {
            try {
                return new String(body, "UTF-8");
            } catch (Exception e) {
                log("utf8 decode failed err=" + e);
                return new String(body);
            }
        }
    }

    /** 只用 jar 现有 OkHttp 封装；状态码/异常都留日志，不吞。 */
    private static HttpResult fetch(String url, String referer) throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", UA);
        headers.put("Accept-Language", "zh-CN,zh;q=0.9");
        if (referer != null) headers.put("Referer", referer);
        Response resp = OkHttp.newCall(url, headers);
        try {
            byte[] body = resp.body() == null ? new byte[0] : resp.body().bytes();
            return new HttpResult(resp.code(), body);
        } finally {
            resp.close();
        }
    }

    private static <T> T await(Future<T> future, long deadlineMs, String stage) {
        long remain = deadlineMs - System.currentTimeMillis();
        try {
            if (remain <= 0) {
                if (future.isDone()) return future.get();
                future.cancel(true);
                log(stage + " timeout remainMs=" + remain);
                return null;
            }
            return future.get(remain, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log(stage + " timeout");
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            log(stage + " interrupted");
            return null;
        } catch (ExecutionException e) {
            log(stage + " failed err=" + e.getCause());
            return null;
        }
    }

    private static JsonObject parseObject(String text, String stage) {
        if (text == null || text.trim().isEmpty()) {
            log(stage + " empty body");
            return null;
        }
        try {
            JsonElement el = Json.parse(text);
            if (el != null && el.isJsonObject()) return el.getAsJsonObject();
            log(stage + " not json object len=" + text.length());
            return null;
        } catch (Throwable e) {
            log(stage + " parse failed len=" + text.length()
                    + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private static JsonObject optObject(JsonObject obj, String key) {
        JsonElement el = obj == null ? null : obj.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static JsonArray optArray(JsonObject obj, String key) {
        JsonElement el = obj == null ? null : obj.get(key);
        return el != null && el.isJsonArray() ? el.getAsJsonArray() : null;
    }

    private static String optString(JsonObject obj, String key) {
        JsonElement el = obj == null ? null : obj.get(key);
        return elementString(el);
    }

    private static String elementString(JsonElement el) {
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        String s = el.getAsString();
        return s == null || s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static long optLong(JsonObject obj, String key, long def) {
        JsonElement el = obj == null ? null : obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return def;
        try {
            return el.getAsLong();
        } catch (Exception e) {
            try {
                return Long.parseLong(el.getAsString().trim());
            } catch (Exception e2) {
                return def;
            }
        }
    }

    private static String tagValue(String block, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">([\\s\\S]*?)</" + tag + ">").matcher(block);
        return m.find() ? m.group(1) : null;
    }

    private static String stripCdata(String s) {
        String t = s.trim();
        if (t.startsWith("<![CDATA[") && t.endsWith("]]>")) {
            return t.substring(9, t.length() - 3);
        }
        return s;
    }

    private static String unescapeXml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private static String xmlEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') continue;
            switch (c) {
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '&': sb.append("&amp;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String wrapXml(String source, String ds) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<i><chatserver></chatserver><chatid>0</chatid><mission>0</mission>"
                + "<maxlimit>1500</maxlimit><state>0</state><real_name>0</real_name>"
                + "<source>" + source + "</source>" + ds + "</i>";
    }

    private static int countDanmu(String xml) {
        if (xml == null) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = xml.indexOf("<d ", idx)) >= 0) {
            count++;
            idx += 3;
        }
        return count;
    }

    private static String formatTime(double t) {
        // 固定两位小数，避免 locale 小数点问题
        long centis = Math.round(t * 100);
        long sec = centis / 100;
        long frac = Math.abs(centis % 100);
        return sec + "." + (frac < 10 ? "0" : "") + frac;
    }

    private static String norm(String s) {
        return s == null ? "" : s.replaceAll("[\\s\\u3000]+", "");
    }

    /** 壳子代理已解码一层；仅当仍含 %XX 时再解一层（兼容旧双编码调用），且保留标题里的 +。 */
    private static String cleanParam(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (ENCODED.matcher(t).find()) {
            try {
                t = URLDecoder.decode(t.replace("+", "%2B"), "UTF-8").trim();
            } catch (Exception e) {
                log("param decode failed value=" + t + " err=" + e.getMessage());
            }
        }
        return t;
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            log("url encode failed value=" + s + " err=" + e.getMessage());
            return s;
        }
    }

    static int parseEpisode(String v) {
        if (v == null) return 1;
        String s = v.trim();
        Matcher m = Pattern.compile("\\d+").matcher(s);
        if (m.find()) {
            try {
                int ep = Integer.parseInt(m.group());
                return ep >= 1 ? ep : 1;
            } catch (NumberFormatException e) {
                return 1;
            }
        }
        String t = s.replaceAll("[第集话期]", "");
        int single = chineseNum(t);
        if (single >= 0) return single == 0 ? 1 : single;
        if (t.length() == 2 && t.charAt(0) == '十') {
            int n = chineseNum(t.substring(1));
            return 10 + (n < 0 ? 0 : n);
        }
        if (t.length() == 2 && t.charAt(1) == '十') {
            int n = chineseNum(t.substring(0, 1));
            return (n < 0 ? 0 : n) * 10;
        }
        if (t.length() == 3 && t.charAt(1) == '十') {
            int a = chineseNum(t.substring(0, 1));
            int b = chineseNum(t.substring(2));
            return (a < 0 ? 0 : a) * 10 + (b < 0 ? 0 : b);
        }
        return 1;
    }

    private static int chineseNum(String s) {
        String nums = "零一二三四五六七八九十";
        if ("两".equals(s)) return 2;
        return s.length() == 1 ? nums.indexOf(s) : -1;
    }

    private static Object[] jsonResponse(String json) {
        return new Object[]{200, "application/json; charset=utf-8",
                new ByteArrayInputStream(utf8(json))};
    }

    private static Object[] xmlResponse(String xml) {
        return new Object[]{200, "text/xml; charset=utf-8",
                new ByteArrayInputStream(utf8(xml == null ? "" : xml))};
    }

    private static byte[] utf8(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (Exception e) {
            log("utf8 encode failed err=" + e);
            return s.getBytes();
        }
    }
}
